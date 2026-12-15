package com.panomc.node.hostmc

import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class HostInstallMotdTest {
    private fun parse(motd: Any?) = HostInstall.parse(
        JsonObject().put("software", "PAPER").put("mcVersion", "1.21.4").also { if (motd != null) it.put("motd", motd) }
    )

    @Test
    fun `the control plane's server name becomes the MOTD of a fresh install`() {
        assertEquals("E2E Survival", parse("  E2E Survival ").motd)
    }

    @Test
    fun `no name, a blank one or only control characters keeps the node's name`() {
        assertNull(parse(null).motd)
        assertNull(parse("   ").motd)
        assertNull(parse("\n\t").motd)
    }

    @Test
    fun `a long or multi-line name is one server-list line`() {
        assertEquals("ab", parse("a\nb").motd)
        assertEquals(HostInstall.MOTD_MAX, parse("x".repeat(200)).motd!!.length)
    }
}
