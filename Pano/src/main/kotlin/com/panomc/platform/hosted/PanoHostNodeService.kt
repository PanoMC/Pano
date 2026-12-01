package com.panomc.platform.hosted

import com.panomc.platform.config.ConfigManager
import com.panomc.platform.db.DatabaseManager
import com.panomc.platform.db.model.Node
import com.panomc.platform.error.InvalidToken
import com.panomc.platform.error.PanoHostUnavailable
import com.panomc.platform.node.NodeManagedBy
import com.panomc.platform.node.NodeManager
import com.panomc.platform.panel.PanelRealtimeHub
import com.panomc.platform.util.UsageMode
import io.vertx.core.Vertx
import io.vertx.kotlin.coroutines.dispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.Logger
import org.springframework.beans.factory.config.ConfigurableBeanFactory
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Lazy
import org.springframework.context.annotation.Scope
import org.springframework.stereotype.Component
import java.util.concurrent.ConcurrentHashMap

/**
 * Pano side of Pano Host pairing (host-api.md §Pano pairing): a linked Minecraft server's pano-node
 * arrives at `POST /api/node/connect {hostToken}`, the token is verified with the control plane, the
 * node row is created or refreshed with `managedBy = PANO_HOST` ([com.panomc.platform.route.api.node.NodeConnectNewAPI])
 * and the control plane is told it is paired. At boot the managed nodes are reconciled with the
 * control plane's list: one it no longer lists (or lists as `REVOKED`) becomes unavailable, never
 * deleted; one listed again becomes available.
 *
 * Inert off Pano Host ([PanoHostManager.client] is null): a `hostToken` is then refused like a wrong code.
 */
