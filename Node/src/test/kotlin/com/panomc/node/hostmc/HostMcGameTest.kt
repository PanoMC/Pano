package com.panomc.node.hostmc

import com.panomc.node.net.SyncSchedulesMessage
import com.panomc.node.server.ServerProcess
import com.panomc.node.server.ServerProperties
import com.panomc.node.server.ServerSpec
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class HostMcGameTest {
    @TempDir
    lateinit var dir: File

    private val serverDir get() = File(dir, "servers/main")

    private fun request(software: String, geyser: Boolean = false, version: String = "1.21.4") =
        HostInstall.Request(software, version, null, geyser, true)

    @Test
    fun `bedrock is refused on arm64`() {
        val installer = BedrockInstaller(FakeBackend(serverDir), FrameSink(), { _, _ -> }, { "x" }, arch = { "aarch64" })

        val error = runCatching { installer.install("t", request("BEDROCK", version = "1.21.50.07")) }.exceptionOrNull()

        assertEquals("BEDROCK_ARCH_UNSUPPORTED", (error as ControlException).code)
    }

    @Test
    fun `bedrock unpacks the zip, keeps the owner's files and registers a native server`() {
        serverDir.mkdirs()
        File(serverDir, "server.properties").writeText("server-name=Mine\n")

        val zip = File(dir, "bedrock.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            mapOf("bedrock_server" to "ELF", "server.properties" to "server-name=Dedicated Server\n", "behavior_packs/a.json" to "{}")
                .forEach { (name, text) ->
                    out.putNextEntry(ZipEntry(name))
                    out.write(text.toByteArray())
                    out.closeEntry()
                }
        }

        var registered: ServerSpec? = null
        var downloaded: String? = null
        val installer = BedrockInstaller(
            FakeBackend(serverDir), FrameSink(), { _, spec -> registered = spec }, { "kabuk" },
            download = { url, file -> downloaded = url; zip.copyTo(file, overwrite = true) },
            arch = { "x64" }
        )

        installer.install("t", request("BEDROCK", version = "1.21.50.07"))

        assertEquals("https://www.minecraft.net/bedrockdedicatedserver/bin-linux/bedrock-server-1.21.50.07.zip", downloaded)
        assertEquals("server-name=Mine\n", File(serverDir, "server.properties").readText())
        assertTrue(File(serverDir, "behavior_packs/a.json").isFile)
        assertEquals("bedrock", registered!!.software)
        assertEquals("bedrock_server", registered!!.jar)
        assertTrue(registered!!.isNative)
        assertEquals(listOf("/usr/bin/env", "LD_LIBRARY_PATH=.", "./bedrock_server"), ServerProcess.buildCommand("java", "bedrock_server", registered!!))
    }

    @Test
    fun `bedrock latest comes from Mojang's download API and nowhere else`() {
        val api = """{"result":{"links":[{"downloadType":"serverBedrockWindows","downloadUrl":"https://www.minecraft.net/w.zip"},
            {"downloadType":"serverBedrockLinux","downloadUrl":"https://www.minecraft.net/bin-linux/bedrock-server-1.21.60.10.zip"}]}}"""
        val installer = BedrockInstaller(FakeBackend(serverDir), FrameSink(), { _, _ -> }, { "x" }, fetch = { api })

        assertEquals("https://www.minecraft.net/bin-linux/bedrock-server-1.21.60.10.zip", installer.resolve("latest"))

        val evil = BedrockInstaller(FakeBackend(serverDir), FrameSink(), { _, _ -> }, { "x" },
            fetch = { """{"result":{"links":[{"downloadType":"serverBedrockLinux","downloadUrl":"https://evil.example/b.zip"}]}}""" })

        assertEquals("UPSTREAM_REFUSED", (runCatching { evil.resolve("latest") }.exceptionOrNull() as ControlException).code)
    }

    @Test
    fun `geyser and floodgate go in as plugins and come out again`() {
        val urls = mutableListOf<String>()
        val setup = GeyserSetup(FakeBackend(serverDir), downloads = fakeDownloads(urls))
        val result = JsonObject()

        setup.afterInstall("t", request("PAPER", geyser = true), result)

        assertTrue(result.getBoolean("geyser"))
        assertTrue(File(serverDir, "plugins/Geyser-Spigot.jar").isFile)
        assertTrue(File(serverDir, "plugins/floodgate-spigot.jar").isFile)
        assertTrue(File(serverDir, "plugins/Geyser-Spigot/config.yml").readText().contains("auth-type: floodgate"))
        assertEquals(
            "https://download.geysermc.org/v2/projects/geyser/versions/2.12.1/builds/1325/downloads/spigot",
            urls.first()
        )

        setup.afterInstall("t", request("PAPER", geyser = false), result)

        assertFalse(result.getBoolean("geyser"))
        assertFalse(File(serverDir, "plugins/Geyser-Spigot.jar").exists())
        assertFalse(File(serverDir, "plugins/floodgate-spigot.jar").exists())
    }

    @Test
    fun `geyser takes NetherNet on the Portal address and RakNet, STUN off`() {
        val fresh = GeyserSetup.portalConfig(GeyserSetup.DEFAULT_CONFIG, "203.0.113.7:19201")
        val generated = "bedrock:\n  port: 19132\n  webrtc-port: 0\n  transport: nethernet\n  signaling:\n    mode: builtin\n" +
            "    advertise-addresses:\n      - \"1.2.3.4:1\"\n      - \"5.6.7.8:2\"\n    stun-discovery: true\n" +
            "advanced:\n  bedrock:\n    signaling-trusted-proxies: []\n    prefer-signaling-proxy-address: false\n    other: 1\n" +
            "    haproxy-protocol-whitelisted-ips: []\n"
        val patched = GeyserSetup.portalConfig(generated, "203.0.113.7:19201")

        listOf(fresh, patched).forEach { config ->
            assertTrue("  transport: both" in config && "  webrtc-port: 19133" in config && "    stun-discovery: false" in config, config)
            assertTrue("    advertise-addresses:\n      - \"203.0.113.7:19201\"\n    stun-discovery" in config, config)
            assertTrue("    signaling-trusted-proxies:\n      - \"10.0.0.0/8\"" in config && "    prefer-signaling-proxy-address: true" in config, config)
            assertTrue("    haproxy-protocol-whitelisted-ips:\n      - \"10.0.0.0/8\"" in config, config)
        }
        assertTrue("    mode: builtin" in patched && "    other: 1" in patched && "1.2.3.4" !in patched)
        assertEquals(patched, GeyserSetup.portalConfig(patched, "203.0.113.7:19201"))
        // No address from the agent (an old Portal): the advertised one stays as it is.
        assertTrue("1.2.3.4" in GeyserSetup.portalConfig(generated, null))
        assertTrue("evil" !in GeyserSetup.portalConfig(generated, "evil\n  x: 1"))
    }

    @Test
    fun `geyser sends a PROXY header only to a server that reads one`() {
        val generated = "advanced:\n  java:\n    use-haproxy-protocol: false\n"

        assertTrue("    use-haproxy-protocol: true" in GeyserSetup.portalConfig(generated, null, proxy = true))
        assertEquals(generated, GeyserSetup.portalConfig(generated, null, proxy = false))
        assertEquals(generated, GeyserSetup.portalConfig(generated, null))

        val paper = GeyserSetup.PLATFORMS.getValue("PAPER")

        assertFalse(GeyserSetup.serverReadsProxy(serverDir, paper))
        ProxyProtocolSetup.enablePaper(File(serverDir, ProxyProtocolSetup.PAPER_GLOBAL))
        assertTrue(GeyserSetup.serverReadsProxy(serverDir, paper))
        assertFalse(GeyserSetup.serverReadsProxy(serverDir, GeyserSetup.PLATFORMS.getValue("FABRIC")))
    }

    @Test
    fun `node start puts a new Portal address into an existing Geyser config`() {
        GeyserSetup(FakeBackend(serverDir), advertise = "203.0.113.7:19201", downloads = fakeDownloads())
            .afterInstall("t", request("PAPER", geyser = true), JsonObject())

        GeyserSetup(FakeBackend(serverDir), advertise = "198.51.100.2:19300").refresh()

        assertTrue("198.51.100.2:19300" in File(serverDir, "plugins/Geyser-Spigot/config.yml").readText())
    }

    @Test
    fun `geyser on fabric is a mod`() {
        val setup = GeyserSetup(FakeBackend(serverDir), downloads = fakeDownloads())

        setup.afterInstall("t", request("FABRIC", geyser = true), JsonObject())

        assertTrue(File(serverDir, "mods/Geyser-Fabric.jar").isFile)
        assertTrue(File(serverDir, "config/Geyser-Fabric/config.yml").isFile)
    }

    @Test
    fun `paper reads PROXY protocol after the install, vanilla cannot`() {
        val setup = ProxyProtocolSetup(FakeBackend(serverDir), fetch = { "[]" }, download = { _, _, _ -> })
        val paper = JsonObject()

        setup.afterInstall("t", request("PAPER"), paper)

        assertTrue(paper.getBoolean("proxyProtocol"))
        assertTrue(File(serverDir, "config/paper-global.yml").readText().contains("  proxy-protocol: true"))

        val vanilla = JsonObject()
        setup.afterInstall("t", request("VANILLA"), vanilla)
        assertFalse(vanilla.getBoolean("proxyProtocol"))
    }

    @Test
    fun `paper 1_18 and older use settings in paper yml`() {
        assertTrue(ProxyProtocolSetup.legacyPaper("1.18.2"))
        assertTrue(ProxyProtocolSetup.legacyPaper("1.12"))
        assertFalse(ProxyProtocolSetup.legacyPaper("1.19"))
        assertFalse(ProxyProtocolSetup.legacyPaper("26.1"))

        val file = File(serverDir, "paper.yml")
        serverDir.mkdirs()
        file.writeText("config-version: 24\nsettings:\n  proxy-protocol: false\n  velocity-support:\n    enabled: false\n")
        ProxyProtocolSetup.enablePaper(file, "settings")
        assertTrue(file.readText().contains("settings:\n  proxy-protocol: true"))
        assertTrue(file.readText().contains("    enabled: false"))
    }

    @Test
    fun `an existing paper config keeps its other lines`() {
        val text = "_version: 29\nproxies:\n  bungee-cord:\n    online-mode: true\n  proxy-protocol: false\n  velocity:\n    enabled: false\nscoreboards: {}\n"
        val updated = ProxyProtocolSetup.withProxyProtocol(text)

        assertTrue(updated.contains("  proxy-protocol: true"))
        assertFalse(updated.contains("proxy-protocol: false"))
        assertTrue(updated.contains("    online-mode: true"))

        assertTrue(ProxyProtocolSetup.withProxyProtocol("a: 1\n").endsWith("proxies:\n  proxy-protocol: true\n"))
        assertTrue(ProxyProtocolSetup.withProxyProtocol("proxies:\n  velocity:\n    enabled: false\n").contains("proxies:\n  proxy-protocol: true"))
    }

    @Test
    fun `modded servers get the proxy-protocol mod from Modrinth`() {
        val fetched = mutableListOf<String>()
        var saved: File? = null
        val setup = ProxyProtocolSetup(
            FakeBackend(serverDir),
            fetch = { url ->
                fetched += url
                if (url.contains(ProxyProtocolSetup.HAPROXY_COMPAT.project)) "[]"
                else """[{"files":[{"primary":true,"url":"https://cdn.modrinth.com/data/x/pp.jar","hashes":{"sha1":"aa"}}]}]"""
            },
            download = { _, file, _ -> saved = file }
        )
        val result = JsonObject()

        setup.afterInstall("t", request("NEOFORGE"), result)

        // HAProxyCompat has no build: falls back to ProperProxyProtocol.
        assertTrue(result.getBoolean("proxyProtocol"))
        assertEquals(2, fetched.size)
        assertTrue(fetched[0].startsWith("https://api.modrinth.com/v2/project/${ProxyProtocolSetup.HAPROXY_COMPAT.project}/version?"))
        assertTrue(fetched[1].contains(ProxyProtocolSetup.PROPER_PROXY_PROTOCOL.project))
        assertEquals("pano-proxy-protocol-neoforge.jar", saved!!.name)

        val none = ProxyProtocolSetup(FakeBackend(serverDir), fetch = { "[]" }, download = { _, _, _ -> })
        val missing = JsonObject()
        none.afterInstall("t", request("FORGE"), missing)
        assertFalse(missing.getBoolean("proxyProtocol"))

        val broken = ProxyProtocolSetup(FakeBackend(serverDir), fetch = { throw RuntimeException("down") }, download = { _, _, _ -> })
        val offline = JsonObject()
        broken.afterInstall("t", request("FABRIC"), offline)
        assertFalse(offline.getBoolean("proxyProtocol"))
    }

    @Test
    fun `proxy-protocol mods get their config`() {
        val found = """[{"files":[{"primary":true,"url":"https://cdn.modrinth.com/data/x/pp.jar"}]}]"""
        val setup = ProxyProtocolSetup(FakeBackend(serverDir), fetch = { found }, download = { _, _, _ -> })

        setup.afterInstall("t", request("FABRIC"), JsonObject())

        val config = JsonObject(File(serverDir, "config/proxy_protocol_support.json").readText())
        assertTrue(config.getBoolean("enableProxyProtocol"))
        assertTrue(config.getJsonArray("proxyServerIPs").contains("172.16.0.0/12"))

        setup.afterInstall("t", request("NEOFORGE"), JsonObject())
        val toml = File(serverDir, "config/haproxycompat-common.toml").readText()
        assertTrue(toml.contains("require_proxy_protocol = false"))
        assertTrue(toml.contains("trusted_proxies = [\"10.0.0.0/8\""))
    }

    private fun settings(backend: FakeBackend, synced: MutableList<SyncSchedulesMessage> = mutableListOf(), events: HostEvents = HostEvents()):
        Pair<HostMcController, HostServerSettings> {
        val (controller, _) = controllerFor(backend, events)
        val settings = HostServerSettings(backend, File(dir, "node"), events) { synced += it }
        settings.register(controller)
        return controller to settings
    }

    @Test
    fun `properties are read and written through the allow-list only`() {
        serverDir.mkdirs()
        File(serverDir, "server.properties").writeText("motd=Hi\nserver-port=25565\nrcon.password=x\n")
        val (controller, _) = settings(FakeBackend(serverDir).apply { installed = true; state = "STOPPED" })

        val values = call(controller, "properties.get").body.getJsonObject("result")
        assertEquals("Hi", values.getString("motd"))
        assertFalse(values.containsKey("server-port"))
        assertFalse(values.containsKey("rcon.password"))

        assertEquals("INVALID_INPUT", errorCode(call(controller, "properties.put", JsonObject().put("values", JsonObject().put("server-port", "1")))))
        assertEquals(200, call(controller, "properties.put", JsonObject().put("values", JsonObject().put("max-players", 50))).status)
        assertEquals("50", ServerProperties.read(File(serverDir, "server.properties"))["max-players"])
        assertEquals("25565", ServerProperties.read(File(serverDir, "server.properties"))["server-port"])
    }

    @Test
    fun `player changes are commands when running and wait for the start when stopped`() {
        val backend = FakeBackend(serverDir).apply { installed = true; software = "paper"; state = "RUNNING" }
        val (controller, settings) = settings(backend)

        call(controller, "players.op", JsonObject().put("name", "Notch").put("op", true))
        call(controller, "players.ban", JsonObject().put("name", "Griefer").put("ban", true).put("reason", "tnt\nspam"))
        call(controller, "players.whitelist", JsonObject().put("name", "Steve").put("add", true))
        assertEquals(listOf("op Notch", "ban Griefer tnt spam", "whitelist add Steve"), backend.commands)
        assertEquals("INVALID_INPUT", errorCode(call(controller, "players.op", JsonObject().put("name", "bad name;").put("op", true))))

        backend.state = "STOPPED"
        backend.commands.clear()

        val queued = call(controller, "players.op", JsonObject().put("name", "Alex").put("op", false)).body.getJsonObject("result")
        assertEquals(true, queued.getBoolean("pending"))
        assertEquals(JsonArray().add("deop Alex"), call(controller, "players.list").body.getJsonObject("result").getJsonArray("pending"))

        backend.state = "RUNNING"
        settings.flushPending()
        assertTrue("deop Alex" in backend.commands)
        assertEquals(JsonArray(), call(controller, "players.list").body.getJsonObject("result").getJsonArray("pending"))

        backend.state = "STOPPED"
        call(controller, "players.whitelistMode", JsonObject().put("enabled", true))
        assertEquals("true", ServerProperties.read(File(serverDir, "server.properties"))["white-list"])
    }

    @Test
    fun `a Bedrock player on a Floodgate server is whitelisted through fwhitelist`() {
        val backend = FakeBackend(serverDir).apply { installed = true; software = "paper"; state = "RUNNING" }
        val (controller, _) = settings(backend)

        // No Floodgate: a prefixed name is refused with a hint.
        assertEquals("INVALID_INPUT", errorCode(call(controller, "players.whitelist", JsonObject().put("name", ".Steve").put("add", true))))

        File(serverDir, "plugins").mkdirs()
        File(serverDir, "plugins/floodgate-spigot.jar").writeText("jar")

        call(controller, "players.whitelist", JsonObject().put("name", ".Cool_Player").put("add", true))
        call(controller, "players.whitelist", JsonObject().put("name", ".Steve").put("add", false))
        call(controller, "players.op", JsonObject().put("name", ".Cool Player").put("op", true))
        call(controller, "players.whitelist", JsonObject().put("name", "Notch").put("add", true))
        assertEquals(listOf("fwhitelist add \"Cool Player\"", "fwhitelist remove Steve", "op .Cool_Player", "whitelist add Notch"), backend.commands)

        // A changed prefix in Floodgate's config.
        File(serverDir, "plugins/floodgate").mkdirs()
        File(serverDir, "plugins/floodgate/config.yml").writeText("key-file-name: key.pem\nusername-prefix: \"+\" # comment\nreplace-spaces: false\n")
        backend.commands.clear()
        call(controller, "players.whitelist", JsonObject().put("name", "+Alex").put("add", true))
        assertEquals("INVALID_INPUT", errorCode(call(controller, "players.whitelist", JsonObject().put("name", ".Alex").put("add", true))))
        assertEquals(listOf("fwhitelist add Alex"), backend.commands)
    }

    @Test
    fun `Floodgate names follow its config`() {
        assertEquals(HostServerSettings.FloodgateNames(".", true), HostServerSettings.FloodgateNames.read(null))
        assertEquals(HostServerSettings.FloodgateNames("*", true), HostServerSettings.FloodgateNames.read("username-prefix: \"\"\n"))

        val names = HostServerSettings.FloodgateNames()
        assertEquals(HostServerSettings.FloodgatePlayer("Cool Player", ".Cool_Player"), HostServerSettings.bedrockPlayer(".Cool Player", names))
        assertEquals(null, HostServerSettings.bedrockPlayer(".bad;name", names))
        assertEquals(null, HostServerSettings.bedrockPlayer("Steve", names))
    }

    @Test
    fun `bedrock uses the allow list and has no ban`() {
        val backend = FakeBackend(serverDir).apply { installed = true; software = "bedrock"; state = "RUNNING" }
        val (controller, _) = settings(backend)

        call(controller, "players.whitelist", JsonObject().put("name", "Cool Player").put("add", true))
        assertEquals(listOf("allowlist add \"Cool Player\""), backend.commands)
        assertEquals("UNSUPPORTED", errorCode(call(controller, "players.ban", JsonObject().put("name", "x").put("ban", true))))
    }

    @Test
    fun `schedules are stored, synced to the runner and backups become events`() {
        val synced = mutableListOf<SyncSchedulesMessage>()
        val events = HostEvents()
        val subscription = events.subscribe()
        val (controller, settings) = settings(FakeBackend(serverDir), synced, events)

        val restart = call(controller, "schedules.put", JsonObject().put("cron", "0 4 * * *").put("action", "restart"))
            .body.getJsonObject("result")
        call(controller, "schedules.put", JsonObject().put("id", "b1").put("cron", "30 3 * * *").put("action", "backup").put("timezone", "UTC"))
        assertEquals("INVALID_INPUT", errorCode(call(controller, "schedules.put", JsonObject().put("cron", "nope").put("action", "restart"))))
        assertEquals("INVALID_INPUT", errorCode(call(controller, "schedules.put", JsonObject().put("cron", "0 4 * * *").put("action", "command"))))

        assertEquals(2, call(controller, "schedules.list").body.getJsonArray("result").size())

        val last = synced.last()
        assertEquals("main", last.serverUuid)
        assertEquals(1, last.schedules!!.size)
        assertEquals("POWER", last.schedules!!.single().tasks!!.single().kind)

        val at = ZonedDateTime.of(2026, 12, 1, 3, 30, 5, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
        settings.tickBackups(at)
        settings.tickBackups(at + 1000)

        val event = subscription.next(100)!!
        assertEquals("schedule", event.getString("type"))
        assertEquals("b1", event.getString("id"))
        assertEquals(null, subscription.next(10))

        call(controller, "schedules.delete", JsonObject().put("id", restart.getString("id")))
        assertEquals(1, call(controller, "schedules.list").body.getJsonArray("result").size())
        assertEquals(0, synced.last().schedules!!.size)
    }
}
