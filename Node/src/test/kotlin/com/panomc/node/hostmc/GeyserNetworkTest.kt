package com.panomc.node.hostmc

import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Base64

/** GeyserMC's download API and Modrinth as seen 2026-12-08, with [build] as the newest Geyser / Floodgate build. */
fun fakeDownloads(urls: MutableList<String> = mutableListOf(), build: () -> Int = { 1325 }): GeyserDownloads = GeyserDownloads(
    get = { url ->
        if (url.startsWith(GeyserDownloads.MODRINTH)) {
            """[{"version_number":"2.2.7-b69","files":[{"primary":true,"url":"https://cdn.modrinth.com/data/bWrNNfkb/f.jar","hashes":{"sha1":"${"1".repeat(40)}"}}]}]"""
        } else {
            val ids = listOf("spigot", "velocity", "bungeecord", "bungee", "fabric", "neoforge")
            """{"version":"2.12.1","build":${build()},"downloads":{${ids.joinToString(",") { """"$it":{"sha256":"${"a".repeat(64)}"}""" }}}}"""
        }
    },
    download = { url, file, sha256, sha1 ->
        // Every jar is checked against a published hash.
        check(sha256 != null || sha1 != null) { "no hash for $url" }
        urls += url
        file.parentFile.mkdirs()
        file.writeText("jar $url")
    }
)

class GeyserNetworkTest {
    @TempDir
    lateinit var dir: File

    private val serverDir get() = File(dir, "servers/main")
    private val stateDir get() = File(dir, "state")

    private fun request(software: String, geyser: Boolean = true, behindProxy: Boolean = false) =
        HostInstall.Request(software, "1.21.4", null, geyser, true, behindProxy)

    @Test
    fun `geyser on velocity is a plugin that sends the PROXY header velocity reads`() {
        val urls = mutableListOf<String>()
        val backend = FakeBackend(serverDir)

        serverDir.mkdirs()
        ProxyProtocolSetup(backend).afterInstall("t", request("VELOCITY"), JsonObject())

        val result = JsonObject()
        GeyserSetup(backend, downloads = fakeDownloads(urls), stateDir = stateDir).afterInstall("t", request("VELOCITY"), result)

        assertTrue(result.getBoolean("geyser"))
        assertEquals("1325", result.getString("geyserBuild"))
        assertTrue(File(serverDir, "plugins/Geyser-Velocity.jar").isFile)
        assertTrue(File(serverDir, "plugins/floodgate-velocity.jar").isFile)
        assertTrue(urls.any { it.endsWith("/geyser/versions/2.12.1/builds/1325/downloads/velocity") })
        assertTrue(urls.any { it.endsWith("/floodgate/versions/2.12.1/builds/1325/downloads/velocity") })
        assertTrue("    use-haproxy-protocol: true" in File(serverDir, "plugins/Geyser-Velocity/config.yml").readText())
        assertTrue(serverDir.walkTopDown().none { it.name.endsWith(".part") })
    }

    @Test
    fun `bungeecord reads the header only when its listener does`() {
        val bungee = GeyserSetup.PLATFORMS.getValue("BUNGEECORD")

        serverDir.mkdirs()
        File(serverDir, "config.yml").writeText("listeners:\n- host: 0.0.0.0:25565\n  proxy_protocol: false\n")
        assertFalse(GeyserSetup.serverReadsProxy(serverDir, bungee))

        File(serverDir, "config.yml").writeText(ProxyProtocolSetup.bungeeWithProxyProtocol(File(serverDir, "config.yml").readText()))
        assertTrue(GeyserSetup.serverReadsProxy(serverDir, bungee))
        assertEquals("plugins/Geyser-BungeeCord", bungee.geyserDir)
    }

