package com.panomc.node.hostmc

import com.panomc.node.net.InstallPluginMessage
import com.panomc.node.net.InstallServerMessage
import com.panomc.node.net.SyncSchedulesMessage
import com.panomc.node.server.ServerSpec
import com.panomc.node.task.LoaderInstaller
import com.panomc.node.task.TaskSink
import com.panomc.node.util.NodeLogger
import io.vertx.core.json.JsonObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Everything a host-mc node adds to an ordinary daemon: the control socket, the controller behind
 * it and the features registered on it. Built by `NodeDaemon` only when `PANO_NODE_RUNTIME=host-mc`.
 */
class HostMcRuntime(
    private val config: HostMcConfig,
    private val backend: HostMcBackend,
    private val reporter: TaskSink,
    private val logger: NodeLogger,
    private val services: Services,
    private val resolver: HostSoftwareResolver = HostSoftwareResolver()
) {
    /** The node services the features act through, handed over by the daemon. */
    class Services(
        val runInstall: (InstallServerMessage, Boolean) -> Unit,
        val installPlugin: (InstallPluginMessage) -> Unit,
        val loaderInstaller: LoaderInstaller,
        val syncSchedules: (SyncSchedulesMessage) -> Unit,
        val serverName: () -> String,
        /** Writes server.json and (re-)registers the one server, for installs the node services cannot do. */
        val registerServer: (File, ServerSpec) -> Unit
    )

    val events = HostEvents()

    val controller = HostMcController(backend, events, reporter, logger)

    val install = HostInstall(
        backend = backend,
        resolver = resolver,
        reporter = reporter,
        runInstall = services.runInstall,
        terminal = controller::terminal,
        serverName = services.serverName,
        heapMb = config.heapMb,
        jvmArgs = config.jvmArgs
    )

    val settings = HostServerSettings(backend, config.stateDir, events, services.syncSchedules)

    val content = HostContent(backend, install, reporter, config.stateDir, services.installPlugin, controller::terminal)

    private val geyser = GeyserSetup(backend, stateDir = config.stateDir)

    private val viaVersion = ViaVersionSetup(backend, config.stateDir)

    private val floodgate = FloodgateNetwork(backend, config.stateDir, reporter)

    private val socket = ControlSocketServer(config.controlSocket, controller, events, logger)

    private val timer = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "pano-host-timer").apply { isDaemon = true }
    }

    init {
        config.stateDir.mkdirs()

        install.addNative(
            HostSoftwareResolver.BEDROCK,
            BedrockInstaller(backend, reporter, services.registerServer, services.serverName)
        )
        // PROXY protocol first: Geyser sends the header only to a server that reads it.
        install.addStep(ProxyProtocolSetup(backend))
        install.addStep(geyser)
        // ViaVersion when Geyser speaks a newer Java Edition version than the server runs (the control plane's `viaVersion`).
        install.addStep(viaVersion)

        controller.registerOp("install") { taskId, params -> install.run(taskId, params) }
        // The customer's update button (nothing automatic): the newest Geyser + Floodgate, on the next restart.
        controller.registerOp("geyser.update") { taskId, params ->
            reporter.running(taskId, HostMcConfig.SERVER_ID, HostMcController.kindOf("geyser.update"), 10, "Downloading the newest Geyser")

            val result = geyser.update()

            // A newer Geyser may speak a newer version than the server: ViaVersion follows (newest build, or gone again).
            (params.getValue("viaVersion") as? Boolean)?.let { want ->
                viaVersion.apply(backend.software(), backend.mcVersion(), want)?.let { result.put("viaVersion", it) }
            }

            reporter.done(taskId, HostMcConfig.SERVER_ID, HostMcController.kindOf("geyser.update"), "Updated Geyser", result)
        }
        // Installed builds without a download (the control plane's view; null = unknown or Geyser off).
        controller.register("geyser.builds") { _ ->
            geyser.builds()?.let { JsonObject().put("geyser", it.geyser).put("floodgate", it.floodgate) } ?: JsonObject()
        }
        floodgate.register(controller)

        settings.register(controller)
        content.register(controller)
    }

    fun start() {
        // A move or a new dedicated IP changes the Bedrock address: Geyser gets it before the server starts.
        runCatching { geyser.refresh() }
            .onFailure { logger.warn("Could not update the Geyser config: ${it.message}") }

        runCatching { floodgate.refresh() }
            .onFailure { logger.warn("Could not update the Floodgate config: ${it.message}") }

        runCatching { settings.restoreSchedules() }
            .onFailure { logger.warn("Could not restore the schedules: ${it.message}") }

        timer.scheduleAtFixedRate(
            { runCatching { settings.tickBackups() } },
            BACKUP_TICK_SECONDS,
            BACKUP_TICK_SECONDS,
            TimeUnit.SECONDS
        )

        socket.start()
    }

    fun stop() {
        timer.shutdownNow()
        socket.stop()
        controller.shutdown()
    }

    fun onTaskFrame(frame: JsonObject) = controller.onTaskFrame(frame)

    fun onConsoleLine(line: String) {
        events.publish("console", JsonObject().put("line", line))
    }

    fun onState(serverUuid: String, state: String, exitCode: Int?) {
        if (serverUuid != HostMcConfig.SERVER_ID) {
            return
        }

        events.publish("state", JsonObject().put("state", state).put("exitCode", exitCode))

        // What the owner changed while the server was stopped (op, ban, whitelist) goes in now.
        if (state == "RUNNING") {
            timer.execute { runCatching { settings.flushPending() } }
        }
    }

    companion object {
        /** Who a console line or power action from the Portal agent is attributed to. */
        const val ISSUER = "pano-host"

        /** An install for another server than the one a single-server node runs. */
        const val SINGLE_SERVER = "SINGLE_SERVER"

        private const val BACKUP_TICK_SECONDS = 20L
    }
}
