package com.panomc.platform.hosted

import com.panomc.platform.db.DatabaseManager
import com.panomc.platform.db.model.Node
import com.panomc.platform.db.model.Server
import com.panomc.platform.node.NodeManagedBy
import com.panomc.platform.node.event.request.NodeHelloEventRequest
import com.panomc.platform.server.ServerKind
import com.panomc.platform.server.ServerProcessState
import com.panomc.platform.server.ServerSelectionService
import com.panomc.platform.server.ServerStatus
import com.panomc.platform.server.ServerType
import com.panomc.platform.util.Aes256GcmUtil
import org.slf4j.Logger
import org.springframework.beans.factory.config.ConfigurableBeanFactory
import org.springframework.context.annotation.Lazy
import org.springframework.context.annotation.Scope
import org.springframework.stereotype.Component
import java.util.concurrent.ConcurrentHashMap

/**
 * The Minecraft server of a Pano Host node, in the panel.
 *
 * A Pano Host Minecraft container runs exactly one server, which panomc.com installed through the node (it is never
 * created from this panel). Its hello reports that server by uuid; on the first hello where this Pano has no row for
 * it, a MANAGED row with the same uuid is written for the node, so the server shows up with its console, players and
 * files like any other. Later hellos only reconcile its state (the usual path). Nothing happens for other nodes.
 */
@Lazy
@Component
@Scope(value = ConfigurableBeanFactory.SCOPE_SINGLETON)
class PanoHostServerLinkService(
    private val databaseManager: DatabaseManager,
    private val serverSelectionService: ServerSelectionService,
    private val logger: Logger
) {
    /** Nodes whose server rows are being written right now, so two quick hellos cannot both write one. */
    private val linking = ConcurrentHashMap.newKeySet<Long>()

    suspend fun onHello(node: Node, request: NodeHelloEventRequest) {
        if (node.managedBy != NodeManagedBy.PANO_HOST || !linking.add(node.id)) return

        try {
            link(node, request)
        } finally {
            linking.remove(node.id)
        }
    }

    private suspend fun link(node: Node, request: NodeHelloEventRequest) {
        val sqlClient = databaseManager.getSqlClient()
        val known = databaseManager.serverDao.getAllByNodeId(node.id, sqlClient).mapNotNull { it.uuid }.toSet()
        val missing = request.servers.orEmpty().filter { it.uuid != null && it.uuid !in known }

        missing.forEach { entry ->
            val now = System.currentTimeMillis()
            val state = ServerProcessState.fromId(entry.state) ?: ServerProcessState.STOPPED
            val memoryMb = request.memTotal?.let { (it / (1024 * 1024)).toInt() }?.takeIf { it > 0 } ?: DEFAULT_MEMORY_MB

            val server = Server(
                name = node.name.take(MAX_NAME_LENGTH),
                motd = "",
                host = node.hostname ?: node.remoteAddress ?: DEFAULT_HOST,
                remoteAddress = node.remoteAddress,
                port = GAME_PORT,
                playerCount = 0,
                maxPlayerCount = 0,
                // What the server itself reports (its Pano plugin, the node's server info) replaces this.
                type = ServerType.VANILLA,
                version = "",
                favicon = "",
                permissionGranted = true,
                status = ServerStatus.OFFLINE,
                addedTime = now,
                acceptedTime = now,
                startTime = 0,
                aesKey = Aes256GcmUtil.generateBase64Key256(),
                kind = ServerKind.MANAGED,
                nodeId = node.id,
                uuid = entry.uuid,
                memoryMb = memoryMb,
                jvmArgs = emptyList(),
                gamePort = GAME_PORT,
                // panomc.com decides when it runs (power is the control plane's): the panel never autostarts it.
                autoStart = false,
                crashRestart = false,
                processState = state,
                inPlace = entry.inPlace ?: false,
                directory = entry.directory
            )

            val serverId = databaseManager.serverDao.add(server, sqlClient)

            serverSelectionService.makeMainIfNone(serverId, sqlClient)
            logger.info("Pano Host: the Minecraft server of node \"${node.name}\" (${node.id}) is now listed as server #$serverId.")
        }
    }

    companion object {
        private const val MAX_NAME_LENGTH = 255
        private const val DEFAULT_HOST = "127.0.0.1"
        private const val GAME_PORT = 25565
        private const val DEFAULT_MEMORY_MB = 1024
    }
}
