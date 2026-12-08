package com.panomc.node.hostmc

import com.panomc.node.net.InstallPluginMessage
import com.panomc.node.net.InstallServerMessage
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class HostContentTest {
    @TempDir
    lateinit var dir: File

    private val serverDir get() = File(dir, "servers/main")

    private val downloads = mutableMapOf<String, String>()

    private class Setup(val controller: HostMcController, val installs: MutableList<InstallServerMessage>, val plugins: MutableList<InstallPluginMessage>)

    private fun setup(backend: FakeBackend, zips: Map<String, File> = emptyMap()): Setup {
        val (controller, sink) = controllerFor(backend)
        val installs = mutableListOf<InstallServerMessage>()
        val plugins = mutableListOf<InstallPluginMessage>()
        val resolver = HostSoftwareResolver { url ->
            when {
                url.contains("/versions/installer") -> """[{"version":"1.0.1","stable":true}]"""
                else -> """[{"loader":{"version":"0.16.10","stable":true}}]"""
            }
        }
        val install = HostInstall(
            backend, resolver, sink,
            runInstall = { message, _ ->
                installs += message
                backend.installed = true
                backend.software = message.spec!!.software
                sink.done(message.taskId!!, "main", "INSTALL", "ok")
            },
            terminal = controller::terminal,
            serverName = { "kabuk" },
            heapMb = null
        )
        val content = HostContent(
            backend, install, sink, File(dir, "node"),
            installPlugin = { message ->
                plugins += message
                File(serverDir, message.targetDir!!).apply { mkdirs() }.resolve(message.filename!!).writeText("jar")
                sink.done(message.taskId!!, "main", "INSTALL_PLUGIN", "ok")
            },
            terminal = controller::terminal,
            download = { url, file, _ ->
                file.parentFile.mkdirs()
                val zip = zips[url]
                if (zip != null) zip.copyTo(file, overwrite = true) else file.writeText(url)
                downloads[url] = file.path
            }
        )
        content.register(controller)
        return Setup(controller, installs, plugins)
    }

    private fun zip(name: String, entries: Map<String, String>): File {
        val file = File(dir, name)
        ZipOutputStream(file.outputStream()).use { out ->
            entries.forEach { (path, text) ->
                out.putNextEntry(ZipEntry(path))
                out.write(text.toByteArray())
                out.closeEntry()
            }
        }
        return file
    }

    private fun task(controller: HostMcController, id: String, op: String, params: JsonObject): JsonObject {
        controller.handle("POST", "/v1/tasks", JsonObject().put("taskId", id).put("op", op).put("params", params))
        return controller.handle("GET", "/v1/tasks/$id", null).body
    }

    @Test
    fun `a resolved CurseForge pack installs the loader, its files and its overrides`() {
        val backend = FakeBackend(serverDir)
        File(serverDir, "mods").mkdirs()
        File(serverDir, "mods/old.jar").writeText("old")
        val overrides = zip("o.zip", mapOf("overrides/config/a.toml" to "x=1", "manifest.json" to "{}"))
        val s = setup(backend, mapOf("https://cdn.example/o.zip" to overrides))

        val frame = task(
            s.controller, "m1", "modpack.install",
            JsonObject()
                .put("source", "CURSEFORGE").put("projectId", "123").put("versionId", "456")
                .put("loader", "forge").put("loaderVersion", "47.3.0").put("mcVersion", "1.20.1")
                .put("files", JsonArray().add(JsonObject().put("path", "mods/a.jar").put("url", "https://edge.forgecdn.net/a.jar").put("sha1", "aa")))
                .put("overrides", JsonObject().put("url", "https://cdn.example/o.zip"))
        )

        assertEquals("DONE", frame.getString("status"), frame.encode())
        assertEquals("forge", s.installs.single().spec!!.software)
        assertTrue(s.installs.single().spec!!.installerUrl!!.contains("1.20.1-47.3.0"))
        assertTrue(File(serverDir, "mods/a.jar").isFile)
        assertFalse(File(serverDir, "mods/old.jar").exists())
        assertEquals("x=1", File(serverDir, "config/a.toml").readText())
        assertFalse(File(serverDir, "manifest.json").exists())
        assertEquals("123", call(s.controller, "modpack.get").body.getJsonObject("result").getString("projectId"))
    }

    @Test
    fun `an mrpack supplies its own files, loader and version`() {
        val index = """{"game":"minecraft","name":"Pack","dependencies":{"minecraft":"1.21.1","fabric-loader":"0.16.10"},
            "files":[{"path":"mods/b.jar","downloads":["https://cdn.modrinth.com/b.jar"],"hashes":{"sha1":"bb"}},
                     {"path":"mods/client.jar","downloads":["https://cdn.modrinth.com/c.jar"],"env":{"server":"unsupported"}}]}"""
        val pack = zip("p.mrpack", mapOf("modrinth.index.json" to index, "server-overrides/server.properties" to "motd=Pack"))
        val s = setup(FakeBackend(serverDir), mapOf("https://cdn.modrinth.com/p.mrpack" to pack))

        val frame = task(s.controller, "m2", "modpack.install",
            JsonObject().put("source", "MODRINTH").put("mrpack", JsonObject().put("url", "https://cdn.modrinth.com/p.mrpack")))

        assertEquals("DONE", frame.getString("status"), frame.encode())
        assertEquals("fabric", s.installs.single().spec!!.software)
        assertTrue(s.installs.single().spec!!.downloadUrl!!.contains("/1.21.1/0.16.10/"))
        assertTrue(File(serverDir, "mods/b.jar").isFile)
        assertFalse(File(serverDir, "mods/client.jar").exists())
        assertEquals("motd=Pack", File(serverDir, "server.properties").readText())
    }

    @Test
    fun `a pack path outside the server is refused`() {
        val s = setup(FakeBackend(serverDir))

        val frame = task(s.controller, "m3", "modpack.install",
            JsonObject().put("loader", "fabric").put("mcVersion", "1.21.1")
                .put("files", JsonArray().add(JsonObject().put("path", "../../etc/x.jar").put("url", "https://cdn.modrinth.com/x.jar"))))

        assertEquals("FAILED", frame.getString("status"))
        assertFalse(File(dir, "etc/x.jar").exists())
    }

    @Test
    fun `quilt and plain http are refused`() {
        assertEquals("UNSUPPORTED_LOADER", (runCatching { HostContent.loaderSoftware("quilt-loader") }.exceptionOrNull() as ControlException).code)

        val s = setup(FakeBackend(serverDir).apply { installed = true; software = "paper" })
        val frame = task(s.controller, "c0", "content.install",
            JsonObject().put("kind", "plugin").put("source", "HANGAR").put("url", "http://x/y.jar").put("fileName", "y.jar"))

        assertEquals("FAILED", frame.getString("status"))
        assertTrue(s.plugins.isEmpty())
    }

    @Test
    fun `a plugin is installed, listed with its source and removed`() {
        val s = setup(FakeBackend(serverDir).apply { installed = true; software = "paper"; state = "STOPPED" })

        val frame = task(s.controller, "c1", "content.install",
            JsonObject().put("kind", "plugin").put("source", "MODRINTH").put("projectId", "luckperms").put("versionId", "v1")
                .put("url", "https://cdn.modrinth.com/lp.jar").put("sha1", "cc").put("fileName", "LuckPerms.jar"))

        assertEquals("DONE", frame.getString("status"), frame.encode())
        assertEquals("plugins", s.plugins.single().targetDir)
        assertEquals("c1:content", s.plugins.single().taskId)
        assertEquals("cc", s.plugins.single().sha1)

        val listed = call(s.controller, "content.list", JsonObject().put("kind", "plugin")).body.getJsonArray("result")
        assertEquals("LuckPerms.jar", listed.getJsonObject(0).getString("fileName"))
        assertEquals("luckperms", listed.getJsonObject(0).getJsonObject("source").getString("projectId"))

        assertEquals("DONE", task(s.controller, "c2", "content.remove", JsonObject().put("kind", "plugin").put("fileName", "LuckPerms.jar")).getString("status"))
        assertFalse(File(serverDir, "plugins/LuckPerms.jar").exists())
        assertEquals(0, call(s.controller, "content.list", JsonObject().put("kind", "plugin")).body.getJsonArray("result").size())
        assertEquals("FAILED", task(s.controller, "c3", "content.remove", JsonObject().put("kind", "plugin").put("fileName", "LuckPerms.jar")).getString("status"))
        assertEquals("FAILED", task(s.controller, "c4", "content.remove", JsonObject().put("kind", "plugin").put("fileName", "../x.jar")).getString("status"))
    }

    @Test
    fun `a GitHub release jar needs a release URL and its SHA-256`() {
        val s = setup(FakeBackend(serverDir).apply { installed = true; software = "bungeecord"; state = "STOPPED" })
        val sha = "f2f3a3df266b0d3cc241f67bf87d6cdb6f12ecd0d556bd8e07a5e58dcf7e1d47"
        val url = "https://github.com/lucko/BungeeGuard/releases/download/v1.4.0/BungeeGuard.jar"
        fun install(id: String, params: JsonObject) =
            task(s.controller, id, "content.install", params.put("kind", "plugin").put("source", "GITHUB").put("fileName", "BungeeGuard.jar"))

        assertEquals("FAILED", install("g0", JsonObject().put("url", url)).getString("status"))
        assertEquals("FAILED", install("g1", JsonObject().put("url", "https://evil.example/BungeeGuard.jar").put("sha256", sha)).getString("status"))
        assertEquals("FAILED", install("g2", JsonObject().put("url", "https://github.com/lucko/BungeeGuard/archive/main.jar").put("sha256", sha)).getString("status"))
        assertEquals("FAILED", install("g3", JsonObject().put("url", url).put("sha256", "abc")).getString("status"))
        assertTrue(s.plugins.isEmpty())

        val frame = install("g4", JsonObject().put("url", url).put("sha256", sha.uppercase()).put("projectId", "lucko/BungeeGuard").put("versionId", "v1.4.0"))

        assertEquals("DONE", frame.getString("status"), frame.encode())
        assertEquals(sha, s.plugins.single().sha256)
        assertEquals("plugins", s.plugins.single().targetDir)
    }

    @Test
    fun `bedrock takes no plugins`() {
        val s = setup(FakeBackend(serverDir).apply { installed = true; software = "bedrock" })

        val frame = task(s.controller, "c5", "content.install",
            JsonObject().put("kind", "mod").put("source", "CURSEFORGE").put("url", "https://edge.forgecdn.net/x.jar").put("fileName", "x.jar"))

        assertEquals("FAILED", frame.getString("status"))
        assertEquals("UNSUPPORTED", frame.getString("errorCode"))
    }
}