    @Test
    fun `floodgate on fabric comes from modrinth with its sha1`() {
        val urls = mutableListOf<String>()

        GeyserSetup(FakeBackend(serverDir), downloads = fakeDownloads(urls)).afterInstall("t", request("FABRIC"), JsonObject())

        assertTrue(File(serverDir, "mods/floodgate-fabric.jar").isFile)
        assertTrue(urls.any { it.startsWith("https://cdn.modrinth.com/") })
    }

    @Test
    fun `a software change away from Spigot leaves no Spigot Geyser or Floodgate behind`() {
        // Paper with Geyser, then Fabric (the carry-over brings `plugins/` along): Geyser off on Fabric.
        File(serverDir, "plugins/Geyser-Spigot").mkdirs()
        File(serverDir, "plugins/floodgate").mkdirs()
        File(serverDir, "plugins/Geyser-Spigot.jar").writeText("jar")
        File(serverDir, "plugins/floodgate-spigot.jar").writeText("jar")

        GeyserSetup(FakeBackend(serverDir), downloads = fakeDownloads()).afterInstall("t", request("FABRIC", geyser = false), JsonObject())

        assertFalse(File(serverDir, "plugins").exists())

        // A plugin of the customer keeps the folder; Geyser off on Paper removes both jars, the config folders stay.
        File(serverDir, "plugins/Geyser-Spigot").mkdirs()
        File(serverDir, "plugins/Geyser-Spigot.jar").writeText("jar")
        File(serverDir, "plugins/floodgate-spigot.jar").writeText("jar")
        File(serverDir, "plugins/LuckPerms.jar").writeText("jar")

        GeyserSetup(FakeBackend(serverDir), downloads = fakeDownloads()).afterInstall("t", request("PAPER", geyser = false), JsonObject())

        assertEquals(setOf("Geyser-Spigot", "LuckPerms.jar"), File(serverDir, "plugins").list()!!.toSet())

        // A Geyser that can't be installed (no Floodgate-Modded build) still cleans up first.
        File(serverDir, "plugins/floodgate-spigot.jar").writeText("jar")
        runCatching {
            GeyserSetup(FakeBackend(serverDir), downloads = GeyserDownloads(get = { "[]" }, download = { _, _, _, _ -> })).afterInstall("t", request("FABRIC"), JsonObject())
        }
        assertEquals(setOf("LuckPerms.jar"), File(serverDir, "plugins").list()!!.toSet())
    }

    @Test
    fun `the update button swaps both jars for the newest builds and reports them`() {
        var build = 1300
        val backend = FakeBackend(serverDir).apply { installed = true; software = "paper"; version = "1.21.4" }
        val setup = GeyserSetup(backend, downloads = fakeDownloads(build = { build }), stateDir = stateDir)

        setup.afterInstall("t", request("PAPER"), JsonObject())
        File(serverDir, "plugins/floodgate-old.jar").writeText("old")
        build = 1325

        val result = setup.update()

        assertEquals("1300", result.getJsonObject("geyser").getString("from"))
        assertEquals("1325", result.getJsonObject("geyser").getString("to"))
        assertEquals("1325", result.getJsonObject("floodgate").getString("to"))
        assertTrue(result.getBoolean("updated"))
        assertFalse(File(serverDir, "plugins/floodgate-old.jar").exists())
        assertTrue("1325" in File(serverDir, "plugins/Geyser-Spigot.jar").readText())
        assertEquals(GeyserSetup.Builds("1325", "1325"), setup.builds())
        assertFalse(setup.update().getBoolean("updated"))
    }

    @Test
    fun `the update button refuses a server without geyser`() {
        val backend = FakeBackend(serverDir).apply { installed = true; software = "paper" }

        val error = runCatching { GeyserSetup(backend, downloads = fakeDownloads()).update() }.exceptionOrNull() as ControlException

        assertEquals("GEYSER_OFF", error.code)
    }

    @Test
    fun `a broken download API answer is refused before anything is downloaded`() {
        val downloads = GeyserDownloads(get = { """{"version":"2.12.1","build":1,"downloads":{"spigot":{}}}""" }, download = { _, _, _, _ -> error("downloaded") })

        assertEquals("UPSTREAM_ERROR", (runCatching { downloads.geyser("spigot") }.exceptionOrNull() as ControlException).code)
    }

