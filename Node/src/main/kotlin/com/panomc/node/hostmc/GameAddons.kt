package com.panomc.node.hostmc

import com.panomc.node.util.Downloader
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import java.io.File
import java.net.URLEncoder

/**
 * Geyser + Floodgate on a Java server (the `geyser` switch): Bedrock players join the Java server.
 *
 * Plugins on Paper / Spigot / Purpur, mods on Fabric / NeoForge, from GeyserMC's own download API.
 * Switched off, both jars are removed again (their config folders stay, for the next time). A
 * first config is written only where none exists: Bedrock on 19132 inside the container (the agent
 * maps the allocated UDP port onto it) and Floodgate as the auth type.
 */
class GeyserSetup(
    private val backend: HostMcBackend,
    private val download: (String, File) -> Unit = { url, file -> Downloader.download(url, file) { } }
) : HostInstall.Step {
    override fun afterInstall(taskId: String, request: HostInstall.Request, result: JsonObject) {
        val platform = PLATFORMS[request.software]
        val directory = backend.serverDirectory

        if (platform == null) {
            result.put("geyser", false)

            return
        }

        val target = File(directory, if (platform.mods) "mods" else "plugins")

        // Off, or a reinstall over an older pair: what is there goes first.
        target.listFiles().orEmpty()
            .filter { file -> file.isFile && JAR_NAMES.any { file.name.lowercase().startsWith(it) } && file.name.endsWith(".jar") }
            .forEach { it.delete() }

        if (!request.geyser) {
            result.put("geyser", false)

            return
        }

        target.mkdirs()

        download(downloadUrl("geyser", platform.id), File(target, "Geyser-${platform.label}.jar"))
        download(downloadUrl("floodgate", platform.id), File(target, "floodgate-${platform.id}.jar"))

        val configDirectory = File(directory, if (platform.mods) "config/Geyser-${platform.label}" else "plugins/Geyser-${platform.label}")
        val config = File(configDirectory, "config.yml")

        if (!config.exists()) {
            configDirectory.mkdirs()
            config.writeText(DEFAULT_CONFIG)
        }

        result.put("geyser", true)
    }

    data class Platform(val id: String, val label: String, val mods: Boolean)

    companion object {
        val PLATFORMS = mapOf(
            "PAPER" to Platform("spigot", "Spigot", false),
            "SPIGOT" to Platform("spigot", "Spigot", false),
            "PURPUR" to Platform("spigot", "Spigot", false),
            "FABRIC" to Platform("fabric", "Fabric", true),
            "NEOFORGE" to Platform("neoforge", "NeoForge", true)
        )

        private val JAR_NAMES = listOf("geyser-", "floodgate-", "floodgate.")

        fun downloadUrl(project: String, platform: String) =
            "https://download.geysermc.org/v2/projects/$project/versions/latest/builds/latest/downloads/$platform"

        const val DEFAULT_CONFIG = "# Written by Pano Host; Geyser adds its other settings on the first start.\n" +
            "bedrock:\n  port: 19132\n  clone-remote-port: false\n" +
            "remote:\n  auth-type: floodgate\n"
    }
}

/**
 * Real player addresses behind the hostname router: the router sends PROXY protocol v2 only where
 * the server reads it, and this switches the reading on per software.
 *
 * - Paper / Purpur: `proxies.proxy-protocol: true` in `config/paper-global.yml`;
 * - Fabric / Forge / NeoForge: a proxy-protocol mod in `mods/`, resolved from Modrinth for the
 *   loader and game version ([MOD_PROJECT]);
 * - Vanilla / Spigot / Bedrock: not possible; `proxyProtocol: false` tells the control plane to
 *   route without the header.
 *
 * The answer lands in the install's DONE frame as `proxyProtocol`, so the router is configured
 * from what the server can really read, not from what was hoped.
 */
class ProxyProtocolSetup(
    private val backend: HostMcBackend,
    private val fetch: (String) -> String = HostSoftwareResolver::httpGet,
    private val download: (String, File, String?) -> Unit = { url, file, sha1 -> Downloader.download(url, file, sha1 = sha1) { } }
) : HostInstall.Step {
    override fun afterInstall(taskId: String, request: HostInstall.Request, result: JsonObject) {
        val directory = backend.serverDirectory

        val enabled = when (request.software) {
            "PAPER", "PURPUR" -> {
                enablePaper(File(directory, PAPER_GLOBAL))

                true
            }

            "FABRIC", "FORGE", "NEOFORGE" -> installMod(directory, request.software.lowercase(), request.mcVersion)

            else -> false
        }

        result.put("proxyProtocol", enabled)
    }

    private fun installMod(directory: File, loader: String, mcVersion: String): Boolean {
        val mods = File(directory, "mods")

        mods.listFiles().orEmpty().filter { it.name.startsWith(MOD_FILE_PREFIX) }.forEach { it.delete() }

        val query = "loaders=" + URLEncoder.encode("[\"$loader\"]", Charsets.UTF_8) +
            "&game_versions=" + URLEncoder.encode("[\"$mcVersion\"]", Charsets.UTF_8)

        val versions = try {
            JsonArray(fetch("https://api.modrinth.com/v2/project/$MOD_PROJECT/version?$query"))
        } catch (_: Exception) {
            return false
        }

        val file = versions.mapNotNull { it as? JsonObject }.firstOrNull()
            ?.getJsonArray("files")?.mapNotNull { it as? JsonObject }
            ?.let { files -> files.firstOrNull { it.getBoolean("primary", false) } ?: files.firstOrNull() }
            ?: return false

        val url = file.getString("url") ?: return false

        if (!url.startsWith("https://cdn.modrinth.com/")) {
            return false
        }

        mods.mkdirs()
        download(url, File(mods, "$MOD_FILE_PREFIX$loader.jar"), file.getJsonObject("hashes")?.getString("sha1"))

        return true
    }

    companion object {
        const val PAPER_GLOBAL = "config/paper-global.yml"

        /** Modrinth project of the proxy-protocol mod for Fabric / Forge / NeoForge. */
        const val MOD_PROJECT = "proxy-protocol-support"

        private const val MOD_FILE_PREFIX = "pano-proxy-protocol-"

        /**
         * Sets `proxies.proxy-protocol: true` in a Paper global config, keeping every other line.
         * A missing file gets just that block: Paper fills in its defaults around it on start.
         */
        fun enablePaper(file: File) {
            if (!file.isFile) {
                file.parentFile?.mkdirs()
                file.writeText("proxies:\n  proxy-protocol: true\n")

                return
            }

            file.writeText(withProxyProtocol(file.readText()))
        }

        fun withProxyProtocol(text: String): String {
            val lines = text.lines().toMutableList()
            val section = lines.indexOfFirst { it.trimEnd() == "proxies:" }

            if (section < 0) {
                val body = text.trimEnd('\n')

                return (if (body.isEmpty()) "" else "$body\n") + "proxies:\n  proxy-protocol: true\n"
            }

            var index = section + 1

            while (index < lines.size && (lines[index].isBlank() || lines[index].startsWith(" "))) {
                val line = lines[index]

                if (line.trimStart().startsWith("proxy-protocol:") && line.length - line.trimStart().length == 2) {
                    lines[index] = "  proxy-protocol: true"

                    return lines.joinToString("\n")
                }

                index++
            }

            lines.add(section + 1, "  proxy-protocol: true")

            return lines.joinToString("\n")
        }
    }
}
