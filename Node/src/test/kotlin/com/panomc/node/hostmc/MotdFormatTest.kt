package com.panomc.node.hostmc

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MotdFormatTest {
    @Test
    fun `quotes and MiniMessage tags become codes`() {
        assertEquals("&aHello &lWorld&r!", MotdFormat.normalize("\"<green>Hello <bold>World</bold>!\""))
        assertEquals("&#09add3A Velocity Server", MotdFormat.normalize("\"<#09add3>A Velocity Server\""))
        assertEquals("Rainbow text", MotdFormat.normalize("<rainbow>Rainbow text</rainbow>"))
        assertEquals("line one\\nline two", MotdFormat.normalize("line one<newline>line two"))
        assertEquals("'quoted' inside", MotdFormat.normalize("'quoted' inside"))
    }

    @Test
    fun `server properties get section codes and no hex`() {
        assertEquals("\\u00A7aHello \\u00A7lWorld", MotdFormat.forProperties("&aHello <bold>World"))
        // #09add3 is closest to dark aqua.
        assertEquals("\\u00A73A Velocity Server", MotdFormat.forProperties("\"<#09add3>A Velocity Server\""))
        assertEquals("&aHello", MotdFormat.fromProperties("\\u00A7aHello"))
        assertEquals("&aHello", MotdFormat.fromProperties("§aHello"))
    }

    @Test
    fun `velocity gets MiniMessage in a TOML string`() {
        val toml = "config-version = \"2.7\"\nbind = \"0.0.0.0:25565\"\nmotd = \"<#09add3>A Velocity Server\"\n\n[advanced]\nhaproxy-protocol = true\n"
        val updated = MotdFormat.velocityWithMotd(toml, "&aMy \"best\" server & more")

        assertTrue("motd = \"<green>My \\\"best\\\" server & more\"" in updated, updated)
        assertTrue("[advanced]\nhaproxy-protocol = true" in updated)
        assertEquals("&aMy \"best\" server & more", MotdFormat.fromMiniMessage(MotdFormat.readVelocity(updated)!!))
        assertEquals("&#09add3A Velocity Server", MotdFormat.fromMiniMessage(MotdFormat.readVelocity(toml)!!))

        val fresh = MotdFormat.velocityWithMotd("bind = \"0.0.0.0:25565\"\n\n[advanced]\nhaproxy-protocol = true\n", "Hi <3")
        assertTrue(fresh.startsWith("bind = \"0.0.0.0:25565\"\n\nmotd = \"Hi \\\\<3\"\n[advanced]") || "motd = \"Hi \\\\<3\"" in fresh, fresh)
        assertEquals("Hi <3", MotdFormat.fromMiniMessage(MotdFormat.readVelocity(fresh)!!))
    }

    @Test
    fun `bungeecord gets codes on its first listener`() {
        val yaml = "servers:\n  lobby:\n    motd: 'lobby'\n    address: 10.0.0.2:25565\nlisteners:\n- query_port: 25577\n  motd: '&1Another Bungee server'\n  host: 0.0.0.0:25565\nip_forward: true\n"
        val updated = MotdFormat.bungeeWithMotd(yaml, "<red>It's <#ffffff>up")

        assertTrue("  motd: '&cIt''s &fup'" in updated, updated)
        assertTrue("    motd: 'lobby'" in updated)
        assertEquals("&cIt's &fup", MotdFormat.readBungee(updated))
        assertEquals("&1Another Bungee server", MotdFormat.readBungee(yaml))
    }
}