    @Test
    fun `the proxy hands out its floodgate key and keeps send-floodgate-data`() {
        val backend = FakeBackend(serverDir).apply { installed = true; software = "velocity" }
        val network = FloodgateNetwork(backend, stateDir, FrameSink())

        val first = network.network(JsonObject())
        val key = Base64.getDecoder().decode(first.getString("key"))

        assertEquals(16, key.size)
        assertArrayEquals(key, File(serverDir, "plugins/floodgate/key.pem").readBytes())
        assertArrayEquals(key, Base64.getDecoder().decode(network.network(JsonObject()).getString("key")))

        // Floodgate's config appears on its first start: the kept value goes in on the next node start.
        network.network(JsonObject().put("sendData", true))
        File(serverDir, "plugins/floodgate/config.yml").writeText("# proxy\nsend-floodgate-data: false\nother: 1\n")
        network.refresh()

        assertTrue("send-floodgate-data: true\nother: 1" in File(serverDir, "plugins/floodgate/config.yml").readText())
    }

    @Test
    fun `a backend gets floodgate with the network key and loses it again`() {
        val sink = FrameSink()
        val backend = FakeBackend(serverDir).apply { installed = true; software = "paper"; version = "1.21.4" }
        val network = FloodgateNetwork(backend, stateDir, sink, fakeDownloads())
        val key = ByteArray(16) { it.toByte() }

        network.set("t", JsonObject().put("enabled", true).put("key", Base64.getEncoder().encodeToString(key)))

        assertTrue(File(serverDir, "plugins/floodgate-spigot.jar").isFile)
        assertArrayEquals(key, File(serverDir, "plugins/floodgate/key.pem").readBytes())
        assertTrue(File(stateDir, FloodgateNetwork.STATE_FILE).isFile)
        assertEquals("DONE", sink.frames.last().getString("status"))

        // A reinstall without Geyser keeps the network's Floodgate.
        GeyserSetup(backend, downloads = fakeDownloads(), stateDir = stateDir).afterInstall("t", request("PAPER", geyser = false), JsonObject())
        assertTrue(File(serverDir, "plugins/floodgate-spigot.jar").isFile)

        network.set("t2", JsonObject().put("enabled", false))

        assertFalse(File(serverDir, "plugins/floodgate-spigot.jar").exists())
        assertFalse(File(serverDir, "plugins/floodgate/key.pem").exists())
        assertFalse(File(stateDir, FloodgateNetwork.STATE_FILE).exists())
    }

    @Test
    fun `forge has no floodgate`() {
        val backend = FakeBackend(serverDir).apply { installed = true; software = "forge" }
        val error = runCatching { FloodgateNetwork(backend, stateDir, FrameSink(), fakeDownloads()).set("t", JsonObject().put("enabled", true)) }
            .exceptionOrNull() as ControlException

        assertEquals("FLOODGATE_UNSUPPORTED", error.code)
    }

    @Test
    fun `a reinstall behind a proxy keeps PROXY reading off`() {
        val result = JsonObject()

        ProxyProtocolSetup(FakeBackend(serverDir)).afterInstall("t", request("PAPER", geyser = false, behindProxy = true), result)

        assertTrue(result.getBoolean("proxyProtocol"))
        assertTrue("  proxy-protocol: false" in File(serverDir, ProxyProtocolSetup.PAPER_GLOBAL).readText())
        assertNotNull(HostInstall.parse(JsonObject().put("software", "PAPER").put("mcVersion", "1.21.4").put("behindProxy", true)).takeIf { it.behindProxy })
        assertTrue(HostInstall.parse(JsonObject().put("software", "VELOCITY").put("mcVersion", "3.4.0").put("geyser", true)).geyser)
    }
}
