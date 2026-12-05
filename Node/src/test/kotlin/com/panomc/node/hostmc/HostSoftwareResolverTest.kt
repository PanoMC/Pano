package com.panomc.node.hostmc

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class HostSoftwareResolverTest {
    private fun resolver(vararg answers: Pair<String, String>) = HostSoftwareResolver { url ->
        answers.toMap()[url] ?: throw ControlException(502, "UPSTREAM_ERROR", "unexpected $url")
    }

    @Test
    fun `vanilla follows the version manifest to the server jar`() {
        val result = resolver(
            HostSoftwareResolver.MOJANG_VERSION_MANIFEST to
                """{"versions":[{"id":"1.21.4","url":"https://piston-meta.mojang.com/v1/1.21.4.json"}]}""",
            "https://piston-meta.mojang.com/v1/1.21.4.json" to
                """{"downloads":{"server":{"url":"https://piston-data.mojang.com/s.jar","sha1":"abc"}},"javaVersion":{"majorVersion":21}}"""
        ).resolve("VANILLA", "1.21.4")

        assertEquals("https://piston-data.mojang.com/s.jar", result.downloadUrl)
        assertEquals("abc", result.sha1)
        assertEquals(21, result.javaMajor)
    }

    @Test
    fun `a download from a foreign host is refused`() {
        val exception = assertThrows(ControlException::class.java) {
            resolver(
                "https://fill.papermc.io/v3/projects/paper/versions/1.21.4/builds" to
                    """[{"id":1,"channel":"STABLE","downloads":{"server:default":{"url":"https://evil.example/p.jar"}}}]"""
            ).resolve("PAPER", "1.21.4")
        }

        assertEquals("UPSTREAM_REFUSED", exception.code)
    }

    @Test
    fun `paper prefers a stable build and honours a pinned one`() {
        val builds = "https://fill.papermc.io/v3/projects/paper/versions/1.21.4/builds" to
            """[{"id":9,"channel":"BETA","downloads":{"server:default":{"url":"https://fill-data.papermc.io/9.jar"}}},
                {"id":8,"channel":"STABLE","downloads":{"server:default":{"url":"https://fill-data.papermc.io/8.jar"}}}]"""

        assertEquals("https://fill-data.papermc.io/8.jar", resolver(builds).resolve("PAPER", "1.21.4").downloadUrl)
        assertEquals("https://fill-data.papermc.io/9.jar", resolver(builds).resolve("PAPER", "1.21.4", "9").downloadUrl)
    }

    @Test
    fun `folia and velocity come from their PaperMC projects, velocity and bungeecord on Java 21`() {
        val folia = resolver(
            "https://fill.papermc.io/v3/projects/folia/versions/1.21.4/builds" to
                """[{"id":5,"channel":"STABLE","downloads":{"server:default":{"url":"https://fill-data.papermc.io/f5.jar"}}}]"""
        ).resolve("FOLIA", "1.21.4")

        assertEquals("folia", folia.software)
        assertEquals("https://fill-data.papermc.io/f5.jar", folia.downloadUrl)
        assertEquals(21, folia.javaMajor)

        val velocity = resolver(
            "https://fill.papermc.io/v3/projects/velocity/versions/3.4.0-SNAPSHOT/builds" to
                """[{"id":520,"channel":"STABLE","downloads":{"server:default":{"url":"https://fill-data.papermc.io/v520.jar"}}}]"""
        ).resolve("VELOCITY", "3.4.0-SNAPSHOT")

        assertEquals("velocity", velocity.software)
        assertEquals("520", velocity.build)
        assertEquals(21, velocity.javaMajor)

        val bungee = resolver().resolve("BUNGEECORD", "latest")

        assertEquals("bungeecord", bungee.software)
        assertEquals(
            "https://ci.md-5.net/job/BungeeCord/lastSuccessfulBuild/artifact/bootstrap/target/BungeeCord.jar",
            bungee.downloadUrl
        )
        assertNull(bungee.build)
        assertEquals(21, bungee.javaMajor)
        assertEquals(
            "https://ci.md-5.net/job/BungeeCord/1912/artifact/bootstrap/target/BungeeCord.jar",
            resolver().resolve("BUNGEECORD", "1912").downloadUrl
        )
        assertThrows(ControlException::class.java) { resolver().resolve("BUNGEECORD", "nightly") }
    }

    @Test
    fun `fabric builds the server launcher URL from the newest stable loader and installer`() {
        val result = resolver(
            "https://meta.fabricmc.net/v2/versions/loader/1.21.4" to
                """[{"loader":{"version":"0.17.0-beta","stable":false}},{"loader":{"version":"0.16.10","stable":true}}]""",
            "https://meta.fabricmc.net/v2/versions/installer" to """[{"version":"1.0.1","stable":true}]"""
        ).resolve("FABRIC", "1.21.4")

        assertEquals("https://meta.fabricmc.net/v2/versions/loader/1.21.4/0.16.10/1.0.1/server/jar", result.downloadUrl)
    }

    @Test
    fun `forge and neoforge resolve to their installers`() {
        val forge = resolver(
            HostSoftwareResolver.FORGE_PROMOTIONS to """{"promos":{"1.20.1-recommended":"47.3.0"}}"""
        ).resolve("FORGE", "1.20.1")

        assertEquals(
            "https://maven.minecraftforge.net/net/minecraftforge/forge/1.20.1-47.3.0/forge-1.20.1-47.3.0-installer.jar",
            forge.installerUrl
        )

        val neo = resolver(
            HostSoftwareResolver.NEOFORGE_VERSIONS to """{"versions":["21.1.1","21.1.2-beta","21.1.3","21.4.1"]}"""
        ).resolve("NEOFORGE", "1.21.1")

        assertEquals("21.1.3", neo.build)
        assertNotNull(neo.installerUrl)
        assertNull(neo.downloadUrl)
    }

    @Test
    fun `spigot is built with BuildTools and odd input is refused`() {
        assertEquals("buildtools", resolver().resolve("SPIGOT", "1.21.4").buildSpec!!.tool)
        assertThrows(ControlException::class.java) { resolver().resolve("PAPER", "../1.21") }
        assertThrows(ControlException::class.java) { resolver().resolve("SPONGE", "1.21.4") }
    }
}
