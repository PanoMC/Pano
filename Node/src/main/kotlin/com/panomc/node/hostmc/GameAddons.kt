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
 * first config is written only where none exists (Floodgate as the auth type); the Portal settings ([portalConfig]) go
 * into it on every install and every node start ([refresh]), so a new address (a move, a dedicated IP) is in place before
 * the server starts.
 *
 * How Bedrock players come in (owner 2026-12-07, tested with a 26.65 client): over NetherNet, which needs TCP signaling
 * on the address they type and a UDP media port. The Portal's Bedrock router takes `<name>:19132/tcp` and passes the
 * signaling by its `Host` to this container's 19132 (Geyser's built-in signaling, the router as a trusted proxy); the
 * media port is `webrtc-port` 19133, published by the agent on the port named in `PANO_NODE_BEDROCK_ADVERTISE`
 * (`<ip>:<port>`), which Geyser hands to the players. RakNet stays on 19132/udp (`transport: both`) for older clients.
 */
class GeyserSetup(
    private val backend: HostMcBackend,
    private val advertise: String? = System.getenv(ADVERTISE_ENV),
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

        val proxy = serverReadsProxy(directory, platform)

        if (!config.exists()) {
            configDirectory.mkdirs()
            config.writeText(portalConfig(DEFAULT_CONFIG, advertise, proxy))
        } else {
            config.writeText(portalConfig(config.readText(), advertise, proxy))
        }

        result.put("geyser", true)
    }

    /** Node start: the Portal settings go into every Geyser config there is (none = Geyser is off). */
    fun refresh() {
        PLATFORMS.values.distinct().forEach { platform ->
            val config = File(backend.serverDirectory, "${if (platform.mods) "config" else "plugins"}/Geyser-${platform.label}/config.yml")

            if (config.isFile) {
                val text = config.readText()
                val updated = portalConfig(text, advertise, serverReadsProxy(backend.serverDirectory, platform))

                if (updated != text) config.writeText(updated)
            }
        }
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

        /**
         * Whether the server expects a PROXY header on every connection ([ProxyProtocolSetup] ran before this step): Geyser
         * must then send one too, or the server drops its players ("End of stream", seen 2026-12-07 with a 26.65 client).
         */
        fun serverReadsProxy(directory: File, platform: Platform): Boolean =
            if (platform.mods) {
                File(directory, "mods").listFiles().orEmpty().any { it.name.startsWith(ProxyProtocolSetup.MOD_FILE_PREFIX) }
            } else {
                listOf(ProxyProtocolSetup.PAPER_GLOBAL, ProxyProtocolSetup.PAPER_LEGACY)
                    .any { File(directory, it).takeIf(File::isFile)?.readText()?.let(PROXY_ON::containsMatchIn) == true }
            }

        private val PROXY_ON = Regex("""(?m)^\s+proxy-protocol:\s*true\b""")

        /** `<ip>:<port>` players reach the media (`webrtc-port`) on; set by the Portal agent. */
        const val ADVERTISE_ENV = "PANO_NODE_BEDROCK_ADVERTISE"
        const val MEDIA_PORT = 19133

        /** Who may send the player address to the signaling: the Portal's router, on the workload's private network. */
        val TRUSTED_PROXIES = listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")

        /**
         * A fresh config: RakNet + NetherNet on 19132, media on [MEDIA_PORT], STUN off (Portals let no workload out on
         * STUN's ports, and the address is known), the router trusted for the player address.
         */
        val DEFAULT_CONFIG = "# Written by Pano Host; Geyser adds its other settings on the first start.\n" +
            "bedrock:\n  port: 19132\n  clone-remote-port: false\n  transport: both\n  webrtc-port: $MEDIA_PORT\n" +
            "  signaling:\n    mode: builtin\n    advertise-addresses: []\n    stun-discovery: false\n" +
            "remote:\n  auth-type: floodgate\n" +
            "advanced:\n  bedrock:\n    signaling-trusted-proxies: []\n    prefer-signaling-proxy-address: true\n" +
            "    haproxy-protocol-whitelisted-ips: []\n"

        private val TRANSPORT = Regex("""(?m)^  transport: \w+[ \t]*$""")
        private val WEBRTC_PORT = Regex("""(?m)^  webrtc-port: \d+[ \t]*$""")
        private val STUN = Regex("""(?m)^    stun-discovery: \w+[ \t]*$""")
        private val HAPROXY_TO_JAVA = Regex("""(?m)^    use-haproxy-protocol: \w+[ \t]*$""")
        private val PREFER_PROXY = Regex("""(?m)^    prefer-signaling-proxy-address: \w+[ \t]*$""")

        /** A 4-space key with its value: inline (`[]`, a scalar) or a list of 6-space `- …` lines below it. */
        private fun listKey(key: String) = Regex("""(?m)^    $key:[^\n]*(\n      - [^\n]*)*""")

        private fun yamlList(key: String, values: List<String>) =
            if (values.isEmpty()) "    $key: []" else "    $key:\n" + values.joinToString("\n") { "      - \"$it\"" }

        /**
         * The Portal settings in a Geyser config, everything else as it is: `transport: both`, media on [MEDIA_PORT],
         * signaling without STUN, [advertise] as the only advertised address (null = left as it is), the router
         * trusted and its player address preferred, and a PROXY header to the Java server when it reads one ([proxy]; null =
         * left as it is). Keys an old config lacks are left out (Geyser writes them on its next start, the next node start
         * fills them). Idempotent.
         */
        fun portalConfig(text: String, advertise: String?, proxy: Boolean? = null): String {
            var out = text
                .replace(TRANSPORT, "  transport: both")
                .replace(WEBRTC_PORT, "  webrtc-port: $MEDIA_PORT")
                .replace(STUN, "    stun-discovery: false")
                .replace(PREFER_PROXY, "    prefer-signaling-proxy-address: true")
                .replace(listKey("signaling-trusted-proxies")) { yamlList("signaling-trusted-proxies", TRUSTED_PROXIES) }
                // RakNet arrives only through the Portal's Bedrock router (clients before 26.60), with the player's address
                // in a PROXY header; signaling still takes Traefik's connections without one.
                .replace(listKey("haproxy-protocol-whitelisted-ips")) { yamlList("haproxy-protocol-whitelisted-ips", TRUSTED_PROXIES) }

            if (proxy != null) out = out.replace(HAPROXY_TO_JAVA, "    use-haproxy-protocol: $proxy")

            if (advertise != null && ADDRESS.matches(advertise)) {
                out = out.replace(listKey("advertise-addresses")) { yamlList("advertise-addresses", listOf(advertise)) }
            }

            return out
        }

        private val ADDRESS = Regex("""^[0-9a-fA-F.:\[\]]{2,60}:\d{1,5}$""")
    }
}

