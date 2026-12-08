package com.panomc.node.hostmc

import com.panomc.node.util.Downloader
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import java.io.File
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipFile

/**
 * ViaVersion next to Geyser on a plugin server (owner decision 2026-12-08).
 *
 * Geyser speaks exactly one Java Edition protocol (b1326: 26.3); on Paper / Spigot / Purpur it turns Bedrock players away
 * when the server runs an older version unless ViaVersion is installed. The control plane knows which versions Geyser
 * speaks and says so in the install's (and `geyser.update`'s) `viaVersion` param:
 *
 * - `true`: the newest ViaVersion release for the server's game version comes from Modrinth (project [PROJECT], loader
 *   `paper`, checked against its SHA-1) and goes in as `plugins/[JAR]`, replacing ours in one rename; it takes effect on the
 *   next start. A ViaVersion the customer put in themselves ([ownJar], any jar whose plugin descriptor names `ViaVersion`)
 *   is left alone and ours is not added (no duplicate plugin);
 * - `false`, Geyser off, or software that is no plugin server: ours goes again (theirs stays);
 * - absent (an older control plane): left as it is.
 *
 * Which jar is ours is kept in `<stateDir>/[STATE_FILE]` (`{file, version}`). ViaVersion is GPLv3: it is downloaded onto the
 * customer's server from Modrinth like Geyser, never shipped with pano-node. ViaBackwards (a server newer than Geyser) is not
 * used: the control plane refuses Geyser there.
 */
