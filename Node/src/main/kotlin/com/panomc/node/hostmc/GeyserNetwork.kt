package com.panomc.node.hostmc

import com.panomc.node.task.TaskSink
import com.panomc.node.util.Downloader
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import java.io.File
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.Base64

/**
 * Where Geyser and Floodgate builds come from, each with the hash its source publishes (a mismatch fails the download):
 * GeyserMC's download API (`sha256` per platform, checked 2026-12-08: Geyser spigot / fabric / neoforge / velocity /
 * bungeecord, Floodgate spigot / velocity / bungee) and Modrinth for Floodgate-Modded (Fabric / NeoForge, project
 * `bWrNNfkb`, `sha1`), which GeyserMC's API does not carry.
 */
class GeyserDownloads(
    private val get: (String) -> String = HostSoftwareResolver::httpGet,
    private val download: (url: String, file: File, sha256: String?, sha1: String?) -> Unit =
        { url, file, sha256, sha1 -> Downloader.download(url, file, sha1 = sha1, sha256 = sha256) { } }
) {
    /** One build: where it is, its number as the source names it, and its hash. */
    data class Build(val url: String, val build: String, val sha256: String? = null, val sha1: String? = null)

    /** Where a platform's Floodgate comes from ([geyserMc] download id or [modrinthLoader]) and where it keeps `key.pem`. */
    enum class Floodgate(val geyserMc: String?, val modrinthLoader: String?, val label: String, val dataDir: String, val jarDir: String) {
        SPIGOT("spigot", null, "spigot", "plugins/floodgate", "plugins"),
        VELOCITY("velocity", null, "velocity", "plugins/floodgate", "plugins"),
        BUNGEE("bungee", null, "bungee", "plugins/floodgate", "plugins"),
        FABRIC(null, "fabric", "fabric", "config/floodgate", "mods"),
        NEOFORGE(null, "neoforge", "neoforge", "config/floodgate", "mods")
    }

    fun geyser(platform: String): Build = latest("geyser", platform)

    fun floodgate(floodgate: Floodgate, mcVersion: String?): Build =
        floodgate.geyserMc?.let { latest("floodgate", it) } ?: modrinth(floodgate.modrinthLoader!!, mcVersion)

    /** Downloads [build] into [file], checked against its hash. */
    fun fetch(build: Build, file: File) = download(build.url, file, build.sha256, build.sha1)

    private fun latest(project: String, platform: String): Build {
        val json = runCatching { JsonObject(get("$API/$project/versions/latest/builds/latest")) }
            .getOrElse { throw ControlException(502, "UPSTREAM_ERROR", "GeyserMC's download API did not answer: ${it.message}") }
        val version = json.getString("version")?.takeIf { SEGMENT.matches(it) }
        val build = json.getValue("build")?.toString()?.takeIf { BUILD.matches(it) }
        val sha256 = json.getJsonObject("downloads")?.getJsonObject(platform)?.getString("sha256")?.lowercase()?.takeIf { SHA256.matches(it) }

        if (version == null || build == null || sha256 == null) {
            throw ControlException(502, "UPSTREAM_ERROR", "GeyserMC has no checked $project build for $platform.")
        }

        return Build("$API/$project/versions/$version/builds/$build/downloads/$platform", build, sha256 = sha256)
    }

    private fun modrinth(loader: String, mcVersion: String?): Build {
        if (mcVersion == null || !HostSoftwareResolver.isSafeSegment(mcVersion)) {
            throw ControlException(422, "FLOODGATE_UNSUPPORTED", "No Floodgate without a game version.")
        }

        val query = "loaders=" + URLEncoder.encode("[\"$loader\"]", Charsets.UTF_8) +
            "&game_versions=" + URLEncoder.encode("[\"$mcVersion\"]", Charsets.UTF_8)
        val versions = runCatching { JsonArray(get("$MODRINTH/project/$FLOODGATE_MODRINTH/version?$query")) }
            .getOrElse { throw ControlException(502, "UPSTREAM_ERROR", "Modrinth did not answer: ${it.message}") }
        val version = versions.mapNotNull { it as? JsonObject }.firstOrNull()
            ?: throw ControlException(422, "FLOODGATE_UNSUPPORTED", "Floodgate has no $loader build for $mcVersion.")
        val file = version.getJsonArray("files")?.mapNotNull { it as? JsonObject }
            ?.let { files -> files.firstOrNull { it.getBoolean("primary", false) } ?: files.firstOrNull() }
        val url = file?.getString("url")?.takeIf { it.startsWith("https://cdn.modrinth.com/") }
        val sha1 = file?.getJsonObject("hashes")?.getString("sha1")?.lowercase()?.takeIf { SHA1.matches(it) }
        val number = version.getString("version_number")?.takeIf { SEGMENT.matches(it) }

        if (url == null || sha1 == null || number == null) {
            throw ControlException(502, "UPSTREAM_ERROR", "Modrinth has no checked Floodgate file for $loader $mcVersion.")
        }

        return Build(url, number, sha1 = sha1)
    }

    companion object {
        const val API = "https://download.geysermc.org/v2/projects"
        const val MODRINTH = "https://api.modrinth.com/v2"

        /** Floodgate-Modded (GeyserMC's Fabric / NeoForge port) on Modrinth. */
        const val FLOODGATE_MODRINTH = "bWrNNfkb"

        private val SEGMENT = Regex("^[A-Za-z0-9._+-]{1,64}$")
        private val BUILD = Regex("^\\d{1,9}$")
        private val SHA256 = Regex("^[0-9a-f]{64}$")
        private val SHA1 = Regex("^[0-9a-f]{40}$")
    }
}