@Lazy
@Component
@Scope(value = ConfigurableBeanFactory.SCOPE_SINGLETON)
class PanoHostNodeService(
    private val vertx: Vertx,
    private val databaseManager: DatabaseManager,
    private val configManager: ConfigManager,
    private val applicationContext: AnnotationConfigApplicationContext,
    private val logger: Logger
) {
    companion object {
        /** The node name a managed node gets (the panel shows it as "Pano Host"). */
        const val NODE_NAME = "Pano Host"

        /** host-api.md: a failed step is retried 3 times. */
        const val PAIRED_ATTEMPTS = 3

        const val REVOKED = "REVOKED"

        /**
         * What reconciling changes: node id → new `hostUnavailable`, only for rows whose value changes.
         * A managed node is available while the control plane lists its workload in any state but `REVOKED`.
         */
        fun reconcile(local: List<Node>, listed: List<PanoHostClient.HostNode>): Map<Long, Boolean> {
            val live = listed.filter { it.state != REVOKED }.map { it.workloadId }.toSet()

            return local
                .filter { it.managedBy == NodeManagedBy.PANO_HOST }
                .mapNotNull { node ->
                    val unavailable = node.hostWorkloadId == null || node.hostWorkloadId !in live

                    if (unavailable != node.hostUnavailable) node.id to unavailable else null
                }
                .toMap()
        }

        /**
         * The usage mode after a Pano Host node paired: a WEBSITE-only Pano becomes BOTH so its Servers
         * section appears; null = unchanged. WEBSITE → BOTH keeps the theme running, so nothing else moves
         * (the panel's settings save only starts or stops the theme around SERVERS).
         */
        fun usageModeAfterPairing(current: UsageMode): UsageMode? = if (current == UsageMode.WEBSITE) UsageMode.BOTH else null

        /** Whether a `NODE_UNPAIRED` from [node] changes anything: managed by Pano Host and not already unavailable. */
        fun shouldMarkUnpaired(node: Node): Boolean = node.managedBy == NodeManagedBy.PANO_HOST && !node.hostUnavailable
    }

    // Looked up lazily: both reach (through the panel hub) back to beans that need the node layer.
    private val panoHostManager by lazy { applicationContext.getBean(PanoHostManager::class.java) }
    private val nodeManager by lazy { applicationContext.getBean(NodeManager::class.java) }
    private val panelRealtimeHub by lazy { applicationContext.getBean(PanelRealtimeHub::class.java) }

    /** `manageUrl` per workload from the last list the control plane sent (panel "Manage on panomc.com"). */
    private val manageUrls = ConcurrentHashMap<String, String>()

    val enabled get() = panoHostManager.client != null

    fun manageUrl(workloadId: String?): String? = workloadId?.let { manageUrls[it] }

    /**
     * Verifies [token] with the control plane. [InvalidToken] when not on Pano Host, when the control
     * plane refuses it, or when it is not a managed grant; [PanoHostUnavailable] when it cannot be reached.
     */
    suspend fun verify(token: String): PanoHostClient.HostNodeGrant {
        val client = panoHostManager.client ?: throw InvalidToken()

        val grant = try {
            client.verifyNodeToken(token)
        } catch (e: PanoHostClient.HostApiException) {
            logger.warn("Pano Host: node pairing token refused: {}", e.message)

            if (e.retryable) throw PanoHostUnavailable() else throw InvalidToken()
        }

        if (!grant.managed) throw InvalidToken()

        return grant
    }

    /** Tells the control plane [nodeId] paired for [workloadId], in the background, up to [PAIRED_ATTEMPTS] times. */
    fun reportPaired(workloadId: String, nodeId: Long) {
        val client = panoHostManager.client ?: return

        CoroutineScope(vertx.dispatcher()).launch {
            for (attempt in 1..PAIRED_ATTEMPTS) {
                try {
                    client.nodePaired(workloadId, nodeId)
                    logger.info("Pano Host: node #{} reported paired for workload {}", nodeId, workloadId)
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (e: PanoHostClient.HostApiException) {
                    if (!e.retryable || attempt == PAIRED_ATTEMPTS) {
                        logger.warn("Pano Host: could not report node #{} paired: {}", nodeId, e.message)
                        return@launch
                    }

                    delay(PanoHostClient.backoff(attempt))
                }
            }
        }
    }

    /** A WEBSITE-only Pano switches to BOTH once a Pano Host node paired (see [usageModeAfterPairing]). */
    fun ensureServersVisible() {
        val next = usageModeAfterPairing(configManager.config.effectiveUsageMode) ?: return

        configManager.config.usageMode = next
        configManager.saveConfig()

        logger.info("Pano Host: a Minecraft server was linked, usage mode is now {}", next)
    }

    /**
     * `NODE_UNPAIRED` from a managed node: unavailable at once (kept with its servers, refused on the
     * socket, the node closes it itself) until it pairs again. Own nodes are ignored.
     */
    suspend fun markUnpaired(node: Node) {
        val sqlClient = databaseManager.getSqlClient()
        val stored = databaseManager.nodeDao.getById(node.id, sqlClient) ?: return

        if (!shouldMarkUnpaired(stored)) return

        databaseManager.nodeDao.updateHostUnavailableById(stored.id, true, sqlClient)
        node.hostUnavailable = true

        panelRealtimeHub.notifyNodeUpdated(stored.id)
        logger.info("Pano Host: managed node #{} was unlinked (kept, unavailable)", stored.id)
    }

    /** Boot: reconciles the managed nodes with `GET /host/instance/nodes` in the background. */
    fun reconcileInBackground() {
        if (!enabled) return

        CoroutineScope(vertx.dispatcher()).launch {
            try {
                reconcileNow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (e is VirtualMachineError) throw e
                logger.warn("Pano Host: could not reconcile managed nodes: {}", (e as? PanoHostClient.HostApiException)?.message ?: e.javaClass.simpleName)
            }
        }
    }

    /** Returns how many nodes changed. An unreachable control plane changes nothing (throws). */
    suspend fun reconcileNow(): Int {
        val client = panoHostManager.client ?: return 0
        val listed = client.listNodes()

        manageUrls.clear()
        listed.forEach { node -> node.manageUrl?.let { manageUrls[node.workloadId] = it } }

        val sqlClient = databaseManager.getSqlClient()
        val local = databaseManager.nodeDao.getAllManaged(NodeManagedBy.PANO_HOST, sqlClient)
        val changes = reconcile(local, listed)

        for ((nodeId, unavailable) in changes) {
            databaseManager.nodeDao.updateHostUnavailableById(nodeId, unavailable, sqlClient)

            if (unavailable) nodeManager.closeConnection(nodeId)

            panelRealtimeHub.notifyNodeUpdated(nodeId)
            logger.info("Pano Host: managed node #{} is {}", nodeId, if (unavailable) "no longer linked (kept, unavailable)" else "linked again")
        }

        return changes.size
    }
}