class ViaVersionSetup(
    private val backend: HostMcBackend,
    private val stateDir: File?,
    private val get: (String) -> String = HostSoftwareResolver::httpGet,
    private val download: (url: String, file: File, sha1: String) -> Unit = { url, file, sha1 -> Downloader.download(url, file, sha1 = sha1) { } }
) : HostInstall.Step {
    override fun afterInstall(taskId: String, request: HostInstall.Request, result: JsonObject) {
        val want = if (!request.geyser) false else request.viaVersion

        apply(request.software, request.mcVersion, want)?.let { result.put("viaVersion", it) }
    }

    /**
     * Puts ours in ([want] true), takes it away (false) or leaves it ([want] null; software without plugins always loses
     * ours). Returns `{installed, own, version?}` (null = nothing to say: left as it was).
     */
    fun apply(software: String?, mcVersion: String?, want: Boolean?): JsonObject? {
        val plugins = File(backend.serverDirectory, "plugins")

        if (software?.uppercase() !in PLUGIN_SOFTWARE || want == false) {
            val removed = removeOurs(plugins)

            return if (want == null && !removed) null else JsonObject().put("installed", false).put("own", false)
        }

        if (want == null) return null

        if (ownJar(plugins) != null) {
            // The customer's own ViaVersion runs; ours would be a duplicate plugin.
            removeOurs(plugins)

            return JsonObject().put("installed", true).put("own", true)
        }

        val build = latest(mcVersion)
        val part = File(plugins, ".pano-$JAR.part")

        plugins.mkdirs()
        part.delete()
        download(build.url, part, build.sha1)
        Files.move(part.toPath(), File(plugins, JAR).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        saveState(JsonObject().put("file", JAR).put("version", build.version))

        return JsonObject().put("installed", true).put("own", false).put("version", build.version)
    }

    /** The ViaVersion build pano-node installed (null = none of ours). */
    fun installedVersion(): String? = state()?.getString("version")

    /** A ViaVersion jar in [plugins] that is not ours (null = none). */
    fun ownJar(plugins: File): File? {
        val ours = state()?.getString("file")

        return plugins.listFiles().orEmpty().firstOrNull { it.isFile && it.name.endsWith(".jar") && it.name != ours && it.name != JAR && isViaVersion(it) }
    }

    private data class Build(val url: String, val version: String, val sha1: String)

    /** The newest ViaVersion release on Modrinth for the `paper` loader and [mcVersion]. */
    private fun latest(mcVersion: String?): Build {
        if (mcVersion == null || !HostSoftwareResolver.isSafeSegment(mcVersion)) {
            throw ControlException(422, "VIAVERSION_UNSUPPORTED", "No ViaVersion without a game version.")
        }

        val query = "loaders=" + URLEncoder.encode("[\"paper\"]", Charsets.UTF_8) +
            "&game_versions=" + URLEncoder.encode("[\"$mcVersion\"]", Charsets.UTF_8)
        val versions = runCatching { JsonArray(get("$MODRINTH/project/$PROJECT/version?include_changelog=false&$query")) }
            .getOrElse { throw ControlException(502, "UPSTREAM_ERROR", "Modrinth did not answer: ${it.message}") }
        val release = versions.mapNotNull { it as? JsonObject }
            .filter { it.getString("version_type") == "release" }
            .maxByOrNull { it.getString("date_published").orEmpty() }
            ?: throw ControlException(422, "VIAVERSION_UNSUPPORTED", "ViaVersion has no release for $mcVersion.")
        val file = release.getJsonArray("files")?.mapNotNull { it as? JsonObject }
            ?.let { files -> files.firstOrNull { it.getBoolean("primary", false) } ?: files.firstOrNull() }
        val url = file?.getString("url")?.takeIf { it.startsWith("https://cdn.modrinth.com/") }
        val sha1 = file?.getJsonObject("hashes")?.getString("sha1")?.lowercase()?.takeIf { SHA1.matches(it) }
        val number = release.getString("version_number")?.takeIf { SEGMENT.matches(it) }

        if (url == null || sha1 == null || number == null) {
            throw ControlException(502, "UPSTREAM_ERROR", "Modrinth has no checked ViaVersion file for $mcVersion.")
        }

        return Build(url, number, sha1)
    }

    /** Ours goes (the jar and the state); its `plugins/ViaVersion` config folder stays for the next time. True = removed. */
    private fun removeOurs(plugins: File): Boolean {
        val state = state() ?: return File(plugins, JAR).takeIf { it.isFile }?.delete() == true
        val file = File(plugins, state.getString("file") ?: JAR)

        file.delete()
        stateFile()?.delete()

        return true
    }

    private fun stateFile(): File? = stateDir?.let { File(it, STATE_FILE) }

    private fun state(): JsonObject? = stateFile()?.takeIf { it.isFile }?.let { runCatching { JsonObject(it.readText()) }.getOrNull() }

    private fun saveState(state: JsonObject) {
        val file = stateFile() ?: return

        file.parentFile.mkdirs()
        file.writeText(state.encodePrettily())
    }

    companion object {
        /** ViaVersion on Modrinth (GPL-3.0-or-later). */
        const val PROJECT = "P1OZGk5p"
        const val MODRINTH = "https://api.modrinth.com/v2"

        /** Ours in `plugins/`. */
        const val JAR = "ViaVersion-pano.jar"
        const val STATE_FILE = "viaversion.json"

        /** Servers that load Bukkit plugins and run Geyser as one. */
        val PLUGIN_SOFTWARE = setOf("PAPER", "SPIGOT", "PURPUR")

        private val SEGMENT = Regex("^[A-Za-z0-9._+-]{1,64}$")
        private val SHA1 = Regex("^[0-9a-f]{40}$")
        private val NAME = Regex("""(?m)^name:\s*['"]?ViaVersion['"]?\s*$""")

        /** Whether [jar]'s `plugin.yml` / `paper-plugin.yml` names the plugin `ViaVersion`. */
        fun isViaVersion(jar: File): Boolean = runCatching {
            ZipFile(jar).use { zip ->
                listOf("plugin.yml", "paper-plugin.yml").any { name ->
                    zip.getEntry(name)?.let { entry -> zip.getInputStream(entry).use { NAME.containsMatchIn(it.readBytes().decodeToString()) } } == true
                }
            }
        }.getOrDefault(false)
    }
}
