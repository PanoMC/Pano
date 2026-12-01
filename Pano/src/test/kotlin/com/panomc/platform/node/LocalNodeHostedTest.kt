package com.panomc.platform.node

import com.panomc.platform.error.LocalNodeDisabledHosted
import com.panomc.platform.hosted.HostedEnvConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LocalNodeHostedTest {
    @Test
    fun `a self-hosted Pano runs a local node when config allows it`() {
        assertTrue(LocalNodeManager.localNodeAllowed(configEnabled = true, hosted = false))
        assertFalse(LocalNodeManager.localNodeAllowed(configEnabled = false, hosted = false))
    }

    @Test
    fun `Pano Host never runs a local node, whatever config says`() {
        assertFalse(LocalNodeManager.localNodeAllowed(configEnabled = true, hosted = true))
        assertFalse(LocalNodeManager.localNodeAllowed(configEnabled = false, hosted = true))
    }

    @Test
    fun `hosted is read from PANO_HOSTED`() {
        assertTrue(HostedEnvConfig(mapOf("PANO_HOSTED" to "pano-host")).isHosted)
        assertFalse(HostedEnvConfig(mapOf("PANO_CONTAINER" to "1")).isHosted)
        assertFalse(HostedEnvConfig(emptyMap()).isHosted)
    }

    @Test
    fun `the hosted refusal has its own error code`() {
        assertEquals("LOCAL_NODE_DISABLED_HOSTED", LocalNodeDisabledHosted().code)
    }
}
