package com.panomc.node.hostmc

import com.panomc.node.net.SyncScheduleEntry
import com.panomc.node.net.SyncScheduleTaskEntry
import com.panomc.node.net.SyncSchedulesMessage
import com.panomc.node.schedule.CronSchedules
import com.panomc.node.server.ServerProperties
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import java.io.File
import java.util.UUID

/**
 * The `players.*`, `properties.*` and `schedules.*` methods of a host-mc node.
 *
 * Players: on a running server every change is the server's own command (`op`, `ban`, `whitelist`),
 * so the server writes its own JSON files with the right UUIDs. On a stopped one the command is
 * queued (`/data/node/pending-commands.json`) and sent once the server is RUNNING again; the reply
 * says `{applied: false, pending: true}`. Bedrock has `allowlist` instead of `whitelist`, and no ban.
 *
 * Bedrock players on a Java server with Floodgate (Geyser on, or Floodgate from a proxy network) are named
 * `<username-prefix><gamertag>` (Floodgate's `config.yml`, default `.`, spaces → `_` with `replace-spaces`). The vanilla
 * whitelist looks such a name up at Mojang and fails, so a prefixed name goes through Floodgate's own `fwhitelist`, which
 * finds the player's XUID and writes the Floodgate UUID; `op` / `ban` take the Floodgate name as it is.
 *
 * Properties: only the allow-listed keys are read or written; the network keys the container and
 * the router depend on (`server-port`, `server-ip`, rcon, query) never are.
 *
 * Schedules: kept in `/data/node/schedules.json`. Restarts and commands run through the node's
 * own schedule runner (warnings included); a `backup` schedule emits a `schedule` event with
 * `{action: backup, id}` on `/v1/events`, because the Portal agent takes the snapshot.
 */