/**
 * Real player addresses behind the hostname router: the router sends PROXY protocol v2 only where
 * the server reads it, and this switches the reading on per software.
 *
 * - Paper / Purpur / Folia: `proxies.proxy-protocol: true` in `config/paper-global.yml` (1.19+), or
 *   `settings.proxy-protocol: true` in `paper.yml` (1.18 and older);
 * - Fabric / Forge / NeoForge: a proxy-protocol mod in `mods/`, resolved from Modrinth for the
 *   loader and game version ([MODS], first match wins; none matches = `false`);
 * - Vanilla / Spigot / Bedrock: not possible; `proxyProtocol: false` tells the control plane to
 *   route without the header.
 * - Velocity: `haproxy-protocol = true` under `[advanced]` in `velocity.toml`; BungeeCord: `proxy_protocol: true` on its
 *   listener in `config.yml` (owner 2026-12-05). A missing file is written with the game port too, which the node's
 *   ProxyPortConfig would otherwise put in before the first start.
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
            "PAPER", "PURPUR", "FOLIA" -> {
                if (legacyPaper(request.mcVersion)) {
                    enablePaper(File(directory, PAPER_LEGACY), "settings")
                } else {
                    enablePaper(File(directory, PAPER_GLOBAL))
                }

                true
            }

            "FABRIC", "FORGE", "NEOFORGE" -> installMod(directory, request.software.lowercase(), request.mcVersion)

            "VELOCITY" -> {
                val file = File(directory, VELOCITY_FILE)

                file.writeText(velocityWithProxyProtocol(if (file.isFile) file.readText() else null))
                true
            }

            "BUNGEECORD" -> {
                val file = File(directory, BUNGEE_FILE)

                file.writeText(bungeeWithProxyProtocol(if (file.isFile) file.readText() else null))
                true
            }

            else -> false
        }

        result.put("proxyProtocol", enabled)
    }

    private fun installMod(directory: File, loader: String, mcVersion: String): Boolean {
        val mods = File(directory, "mods")

        mods.listFiles().orEmpty().filter { it.name.startsWith(MOD_FILE_PREFIX) }.forEach { it.delete() }

        val query = "loaders=" + URLEncoder.encode("[\"$loader\"]", Charsets.UTF_8) +
            "&game_versions=" + URLEncoder.encode("[\"$mcVersion\"]", Charsets.UTF_8)

        // First mod in the loader's list that has a build for this game version wins.
        for (mod in MODS[loader].orEmpty()) {
            val versions = try {
                JsonArray(fetch("https://api.modrinth.com/v2/project/${mod.project}/version?$query"))
            } catch (_: Exception) {
                continue
            }

            val file = versions.mapNotNull { it as? JsonObject }.firstOrNull()
                ?.getJsonArray("files")?.mapNotNull { it as? JsonObject }
                ?.let { files -> files.firstOrNull { it.getBoolean("primary", false) } ?: files.firstOrNull() }
                ?: continue

            val url = file.getString("url") ?: continue

            if (!url.startsWith("https://cdn.modrinth.com/")) {
                continue
            }

            val jar = File(mods, "$MOD_FILE_PREFIX$loader.jar")

            try {
                mods.mkdirs()
                download(url, jar, file.getJsonObject("hashes")?.getString("sha1"))
            } catch (_: Exception) {
                jar.delete()

                continue
            }

            mod.config(loader)?.let { (path, text) ->
                val config = File(directory, path)

                config.parentFile?.mkdirs()
                config.writeText(text)
            }

            return true
        }

        return false
    }

    /** A Modrinth proxy-protocol mod and the config Pano writes for it (path relative to the server, text). */
    data class Mod(val project: String, val config: (loader: String) -> Pair<String, String>?)

    companion object {
        const val PAPER_GLOBAL = "config/paper-global.yml"
        const val VELOCITY_FILE = "velocity.toml"
        const val BUNGEE_FILE = "config.yml"

        /**
         * `velocity.toml` with `haproxy-protocol = true` under `[advanced]`, every other line kept. Velocity fills in what a
         * file leaves out, so a new one is just the bind on the game port and that switch.
         */
        fun velocityWithProxyProtocol(text: String?): String {
            if (text == null) {
                return "bind = \"0.0.0.0:${HostInstall.GAME_PORT}\"\n\n[advanced]\nhaproxy-protocol = true\n"
            }

            val lines = text.lines().toMutableList()
            val existing = lines.indexOfFirst { it.trim().startsWith("haproxy-protocol") }

            if (existing >= 0) {
                lines[existing] = lines[existing].substringBefore("haproxy-protocol") + "haproxy-protocol = true"

                return lines.joinToString("\n")
            }

            val section = lines.indexOfFirst { it.trim() == "[advanced]" }

            if (section >= 0) {
                lines.add(section + 1, "haproxy-protocol = true")

                return lines.joinToString("\n")
            }

            return text.trimEnd() + "\n\n[advanced]\nhaproxy-protocol = true\n"
        }

        /**
         * BungeeCord's `config.yml` with `proxy_protocol: true` on its first listener, every other line kept. A new file is
         * that one listener on the game port; BungeeCord completes it.
         */
        fun bungeeWithProxyProtocol(text: String?): String {
            if (text == null) {
                return "listeners:\n- host: 0.0.0.0:${HostInstall.GAME_PORT}\n  query_port: ${HostInstall.GAME_PORT}\n  proxy_protocol: true\n"
            }

            val lines = text.lines().toMutableList()
            val existing = lines.indexOfFirst { it.trimStart().removePrefix("-").trim().startsWith("proxy_protocol:") }

            if (existing >= 0) {
                lines[existing] = lines[existing].substringBefore("proxy_protocol:") + "proxy_protocol: true"

                return lines.joinToString("\n")
            }

            // The first listener's entry (`- host: …`, its other keys indented two spaces).
            val listeners = lines.indexOfFirst { it.trimEnd() == "listeners:" }
            val first = if (listeners >= 0) (listeners + 1 until lines.size).firstOrNull { lines[it].trimStart().startsWith("- ") } else null

            if (first != null) {
                val indent = lines[first].takeWhile { it == ' ' || it == '-' }.replace('-', ' ')

                lines.add(first + 1, "${indent}proxy_protocol: true")

                return lines.joinToString("\n")
            }

            return text.trimEnd() + "\nlisteners:\n- host: 0.0.0.0:${HostInstall.GAME_PORT}\n  proxy_protocol: true\n"
        }

        /** Paper 1.18 and older: `settings.proxy-protocol` in `paper.yml` (moved to `proxies` in 1.19). */
        const val PAPER_LEGACY = "paper.yml"

        fun legacyPaper(mcVersion: String): Boolean {
            val parts = mcVersion.split('.', '-')
            val major = parts.getOrNull(0)?.toIntOrNull() ?: return false
            val minor = parts.getOrNull(1)?.toIntOrNull() ?: return false

            return major == 1 && minor <= 18
        }

        /**
         * Where the router may connect from: the container's private networks. Loopback may also
         * connect without the header, so local tools keep working.
         */
        val TRUSTED_PROXIES = listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "127.0.0.1/32", "fc00::/7", "::1/128")

        private fun jsonList(values: List<String>) = values.joinToString(", ", "[", "]") { "\"$it\"" }

        /** PanSzelescik/proxy-protocol-support: Fabric/Quilt 1.14 to 26.x, Forge 1.19.x only. Default-deny by IP. */
        val PROXY_PROTOCOL_SUPPORT = Mod("mfONdVnp") {
            "config/proxy_protocol_support.json" to "{\n" +
                "  \"enableProxyProtocol\": true,\n" +
                "  \"proxyServerIPs\": ${jsonList(TRUSTED_PROXIES)},\n" +
                "  \"directAccessIPs\": [\"127.0.0.1\", \"::1\"],\n" +
                "  \"whitelistTCPShieldServers\": false\n}\n"
        }

        /** Atmerek/HAProxyCompat: NeoForge 1.21 to 26.x, Fabric 1.21.6+ and 26.x. */
        val HAPROXY_COMPAT = Mod("qepfBTp0") { loader ->
            if (loader == "neoforge") {
                "config/haproxycompat-common.toml" to "[general]\n" +
                    "    enabled = true\n" +
                    "    require_proxy_protocol = false\n" +
                    "    trusted_proxies = ${jsonList(TRUSTED_PROXIES)}\n" +
                    "    log_connections = false\n"
            } else {
                "config/haproxycompat.json" to "{\n" +
                    "  \"enabled\": true,\n" +
                    "  \"requireProxyProtocol\": false,\n" +
                    "  \"trustedProxies\": ${jsonList(TRUSTED_PROXIES)},\n" +
                    "  \"logConnections\": false\n}\n"
            }
        }

        /** ProjectsForAll/ProperProxyProtocol: Fabric/Forge/NeoForge 1.20.1, 1.21.1 (Fabric 1.21.11); no config, header optional. */
        val PROPER_PROXY_PROTOCOL = Mod("VVMQoiHH") { null }

        /** Per loader, in order of preference; checked against the Modrinth API 2026-12-01. */
        val MODS = mapOf(
            "fabric" to listOf(PROXY_PROTOCOL_SUPPORT, HAPROXY_COMPAT, PROPER_PROXY_PROTOCOL),
            "forge" to listOf(PROXY_PROTOCOL_SUPPORT, PROPER_PROXY_PROTOCOL),
            "neoforge" to listOf(HAPROXY_COMPAT, PROPER_PROXY_PROTOCOL)
        )

        const val MOD_FILE_PREFIX = "pano-proxy-protocol-"

        /**
         * Sets `proxies.proxy-protocol: true` in a Paper global config, keeping every other line.
         * A missing file gets just that block: Paper fills in its defaults around it on start.
         */
        fun enablePaper(file: File, section: String = "proxies") {
            if (!file.isFile) {
                file.parentFile?.mkdirs()
                file.writeText("$section:\n  proxy-protocol: true\n")

                return
            }

            file.writeText(withProxyProtocol(file.readText(), section))
        }

        fun withProxyProtocol(text: String, name: String = "proxies"): String {
            val lines = text.lines().toMutableList()
            val section = lines.indexOfFirst { it.trimEnd() == "$name:" }

            if (section < 0) {
                val body = text.trimEnd('\n')

                return (if (body.isEmpty()) "" else "$body\n") + "$name:\n  proxy-protocol: true\n"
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