/**
 * Floodgate across a proxy network (Geyser on the proxy, owner 2026-12-08): the proxy's Floodgate signs each Bedrock
 * player's data with its AES key (`key.pem`), and every backend runs Floodgate with the same key to read it.
 *
 * - `floodgate.network {sendData?}` (call, on the proxy) → `{key, sendData}`: the proxy's key (base64; a new 16-byte key
 *   when Floodgate has not made one yet, which Floodgate then uses) and whether the proxy sends the player data to its
 *   servers (`send-floodgate-data`; Floodgate kicks players on a server without it, so it is on only while every backend
 *   has it). [sendData] is kept and written into Floodgate's config whenever it exists ([refresh] on node start too: the
 *   config appears on Floodgate's first start).
 * - `floodgate.set {enabled, key?}` (task, on a backend) → Floodgate from its source with the network's key, or both gone
 *   again (a Geyser on the server itself keeps its own Floodgate).
 */
class FloodgateNetwork(
    private val backend: HostMcBackend,
    private val stateDir: File,
    private val reporter: TaskSink,
    private val downloads: GeyserDownloads = GeyserDownloads(),
    private val random: SecureRandom = SecureRandom()
) {
    fun register(controller: HostMcController) {
        controller.register("floodgate.network") { params -> network(params) }
        controller.registerOp("floodgate.set") { taskId, params -> set(taskId, params) }
    }

    fun network(params: JsonObject): JsonObject {
        val software = backend.software()?.uppercase()
        val platform = PROXIES[software] ?: throw ControlException(422, "NOT_A_PROXY", "Only Velocity and BungeeCord carry a network's Floodgate.")
        val key = File(backend.serverDirectory, "${platform.dataDir}/$KEY_FILE")

        if (!key.isFile || key.length() == 0L) {
            key.parentFile.mkdirs()
            key.writeBytes(ByteArray(KEY_BYTES).also(random::nextBytes))
        }

        (params.getValue("sendData") as? Boolean)?.let { send ->
            stateDir.mkdirs()
            File(stateDir, PROXY_STATE_FILE).writeText(JsonObject().put("sendData", send).encodePrettily())
        }

        refresh()

        return JsonObject().put("key", Base64.getEncoder().encodeToString(key.readBytes())).put("sendData", sendData())
    }

    /** Node start (and every [network] call): the kept `sendData` into the proxy's Floodgate config, when there is one. */
    fun refresh() {
        val send = sendData() ?: return
        val platform = PROXIES[backend.software()?.uppercase()] ?: return
        val config = File(backend.serverDirectory, "${platform.dataDir}/config.yml")

        if (!config.isFile) return

        val text = config.readText()
        val updated = withSendData(text, send)

        if (updated != text) config.writeText(updated)
    }

    private fun sendData(): Boolean? = File(stateDir, PROXY_STATE_FILE).takeIf { it.isFile }
        ?.let { runCatching { JsonObject(it.readText()).getValue("sendData") as? Boolean }.getOrNull() }

    fun set(taskId: String, params: JsonObject) {
        val kind = HostMcController.kindOf("floodgate.set")
        val enabled = params.getValue("enabled") as? Boolean ?: throw HostMcController.invalid("enabled", "required")
        val software = backend.software()?.uppercase()
        val platform = BACKENDS[software] ?: throw ControlException(422, "FLOODGATE_UNSUPPORTED", "Floodgate does not run on this server software.")
        val directory = backend.serverDirectory
        val jars = File(directory, platform.jarDir)
        val key = File(directory, "${platform.dataDir}/$KEY_FILE")
        val state = File(stateDir, STATE_FILE)
        // The server's own Geyser has its own Floodgate: leave both alone.
        val ownGeyser = jars.listFiles().orEmpty().any { it.isFile && it.name.lowercase().startsWith("geyser-") && it.name.endsWith(".jar") }

        if (!enabled) {
            if (!ownGeyser) {
                floodgateJars(jars).forEach { it.delete() }
                key.delete()
            }
            state.delete()

            reporter.done(taskId, HostMcConfig.SERVER_ID, kind, "Removed Floodgate",
                JsonObject().put("floodgate", false).put("restartRequired", backend.isRunning()))

            return
        }

        val bytes = params.getString("key")?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
            ?.takeIf { it.size in setOf(16, 24, 32) } ?: throw HostMcController.invalid("key", "a base64 AES key")

        if (ownGeyser) throw ControlException(409, "GEYSER_ON", "This server runs Geyser itself.")

        reporter.running(taskId, HostMcConfig.SERVER_ID, kind, 10, "Downloading Floodgate")

        val build = downloads.floodgate(platform, backend.mcVersion())
        val jar = File(jars, "floodgate-${platform.label}.jar")
        val part = File(jars, ".pano-${jar.name}.part")

        jars.mkdirs()
        part.delete()
        downloads.fetch(build, part)
        floodgateJars(jars).filter { it.name != jar.name }.forEach { it.delete() }
        Files.move(part.toPath(), jar.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)

        key.parentFile.mkdirs()
        key.writeBytes(bytes)
        stateDir.mkdirs()
        state.writeText(JsonObject().put("floodgate", build.build).encodePrettily())

        reporter.done(taskId, HostMcConfig.SERVER_ID, kind, "Installed Floodgate",
            JsonObject().put("floodgate", true).put("floodgateBuild", build.build).put("restartRequired", backend.isRunning()))
    }

    private fun floodgateJars(directory: File): List<File> = directory.listFiles().orEmpty()
        .filter { it.isFile && it.name.endsWith(".jar") && it.name.lowercase().startsWith("floodgate") }

    companion object {
        /** A backend whose Floodgate a proxy network put there (read by [GeyserSetup]: a Geyser switch keeps it). */
        const val STATE_FILE = "floodgate.json"

        /** The proxy's kept `sendData`. */
        const val PROXY_STATE_FILE = "floodgate-proxy.json"

        const val KEY_FILE = "key.pem"
        const val KEY_BYTES = 16

        val PROXIES = mapOf("VELOCITY" to GeyserDownloads.Floodgate.VELOCITY, "BUNGEECORD" to GeyserDownloads.Floodgate.BUNGEE)

        /** Floodgate on a backend: the Spigot plugin (Paper / Purpur / Spigot / Folia, `folia-supported`), Floodgate-Modded. */
        val BACKENDS = mapOf(
            "PAPER" to GeyserDownloads.Floodgate.SPIGOT,
            "PURPUR" to GeyserDownloads.Floodgate.SPIGOT,
            "SPIGOT" to GeyserDownloads.Floodgate.SPIGOT,
            "FOLIA" to GeyserDownloads.Floodgate.SPIGOT,
            "FABRIC" to GeyserDownloads.Floodgate.FABRIC,
            "NEOFORGE" to GeyserDownloads.Floodgate.NEOFORGE
        )

        private val SEND_DATA = Regex("""(?m)^send-floodgate-data:[ \t]*\w+[ \t]*$""")

        /** Floodgate's proxy config with `send-floodgate-data` = [send]; a config without the key gets it appended. */
        fun withSendData(text: String, send: Boolean): String =
            if (SEND_DATA.containsMatchIn(text)) text.replace(SEND_DATA, "send-floodgate-data: $send")
            else text.trimEnd('\n') + "\nsend-floodgate-data: $send\n"
    }
}