class HostServerSettings(
    private val backend: HostMcBackend,
    private val stateDir: File,
    private val events: HostEvents,
    private val syncSchedules: (SyncSchedulesMessage) -> Unit
) {
    private val pendingFile get() = File(stateDir, "pending-commands.json")
    private val schedulesFile get() = File(stateDir, "schedules.json")

    private val lastBackupMinute = HashMap<String, Long>()

    fun register(controller: HostMcController) {
        controller.register("players.list") { players() }
        controller.register("players.op") { params ->
            val name = floodgatePlayer(params)?.javaName ?: name(params)
            val op = params.getBoolean("op") ?: throw HostMcController.invalid("op", "true or false")

            command(if (op) "op ${quoted(name)}" else "deop ${quoted(name)}")
        }
        controller.register("players.ban") { params ->
            val name = floodgatePlayer(params)?.javaName ?: name(params)
            val ban = params.getBoolean("ban") ?: throw HostMcController.invalid("ban", "true or false")

            if (bedrock()) {
                throw ControlException(422, "UNSUPPORTED", "Bedrock Dedicated has no ban list; use the allow list.")
            }

            val reason = params.getString("reason")?.replace(Regex("[\\r\\n]"), " ")?.trim()?.take(200)?.ifEmpty { null }

            command(if (ban) "ban $name${reason?.let { " $it" } ?: ""}" else "pardon $name")
        }
        controller.register("players.whitelist") { params ->
            val add = params.getBoolean("add") ?: throw HostMcController.invalid("add", "true or false")
            val bedrockPlayer = floodgatePlayer(params)

            if (bedrockPlayer != null) {
                command("fwhitelist ${if (add) "add" else "remove"} ${quotedArgument(bedrockPlayer.gamertag)}")
            } else {
                command("${listCommand()} ${if (add) "add" else "remove"} ${quoted(name(params))}")
            }
        }
        controller.register("players.whitelistMode") { params ->
            val enabled = params.getBoolean("enabled") ?: throw HostMcController.invalid("enabled", "true or false")

            whitelistMode(enabled)
        }
        controller.register("properties.get") { propertiesGet() }
        controller.register("properties.put") { params ->
            propertiesPut(params.getJsonObject("values") ?: throw HostMcController.invalid("values", "an object"))
        }
        controller.register("schedules.list") { JsonArray(readSchedules()) }
        controller.register("schedules.put") { params -> putSchedule(params) }
        controller.register("schedules.delete") { params ->
            val id = params.getString("id") ?: throw HostMcController.invalid("id", "required")
            val left = readSchedules().filterNot { it.getString("id") == id }

            writeSchedules(left)

            JsonObject().put("deleted", true)
        }
    }

    /** Re-applies the stored schedules to the runner; called at start. */
    fun restoreSchedules() {
        sync(readSchedules())
    }

    /** Sends the commands queued while the server was stopped; called when it reaches RUNNING. */
    fun flushPending() {
        val pending = readPending()

        if (pending.isEmpty()) {
            return
        }

        pendingFile.delete()

        pending.forEach { backend.sendCommand(it) }
    }

    /** One minute of backup schedules; the node's runner does the rest. */
    fun tickBackups(now: Long = System.currentTimeMillis()) {
        val minute = now / 60_000L

        readSchedules().filter { it.getBoolean("enabled", true) && it.getString("action") == "backup" }.forEach { entry ->
            val id = entry.getString("id")

            if (lastBackupMinute[id] != minute && CronSchedules.firesAt(entry.getString("cron"), entry.getString("timezone"), now)) {
                lastBackupMinute[id] = minute

                events.publish("schedule", JsonObject().put("action", "backup").put("id", id))
            }
        }
    }

    private fun players(): JsonObject {
        val directory = backend.serverDirectory
        val properties = ServerProperties.read(File(directory, "server.properties"))
        val result = JsonObject().put("online", backend.players())

        if (bedrock()) {
            result.put("whitelist", names(File(directory, "allowlist.json")))
                .put("ops", JsonArray(
                    readArray(File(directory, "permissions.json"))
                        .filter { it.getString("permission") == "operator" }
                        .mapNotNull { it.getString("xuid") }
                ))
                .put("banned", JsonArray())
                .put("whitelistEnabled", properties["allow-list"] == "true")
        } else {
            result.put("whitelist", names(File(directory, "whitelist.json")))
                .put("ops", names(File(directory, "ops.json")))
                .put("banned", names(File(directory, "banned-players.json")))
                .put("whitelistEnabled", properties["white-list"] == "true")
        }

        return result.put("pending", JsonArray(readPending()))
    }

    private fun whitelistMode(enabled: Boolean): JsonObject {
        if (backend.isRunning()) {
            val command = if (bedrock()) {
                // Bedrock has no on/off command: the property is the switch and it is re-read on start.
                ServerProperties.merge(File(backend.serverDirectory, "server.properties"), mapOf("allow-list" to enabled.toString()))

                return JsonObject().put("applied", true).put("restartRequired", true)
            } else {
                "whitelist ${if (enabled) "on" else "off"}"
            }

            return JsonObject().put("applied", backend.sendCommand(command))
        }

        val key = if (bedrock()) "allow-list" else "white-list"

        ServerProperties.merge(File(backend.serverDirectory, "server.properties"), mapOf(key to enabled.toString()))

        return JsonObject().put("applied", true)
    }

    private fun propertiesGet(): JsonObject {
        val values = ServerProperties.read(File(backend.serverDirectory, "server.properties"))
        val result = JsonObject()

        values.filterKeys { it in ALLOWED_PROPERTIES }.forEach { (key, value) -> result.put(key, value) }

        // The MOTD in the customer's format (`&` codes), from where the software reads it (proxies: their own config).
        if (!bedrock()) {
            MotdFormat.read(backend.serverDirectory, backend.software(), values)?.let { result.put("motd", it) } ?: result.remove("motd")
        }

        return result
    }

    private fun propertiesPut(values: JsonObject): JsonObject {
        val changes = LinkedHashMap<String, String>()

        values.forEach { (key, value) ->
            if (key !in ALLOWED_PROPERTIES) {
                throw ControlException(422, "INVALID_INPUT", "values.$key: not_allowed")
            }

            val text = value?.toString() ?: ""

            if ('\n' in text || '\r' in text || text.length > MAX_PROPERTY_LENGTH) {
                throw ControlException(422, "INVALID_INPUT", "values.$key: invalid_value")
            }

            changes[key] = text
        }

        val written = LinkedHashMap(changes)

        written["motd"]?.takeIf { !bedrock() }?.let { motd ->
            if (MotdFormat.writeProxy(backend.serverDirectory, backend.software(), motd)) written.remove("motd") else written["motd"] = MotdFormat.forProperties(motd)
        }

        ServerProperties.merge(File(backend.serverDirectory, "server.properties"), written)

        return JsonObject().put("changed", JsonArray(changes.keys.toList())).put("restartRequired", backend.isRunning())
    }

    private fun putSchedule(params: JsonObject): JsonObject {
        val id = params.getString("id")?.takeIf { ID.matches(it) } ?: UUID.randomUUID().toString()
        val cron = params.getString("cron")?.takeIf { CronSchedules.isValid(it) }
            ?: throw HostMcController.invalid("cron", "not a valid cron expression")
        val action = params.getString("action")?.lowercase()?.takeIf { it in ACTIONS }
            ?: throw HostMcController.invalid("action", "one of restart|command|backup")
        val command = params.getString("command")?.trim()

        if (action == "command" && (command.isNullOrEmpty() || '\n' in command || '\r' in command)) {
            throw HostMcController.invalid("command", "a single line is required")
        }

        val entry = JsonObject()
            .put("id", id)
            .put("cron", cron)
            .put("action", action)
            .put("command", if (action == "command") command else null)
            .put("enabled", params.getBoolean("enabled", true))
            .put("timezone", params.getString("timezone"))
            .put("warnMinutes", params.getInteger("warnMinutes"))

        val list = readSchedules().filterNot { it.getString("id") == id } + listOf(entry)

        if (list.size > MAX_SCHEDULES) {
            throw ControlException(422, "LIMIT_REACHED", "At most $MAX_SCHEDULES schedules.")
        }

        writeSchedules(list)

        return entry
    }

    private fun writeSchedules(list: List<JsonObject>) {
        stateDir.mkdirs()
        schedulesFile.writeText(JsonArray(list).encodePrettily())

        sync(list)
    }

    private fun sync(list: List<JsonObject>) {
        val entries = list.filter { it.getString("action") != "backup" }.map { entry ->
            val task = if (entry.getString("action") == "restart") {
                SyncScheduleTaskEntry(kind = "POWER", payload = mapOf("action" to "RESTART"))
            } else {
                SyncScheduleTaskEntry(kind = "COMMAND", payload = mapOf("command" to entry.getString("command")))
            }

            SyncScheduleEntry(
                uuid = entry.getString("id"),
                name = entry.getString("action"),
                cron = entry.getString("cron"),
                timezone = entry.getString("timezone"),
                enabled = entry.getBoolean("enabled", true),
                warnMinutes = entry.getInteger("warnMinutes"),
                tasks = listOf(task)
            )
        }

        syncSchedules(SyncSchedulesMessage(serverUuid = HostMcConfig.SERVER_ID, schedules = entries))
    }

    fun readSchedules(): List<JsonObject> = readArray(schedulesFile)

    private fun command(command: String): JsonObject {
        if (backend.isRunning() && backend.sendCommand(command)) {
            return JsonObject().put("applied", true)
        }

        if (!backend.installed()) {
            throw ControlException(409, "NOT_INSTALLED", "No server is installed yet.")
        }

        val pending = readPending() + command

        stateDir.mkdirs()
        pendingFile.writeText(JsonArray(pending.takeLast(MAX_PENDING)).encode())

        return JsonObject().put("applied", false).put("pending", true)
    }

    private fun readPending(): List<String> = try {
        if (pendingFile.isFile) JsonArray(pendingFile.readText()).mapNotNull { it as? String } else emptyList()
    } catch (_: Exception) {
        emptyList()
    }

    private fun bedrock() = backend.software().equals("bedrock", ignoreCase = true)

    private fun listCommand() = if (bedrock()) "allowlist" else "whitelist"

    /** Bedrock gamertags may hold spaces and are quoted; Java names never do. */
    private fun quoted(name: String) = if (' ' in name) "\"$name\"" else name

    private fun name(params: JsonObject): String {
        val name = params.getString("name")?.trim() ?: throw HostMcController.invalid("name", "required")
        val pattern = if (bedrock()) BEDROCK_NAME else JAVA_NAME

        if (!pattern.matches(name)) {
            if (!bedrock() && name.isNotEmpty() && !name[0].isLetterOrDigit() && name[0] != '_') {
                throw HostMcController.invalid("name", "a Bedrock name needs Geyser (Floodgate) on this server")
            }

            throw HostMcController.invalid("name", "not a player name")
        }

        return name
    }

    /** A Floodgate-prefixed name on a Java server with Floodgate; null = an ordinary name (or no Floodgate). */
    private fun floodgatePlayer(params: JsonObject): FloodgatePlayer? {
        if (bedrock()) return null

        val name = params.getString("name")?.trim() ?: return null
        val names = floodgateNames() ?: return null

        if (!name.startsWith(names.prefix)) return null

        return bedrockPlayer(name, names) ?: throw HostMcController.invalid("name", "not a Bedrock player name")
    }

    /** Floodgate's name settings when its jar is in `plugins/` or `mods/`; null = no Floodgate on this server. */
    private fun floodgateNames(): FloodgateNames? {
        val directory = backend.serverDirectory

        return FLOODGATE_DIRS.firstNotNullOfOrNull { (jarDir, dataDir) ->
            val jar = File(directory, jarDir).listFiles().orEmpty().any {
                it.isFile && it.name.lowercase().let { name -> name.startsWith("floodgate") && name.endsWith(".jar") }
            }

            if (jar) FloodgateNames.read(File(directory, "$dataDir/config.yml").takeIf { it.isFile }?.readText()) else null
        }
    }

    private fun names(file: File) = JsonArray(readArray(file).mapNotNull { it.getString("name") })

    private fun readArray(file: File): List<JsonObject> = try {
        if (file.isFile) JsonArray(file.readText()).mapNotNull { it as? JsonObject } else emptyList()
    } catch (_: Exception) {
        emptyList()
    }

    /** Floodgate's `username-prefix` and `replace-spaces` (its defaults when the config is not written yet). */
    data class FloodgateNames(val prefix: String = DEFAULT_PREFIX, val replaceSpaces: Boolean = true) {
        companion object {
            const val DEFAULT_PREFIX = "."

            private val PREFIX = Regex("^username-prefix:\\s*[\"']?([^\"'#]*)[\"']?\\s*(#.*)?$")
            private val SPACES = Regex("^replace-spaces:\\s*(true|false)\\b")

            /** The two keys of Floodgate's `config.yml` (top level); null text = defaults. */
            fun read(text: String?): FloodgateNames {
                var names = FloodgateNames()

                text?.lineSequence()?.forEach { line ->
                    PREFIX.find(line)?.let { names = names.copy(prefix = it.groupValues[1].trim()) }
                    SPACES.find(line)?.let { names = names.copy(replaceSpaces = it.groupValues[1] == "true") }
                }

                // An empty prefix cannot tell Bedrock names apart; Floodgate itself falls back to "*" then.
                return if (names.prefix.isEmpty()) names.copy(prefix = "*") else names
            }
        }
    }

    /** A Bedrock player: [gamertag] as Xbox has it (for `fwhitelist`), [javaName] as Floodgate names it on the server. */
    data class FloodgatePlayer(val gamertag: String, val javaName: String)

    companion object {
        val ACTIONS = setOf("restart", "command", "backup")

        /** Floodgate's jar folder → its data folder (plugins / mods). */
        private val FLOODGATE_DIRS = listOf("plugins" to "plugins/floodgate", "mods" to "config/floodgate")

        /** Xbox gamertags: letters, digits and spaces (`_` stands for a space in a Floodgate name). */
        private val GAMERTAG = Regex("^[A-Za-z0-9][A-Za-z0-9 ]{0,15}$")

        /** `<prefix><gamertag>` → the player; null = not a Bedrock name. */
        fun bedrockPlayer(name: String, names: FloodgateNames): FloodgatePlayer? {
            if (!name.startsWith(names.prefix)) return null

            val rest = name.substring(names.prefix.length).trim()
            val gamertag = if (names.replaceSpaces) rest.replace('_', ' ') else rest

            if (!GAMERTAG.matches(gamertag)) return null

            val javaName = (names.prefix + if (names.replaceSpaces) gamertag.replace(' ', '_') else gamertag).take(16)

            return FloodgatePlayer(gamertag, javaName)
        }

        /** A command argument with spaces goes in quotes (Floodgate's player argument is a quoted string). */
        private fun quotedArgument(value: String) = if (' ' in value) "\"$value\"" else value

        private val ID = Regex("^[A-Za-z0-9-]{1,64}$")
        private val JAVA_NAME = Regex("^[A-Za-z0-9_]{1,16}$")
        private val BEDROCK_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9 ]{0,14}[A-Za-z0-9]$|^[A-Za-z0-9]$")
        private const val MAX_SCHEDULES = 50
        private const val MAX_PENDING = 100
        private const val MAX_PROPERTY_LENGTH = 1024

        /** What a customer may change in server.properties; never the network keys. */
        val ALLOWED_PROPERTIES = setOf(
            "motd", "difficulty", "gamemode", "force-gamemode", "hardcore", "pvp", "max-players", "view-distance",
            "simulation-distance", "online-mode", "white-list", "enforce-whitelist", "spawn-protection", "allow-flight",
            "allow-nether", "level-name", "level-seed", "level-type", "generator-settings", "generate-structures",
            "spawn-monsters", "spawn-animals", "spawn-npcs", "enable-command-block", "player-idle-timeout",
            "max-world-size", "resource-pack", "resource-pack-sha1", "resource-pack-prompt", "require-resource-pack",
            "enable-status", "hide-online-players", "entity-broadcast-range-percentage", "op-permission-level",
            "function-permission-level", "max-tick-time", "enforce-secure-profile", "log-ips", "sync-chunk-writes",
            "max-chained-neighbor-updates", "pause-when-empty-seconds",
            // Bedrock Dedicated
            "server-name", "allow-cheats", "allow-list", "tick-distance", "max-threads", "default-player-permission-level",
            "texturepack-required", "content-log-file-enabled", "server-authoritative-movement", "player-movement-score-threshold"
        )
    }
}
