package com.panomc.platform.hosted

import com.panomc.platform.db.model.Node
import com.panomc.platform.node.NodeKind
import com.panomc.platform.node.NodeManagedBy
import com.panomc.platform.util.TextUtil.convertToSnakeCase
import io.vertx.core.Vertx
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

/** Pano Host pairing on the instance side (host-api.md §Pano pairing): client calls and boot reconcile. */
class PanoHostNodeTest {
    private val secret = "inst-secret-0123456789abcdef-XYZ"

    private lateinit var vertx: Vertx
    private lateinit var plane: FakeControlPlane

    @BeforeEach
    fun setUp() {
        vertx = Vertx.vertx()
        plane = FakeControlPlane(vertx, secret).start()
    }

    @AfterEach
    fun tearDown() {
        plane.stop()
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)
    }

    private fun client() = PanoHostClient(vertx, plane.baseUrl, secret)

    private fun node(id: Long, workloadId: String?, unavailable: Boolean = false, managed: Boolean = true) = Node(
        id = id,
        uuid = "u$id",
        name = "n$id",
        kind = NodeKind.REMOTE,
        aesKey = "k",
        managedBy = if (managed) NodeManagedBy.PANO_HOST else null,
        hostWorkloadId = workloadId,
        hostUnavailable = unavailable
    )

    @Test
    fun `verifies a node token once and reports the pairing`() = runBlocking {
        plane.nodeTokens["tok-1"] = JsonObject().put("workloadId", "mc-1").put("name", "Survival").put("label", "survival").put("managed", true)

        val grant = client().verifyNodeToken("tok-1")
        assertEquals(PanoHostClient.HostNodeGrant("mc-1", "Survival", "survival", true), grant)

        val again = assertThrows(PanoHostClient.HostApiException::class.java) { runBlocking { client().verifyNodeToken("tok-1") } }
        assertEquals("INVALID_TOKEN", again.code)
        assertFalse(again.retryable)

        client().nodePaired("mc-1", 7)
        assertEquals(7L, plane.pairedNodes["mc-1"])
        assertEquals("/api/host/instance/nodes/mc-1/paired", plane.requests.last().path)
    }

    @Test
    fun `lists nodes and drops malformed rows and unsafe links`() = runBlocking {
        plane.nodes = JsonArray()
            .add(JsonObject().put("workloadId", "mc-1").put("name", "Survival").put("state", "PAIRED").put("manageUrl", "https://panomc.com/host/manage/x"))
            .add(JsonObject().put("name", "no id"))
            .add(JsonObject().put("workloadId", "mc-2").put("state", "revoked").put("manageUrl", "javascript:alert(1)"))

        val nodes = client().listNodes()
        assertEquals(listOf("mc-1", "mc-2"), nodes.map { it.workloadId })
        assertEquals("REVOKED", nodes[1].state)
        assertEquals("https://panomc.com/host/manage/x", nodes[0].manageUrl)
        assertNull(nodes[1].manageUrl)
    }

    @Test
    fun `reconcile marks unlisted and revoked nodes unavailable and never touches own nodes`() {
        val listed = listOf(
            PanoHostClient.HostNode("mc-1", null, "PAIRED", null),
            PanoHostClient.HostNode("mc-2", null, "REVOKED", null),
            PanoHostClient.HostNode("mc-4", null, "PENDING", null)
        )
        val local = listOf(
            node(1, "mc-1"),
            node(2, "mc-2"),
            node(3, "mc-3"),
            node(4, "mc-4", unavailable = true),
            node(5, null, managed = false),
            node(6, "mc-1", unavailable = false)
        )

        assertEquals(mapOf(2L to true, 3L to true, 4L to false), PanoHostNodeService.reconcile(local, listed))
        assertTrue(PanoHostNodeService.reconcile(local.filter { !it.hostUnavailable }.take(1), listed).isEmpty())
    }

    @Test
    fun `a WEBSITE-only Pano becomes BOTH after a Pano Host pairing, other modes stay`() {
        assertEquals(com.panomc.platform.util.UsageMode.BOTH, PanoHostNodeService.usageModeAfterPairing(com.panomc.platform.util.UsageMode.WEBSITE))
        assertNull(PanoHostNodeService.usageModeAfterPairing(com.panomc.platform.util.UsageMode.BOTH))
        assertNull(PanoHostNodeService.usageModeAfterPairing(com.panomc.platform.util.UsageMode.SERVERS))
    }

    @Test
    fun `an unpair only marks a linked Pano Host node, never an own one`() {
        assertTrue(PanoHostNodeService.shouldMarkUnpaired(node(1, "mc-1")))
        assertFalse(PanoHostNodeService.shouldMarkUnpaired(node(2, "mc-2", unavailable = true)))
        assertFalse(PanoHostNodeService.shouldMarkUnpaired(node(3, null, managed = false)))
    }

    @Test
    fun `NODE_UNPAIRED is handled by its own event`() {
        assertEquals(
            "NODE_UNPAIRED",
            com.panomc.platform.node.event.NodeUnpairedEvent::class.java.simpleName.replace("Event", "").convertToSnakeCase().uppercase()
        )
    }
}
