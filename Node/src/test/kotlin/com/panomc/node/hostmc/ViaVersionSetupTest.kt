package com.panomc.node.hostmc

import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Owner decision 2026-12-08: ViaVersion next to Geyser on a plugin server older than the version Geyser speaks. */
class ViaVersionSetupTest {
    @TempDir
    lateinit var dir: File

    private val serverDir get() = File(dir, "servers/main")
    private val stateDir get() = File(dir, "state")
    private val plugins get() = File(serverDir, "plugins")

    private val urls = mutableListOf<String>()

    // Modrinth as seen 2026-12-08: snapshots (beta) newer than the newest release.
    private val modrinth = """[
        {"version_number":"5.12.4-SNAPSHOT+1147","version_type":"beta","date_published":"2026-12-07T00:00:00Z",
         "files":[{"primary":true,"url":"https://cdn.modrinth.com/data/P1OZGk5p/versions/x/ViaVersion-5.12.4-SNAPSHOT.jar","hashes":{"sha1":"${"2".repeat(40)}"}}]},
        {"version_number":"5.12.3","version_type":"release","date_published":"2026-11-24T00:00:00Z",
         "files":[{"primary":true,"url":"https://cdn.modrinth.com/data/P1OZGk5p/versions/MBRBVfoZ/ViaVersion-5.12.3.jar","hashes":{"sha1":"${"1".repeat(40)}"}}]},
        {"version_number":"5.12.2","version_type":"release","date_published":"2026-10-27T00:00:00Z",
         "files":[{"primary":true,"url":"https://cdn.modrinth.com/data/P1OZGk5p/versions/old/ViaVersion-5.12.2.jar","hashes":{"sha1":"${"3".repeat(40)}"}}]}
    ]"""

    private fun setup() = ViaVersionSetup(
        FakeBackend(serverDir), stateDir,
        get = { url -> check(url.contains(ViaVersionSetup.PROJECT) && url.contains("26.1.2")) { url }; modrinth },
        download = { url, file, sha1 ->
            check(sha1.length == 40)
            urls += url
            file.parentFile.mkdirs()
            file.writeText("jar $url")
        }
    )

    private fun request(software: String = "PAPER", geyser: Boolean = true, viaVersion: Boolean? = true) =
        HostInstall.Request(software, "26.1.2", null, geyser, true, viaVersion = viaVersion)

    /** A plugin jar whose plugin.yml names [name]. */
    private fun pluginJar(file: File, name: String) {
        file.parentFile.mkdirs()
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("plugin.yml"))
            zip.write("name: $name\nversion: 1\nmain: x.Y\n".toByteArray())
            zip.closeEntry()
        }
    }

    @Test
    fun `installs the newest release, checked, and removes it again when Geyser goes off`() {
        val result = JsonObject()

        setup().afterInstall("t", request(), result)

        assertEquals(JsonObject().put("installed", true).put("own", false).put("version", "5.12.3"), result.getJsonObject("viaVersion"))
        assertTrue(urls.single().endsWith("ViaVersion-5.12.3.jar"))
        assertTrue(File(plugins, ViaVersionSetup.JAR).isFile)
        assertEquals("5.12.3", setup().installedVersion())

        val off = JsonObject()
        setup().afterInstall("t", request(geyser = false, viaVersion = null), off)

        assertFalse(File(plugins, ViaVersionSetup.JAR).exists())
        assertFalse(off.getJsonObject("viaVersion").getBoolean("installed"))
        assertNull(setup().installedVersion())
    }

    @Test
    fun `the customer's own ViaVersion is kept and ours is not added`() {
        pluginJar(File(plugins, "ViaVersion-5.11.0.jar"), "ViaVersion")
        pluginJar(File(plugins, "Essentials.jar"), "Essentials")

        val result = JsonObject()
        setup().afterInstall("t", request(), result)

        assertTrue(result.getJsonObject("viaVersion").getBoolean("own"))
        assertTrue(urls.isEmpty())
        assertFalse(File(plugins, ViaVersionSetup.JAR).exists())

        // Switched off: theirs stays.
        setup().afterInstall("t", request(viaVersion = false), JsonObject())
        assertTrue(File(plugins, "ViaVersion-5.11.0.jar").isFile)
    }

    @Test
    fun `no longer needed, another software or an older control plane`() {
        setup().afterInstall("t", request(), JsonObject())

        // An older control plane says nothing: left as it is.
        val silent = JsonObject()
        setup().afterInstall("t", request(viaVersion = null), silent)
        assertFalse(silent.containsKey("viaVersion"))
        assertTrue(File(plugins, ViaVersionSetup.JAR).isFile)

        // The server now runs the version Geyser speaks.
        setup().afterInstall("t", request(viaVersion = false), JsonObject())
        assertFalse(File(plugins, ViaVersionSetup.JAR).exists())

        // A software change to Fabric takes ours away whatever the param says.
        setup().afterInstall("t", request(), JsonObject())
        setup().afterInstall("t", request(software = "FABRIC", viaVersion = null), JsonObject())
        assertFalse(File(plugins, ViaVersionSetup.JAR).exists())
    }

    @Test
    fun `the install request carries the param`() {
        assertEquals(true, HostInstall.parse(JsonObject().put("software", "PAPER").put("mcVersion", "26.1.2").put("geyser", true).put("viaVersion", true)).viaVersion)
        assertNull(HostInstall.parse(JsonObject().put("software", "PAPER").put("mcVersion", "26.1.2")).viaVersion)
    }
}
