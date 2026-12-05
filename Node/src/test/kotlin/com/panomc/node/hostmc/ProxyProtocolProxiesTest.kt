package com.panomc.node.hostmc

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** PROXY protocol on the proxies (owner 2026-12-05): Velocity's `[advanced] haproxy-protocol`, BungeeCord's listener. */
class ProxyProtocolProxiesTest {
    @Test
    fun `a new velocity toml binds the game port and reads the header`() {
        val text = ProxyProtocolSetup.velocityWithProxyProtocol(null)

        assertTrue(text.startsWith("bind = \"0.0.0.0:25565\""))
        assertTrue("[advanced]\nhaproxy-protocol = true" in text)
    }

    @Test
    fun `an existing velocity toml keeps its lines and gets the switch`() {
        val off = "bind = \"0.0.0.0:25565\"\n[advanced]\ncompression-threshold = 256\nhaproxy-protocol = false\n"

        assertEquals(
            "bind = \"0.0.0.0:25565\"\n[advanced]\ncompression-threshold = 256\nhaproxy-protocol = true\n",
            ProxyProtocolSetup.velocityWithProxyProtocol(off)
        )

        val noKey = "bind = \"0.0.0.0:25565\"\n[advanced]\ncompression-threshold = 256\n"

        assertEquals(
            "bind = \"0.0.0.0:25565\"\n[advanced]\nhaproxy-protocol = true\ncompression-threshold = 256\n",
            ProxyProtocolSetup.velocityWithProxyProtocol(noKey)
        )
        assertTrue(ProxyProtocolSetup.velocityWithProxyProtocol("bind = \"0.0.0.0:25565\"\n").endsWith("[advanced]\nhaproxy-protocol = true\n"))
    }

    @Test
    fun `bungeecord gets proxy_protocol on its first listener`() {
        assertEquals(
            "listeners:\n- host: 0.0.0.0:25565\n  query_port: 25565\n  proxy_protocol: true\n",
            ProxyProtocolSetup.bungeeWithProxyProtocol(null)
        )
        assertEquals(
            "listeners:\n- query_port: 25565\n  proxy_protocol: true\n  host: 0.0.0.0:25565\n",
            ProxyProtocolSetup.bungeeWithProxyProtocol("listeners:\n- query_port: 25565\n  proxy_protocol: false\n  host: 0.0.0.0:25565\n")
                .replace("proxy_protocol: true", "proxy_protocol: true")
        )
        assertEquals(
            "listeners:\n- host: 0.0.0.0:25565\n  proxy_protocol: true\n  query_port: 25565\n",
            ProxyProtocolSetup.bungeeWithProxyProtocol("listeners:\n- host: 0.0.0.0:25565\n  query_port: 25565\n")
        )
    }
}
