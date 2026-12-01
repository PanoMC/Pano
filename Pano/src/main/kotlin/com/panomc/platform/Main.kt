package com.panomc.platform

import com.panomc.platform.annotation.Boot
import com.panomc.platform.api.PluginDatabaseManager
import com.panomc.platform.auth.PermissionRegistry
import com.panomc.platform.command.CommandExecutor
import com.panomc.platform.command.CommandManager
import com.panomc.platform.command.CommandSender
import com.panomc.platform.command.ConsoleInputReader
import com.panomc.platform.config.ConfigManager
import com.panomc.platform.config.PanoConfig
import com.panomc.platform.db.DatabaseManager
import com.panomc.platform.db.MariaDBManager
import com.panomc.platform.gate.CompatibilityReconciler
import com.panomc.platform.hosted.HostedAutoSetupRunner
import com.panomc.platform.hosted.HostedEnvConfig
import com.panomc.platform.hosted.PanoHostManager
import com.panomc.platform.hosted.ContainerMode
import com.panomc.platform.hosted.ProcessExit
import com.panomc.platform.i18n.I18nManager
import com.panomc.platform.maintenance.MaintenanceModeManager
import com.panomc.platform.route.RouterProvider
import com.panomc.platform.node.LocalNodeManager
import com.panomc.platform.node.NodeJarSync
import com.panomc.platform.node.NodeManager
import com.panomc.platform.server.ServerManager
import com.panomc.platform.server.plugins.PluginUpdateSweeper
import com.panomc.platform.setup.SetupManager
import com.panomc.platform.ssl.AcmeManager
import com.panomc.platform.util.*
import io.vertx.core.Handler
import io.vertx.core.Vertx
import io.vertx.core.VertxException
import io.vertx.core.VertxOptions
import io.vertx.core.buffer.Buffer
import io.vertx.core.http.HttpServer
import io.vertx.core.http.HttpServerOptions
import io.vertx.core.http.HttpServerRequest
import io.vertx.core.net.PemKeyCertOptions
import io.vertx.core.net.ServerSSLOptions
import io.vertx.ext.web.Router
import io.vertx.kotlin.coroutines.CoroutineVerticle
import io.vertx.kotlin.coroutines.coAwait
import kotlinx.coroutines.*
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import java.io.File
import java.util.jar.Manifest
import kotlin.system.exitProcess

@Boot
class Main : CoroutineVerticle() {
    companion object {
        private val options by lazy {
            VertxOptions()
        }

        private val vertx by lazy {
            Vertx.vertx(options)
        }

        private val urlClassLoader = ClassLoader.getSystemClassLoader()

        private val manifest by lazy {
            val manifestUrl = urlClassLoader.getResourceAsStream("META-INF/MANIFEST.MF")

            Manifest(manifestUrl)
        }

        private val mode by lazy {
            try {
                manifest.mainAttributes.getValue("MODE").toString()
            } catch (e: Exception) {
                "RELEASE"
            }
        }

        val ENVIRONMENT =
            if (mode != "DEVELOPMENT" && System.getenv("EnvironmentType").isNullOrEmpty()) EnvironmentType.RELEASE
            else EnvironmentType.DEVELOPMENT

        val VERSION by lazy {
            try {
                manifest.mainAttributes.getValue("VERSION").toString()
            } catch (e: Exception) {
                System.getenv("PanoVersion").toString()
            }
        }

        val STAGE by lazy {
            ReleaseStage.valueOf(
                stage = try {
                    manifest.mainAttributes.getValue("BUILD_TYPE").toString()
                } catch (e: Exception) {
                    System.getenv("PanoBuildType").toString()
                }
            )!!
        }

        val OPERATING_SYSTEM by lazy {
            val osName = System.getProperty("os.name").lowercase()
            when {
                osName.contains("win") || osName.contains("windows") -> OperatingSystem.WINDOWS
                osName.contains("mac") || osName.contains("darwin") || osName.contains("osx") -> OperatingSystem.DARWIN
                else -> OperatingSystem.LINUX
            }
        }

        val ARCHITECTURE by lazy {
            val osArch = System.getProperty("os.arch").lowercase()
            when {
                osArch.contains("amd64") || osArch.contains("x86_64") -> Architecture.X64
                osArch.contains("aarch64") -> Architecture.AARCH64
                else -> Architecture.X64 // Default fallback
            }
        }

        val START_TIME = System.currentTimeMillis()

        @Volatile
        var IS_GUI = false
            private set

        var IS_DEV = false
            private set

        var IS_DEMO = false
            private set

        @Volatile
        var IS_BG = false
            private set

        var STARTUP_ARGS: Array<String> = emptyArray()
            private set

        /**
         * Env marker set on the respawned child so we know not to fork again. The parent process
         * (the one the user launched) spawns a detached copy of itself and exits — the copy sees
         * this var and proceeds with the normal boot sequence in background mode.
         */
        private const val BG_RESPAWN_ENV = "PANO_BG_ACTIVE"

        @JvmStatic
        fun main(args: Array<String>) {
            // Silence JLine warnings as early as possible
            System.setProperty("org.jline.utils.Log.level", "ERROR")

            STARTUP_ARGS = args
            IS_DEV = Args.hasFlag(args, "--dev")
            IS_DEMO = Args.hasFlag(args, "--demo")
            val noGui = Args.hasFlag(args, "-nogui")
            val bg = Args.hasFlag(args, "-bg")

            // -bg only controls terminal detachment. The launching process spawns a child with
            // the same args (env marker prevents an infinite loop) and exits, so closing the
            // terminal/SSH session no longer kills the platform. GUI / -nogui is independent:
            // -bg alone still tries to open the Swing GUI, -bg -nogui stays headless.
            // In container mode the launcher owns the process (exit 75 = relaunch), so never detach.
            val containerMode = ContainerMode.current.active
            if (bg && containerMode) {
                System.err.println("Ignoring -bg: Pano runs in container mode, the container launcher manages the process.")
            }

            val isBgChild = !System.getenv(BG_RESPAWN_ENV).isNullOrEmpty()

            // First thing that can touch the disk: until this returns, nothing of Pano's own exists in
            // the working directory (no logs, no config, no GUI files), so a "no" leaves it untouched.
            // Whoever launches asks, so the -bg parent does and its detached copy does not; a container's
            // data directory is a managed volume that is never asked about.
            FirstRunGuard.confirmOrExit(
                args = args,
                gui = !noGui && UiConsole.isGuiAvailable(),
                alreadyHandled = containerMode || isBgChild
            )

            if (bg && !containerMode && !isBgChild) {
                respawnDetachedAndExit(args)
                return
            }

            IS_BG = bg && !containerMode

            if (!noGui) {
                // Try GUI first; if it fails (headless or no display), do normal start.
                if (UiConsole.isGuiAvailable()) {
                    UiConsole.showConsoleWindow("Pano v${VERSION} Console")
                    IS_GUI = true
                    vertx.deployVerticle(Main())
                    return
                }
                // GUI not available -> fall back to normal start
            }

            runBlocking {
                vertx.deployVerticle(Main()).coAwait()

                // Wait for the shutdown signal from anywhere (stop command, ctrl+c, gui close)
                mainShutdownDeferred.await()

                // ConsoleInputReader is skipped in -bg mode (stdin is /dev/null) — only stop it
                // when it was actually started.
                if (!IS_BG) {
                    ConsoleInputReader.stop(false)
                }

                logStopped()

                // Final flush
                System.out.flush()
                System.err.flush()

                // Give a tiny bit of time for logs to process
                delay(100)

                if (!IS_BG) {
                    ConsoleInputReader.stop(true)
                }
                processExit.exit()
            }
        }

        enum class EnvironmentType {
            DEVELOPMENT, RELEASE
        }

        lateinit var applicationContext: AnnotationConfigApplicationContext

        // Lazy: building it creates a logger, and Log4j opens logs/latest.log as soon as it exists,
        // which must not happen while the class loads (the first-run question comes before that).
        val commandManager by lazy { CommandManager() }

        private val mainShutdownDeferred = CompletableDeferred<Unit>()

        /** Exit code the main thread ends the JVM with (75 = container relaunch). */
        val processExit = ProcessExit()

        fun signalMainShutdown() = mainShutdownDeferred.complete(Unit)

        private val stoppedLogged = java.util.concurrent.atomic.AtomicBoolean(false)

        /** The goodbye line, once: both the verticle's stop() and the main thread reach it. */
        private fun logStopped() {
            if (stoppedLogged.compareAndSet(false, true)) {
                logger.info("Pano is now stopped. Bye!")
            }
        }

        private val isStopping = java.util.concurrent.atomic.AtomicBoolean(false)
        fun isStopping() = isStopping.get()

        val logger by lazy {
            LoggerFactory.getLogger("Pano")
        }

        /**
         * Spawn a fresh JVM with the same args as the current one, set the respawn marker, and
         * exit. On Windows we prefer javaw.exe so no stray console window pops up; on POSIX the
         * orphaned child gets reparented to init/launchd, which is what we want.
         */
        private fun respawnDetachedAndExit(args: Array<String>) {
            try {
                val javaHome = System.getProperty("java.home")
                val isWindows = System.getProperty("os.name").lowercase().contains("win")
                val javaExe = if (isWindows) {
                    val w = java.nio.file.Path.of(javaHome, "bin", "javaw.exe")
                    if (java.nio.file.Files.exists(w)) w.toString()
                    else java.nio.file.Path.of(javaHome, "bin", "java.exe").toString()
                } else {
                    java.nio.file.Path.of(javaHome, "bin", "java").toString()
                }

                val targetJar = java.nio.file.Path.of(
                    Main::class.java.protectionDomain.codeSource.location.toURI()
                ).toAbsolutePath().toString()

                val cmd = mutableListOf(javaExe, "-jar", targetJar)
                cmd.addAll(args)

                val pb = ProcessBuilder(cmd)
                pb.environment()[BG_RESPAWN_ENV] = "1"
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD)
                pb.redirectError(ProcessBuilder.Redirect.DISCARD)
                pb.redirectInput(ProcessBuilder.Redirect.from(File(if (isWindows) "NUL" else "/dev/null")))

                val child = pb.start()
                println("Pano is starting in background (pid=${child.pid()}). Stdout/stderr are discarded; check the logs folder.")
                System.out.flush()
                exitProcess(0)
            } catch (e: Exception) {
                System.err.println("Failed to respawn in background mode: ${e.message}")
                e.printStackTrace()
                exitProcess(1)
            }
        }

        /** Bold green + reset so the Pano URL stands out in the console. */
        private const val CONSOLE_BOLD_GREEN = "\u001B[1;32m"
        private const val CONSOLE_RESET = "\u001B[0m"
    }

    private lateinit var router: Router
    private lateinit var configManager: ConfigManager
    private lateinit var pluginManager: PluginManager
    private lateinit var uiManager: UIManager
    private lateinit var acmeManager: AcmeManager
    @Volatile
    private var httpsServer: HttpServer? = null
    private lateinit var localNodeManager: LocalNodeManager
    private lateinit var databaseManager: DatabaseManager
    private val shutdownDeferred = CompletableDeferred<Unit>()

    /**
     * Graceful shutdown. [exitCode] is what the JVM exits with afterwards (default 1 on [error], else 0);
     * container mode passes [ContainerMode.EXIT_RESTART] so the launcher relaunches Pano.
     */
    suspend fun shutdown(error: Boolean = false, exit: Boolean = true, exitCode: Int = if (error) 1 else 0) {
        if (!isStopping.compareAndSet(false, true)) {
            // Wait for existing shutdown if requested
            try {
                withTimeout(10000) { shutdownDeferred.await() }
            } catch (_: Exception) {}
            return
        }

        processExit.request(exitCode)
        logger.info("Gracefully shutting down Pano...")

        // On its own scope: a caller on the Vert.x dispatcher (panel restart, restore) cannot be
        // resumed once Vert.x is closed, and the exit below must still happen. It used to run in
        // the caller, was cancelled right after the close, and in GUI mode the old process stayed
        // alive behind every restart.
        val stopping = CoroutineScope(Dispatchers.IO).launch {
            try {
                withTimeout(10000) {
                    Main.vertx.close().coAwait()
                }
            } catch (e: Exception) {
                logger.warn("Vert.x shutdown reached timeout or failed: ${e.message}")
            } finally {
                shutdownDeferred.complete(Unit)

                // This wakes up the main thread's await()
                signalMainShutdown()

                // If we are NOT in the main loop thread (e.g. GUI mode),
                // we should manually exit after a delay if signal wasn't caught
                if (IS_GUI && exit) {
                    withContext(NonCancellable) { delay(1000) }
                    processExit.exit()
                }
            }
        }

        try {
            stopping.join()
        } catch (_: CancellationException) {
            // The caller's dispatcher went away with Vert.x; the shutdown itself carries on.
        }
    }

    private fun hookCommands() {
        val commandExecutors = applicationContext.getBeansOfType(CommandExecutor::class.java)
        commandExecutors.values.forEach { executor ->
            commandManager.registerCommands(executor)
        }

        UiConsole.setHistoryLimit(configManager.config.consoleHistoryLimit)
        
        UiConsole.setCommandHandler { cmd ->
            commandManager.executeCommand(UiConsoleCommandSender(), cmd)
        }

        // In -bg mode there is no terminal attached; spinning up JLine just spams warnings
        // and leaks a thread that can't read anything anyway.
        if (!IS_BG) {
            ConsoleInputReader(this, commandManager, configManager).start()
        }
    }

    private class UiConsoleCommandSender : CommandSender {
        override fun sendMessage(message: String) {
            Main.logger.info(message)
        }

        override fun getName(): String {
            return "UI_CONSOLE"
        }
    }


    private fun hookShutdown() {
        UiConsole.setInterruptHandler { shutdown() }

        Runtime.getRuntime().addShutdownHook(Thread {
            if (!isStopping()) {
                runBlocking { shutdown(exit = false) }
            }

            // Log4j's own shutdown hook is disabled (log4j2.properties): it ran next to this one
            // and cut the log file off at "Gracefully shutting down". Close it once we are done.
            org.apache.logging.log4j.LogManager.shutdown()
        })
    }

    override suspend fun start() {
        logger.info(
            "\n" + " ______   ______     __   __     ______    \n" + "/\\  == \\ /\\  __ \\   /\\ \"-.\\ \\   /\\  __ \\   \n" + "\\ \\  _-/ \\ \\  __ \\  \\ \\ \\-.  \\  \\ \\ \\/\\ \\  \n" + " \\ \\_\\    \\ \\_\\ \\_\\  \\ \\_\\\\\"\\_\\  \\ \\_____\\ \n" + "  \\/_/     \\/_/\\/_/   \\/_/ \\/_/   \\/_____/  v${VERSION}\n" + "                                           "
        )
        logger.info("Hello World!")

        hookShutdown()

        try {
            init()

            startWebServer()
        } catch (e: Throwable) {
            failStartup(e)
        }
    }

    /**
     * A boot step failed. Logged through the logger so the reason reaches `logs/latest.log` (a bare
     * `System.exit` or an uncaught exception left it on stderr only), then an ordinary shutdown so
     * whatever already started is stopped. The GUI window stays open for the owner to read it.
     */
    private fun failStartup(e: Throwable) {
        if (e is StartupFailure) {
            logger.error(e.message, e.cause)
        } else {
            logger.error("Pano could not start: ${e.message ?: e.toString()}", e)
        }

        // Off the verticle context: closing Vert.x from inside start() would wait on itself.
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            shutdown(error = true, exit = !IS_GUI)
        }
    }

    override suspend fun stop() {
        logger.info("Stopping Pano components...")

        if (::pluginManager.isInitialized) {
            logger.info("Stopping plugins...")
            try {
                pluginManager.stopPlugins()
            } catch (e: Exception) {
                logger.error("Failed to stop plugins", e)
            }
        }

        if (::uiManager.isInitialized) {
            uiManager.shutdown()
        }

        // Only stops the daemon when the operator asked for that; by default the managed servers
        // outlive a Pano restart.
        if (::localNodeManager.isInitialized) {
            try {
                localNodeManager.shutdown()
            } catch (e: Exception) {
                logger.error("Failed to stop the local node", e)
            }
        }

        try {
            if (applicationContext.containsBean("mariaDBManager")) {
                val mariaDBManager = applicationContext.getBean(MariaDBManager::class.java)
                mariaDBManager.stop()
            }
        } catch (_: Exception) {}

        ConsoleInputReader.stop(false)
        logStopped()
        // Last line of the console: nothing may follow the "close this window" hint.
        UiConsole.markStopped()
    }

    private suspend fun executeBlocking(unit: () -> Unit) {
        vertx.executeBlocking {
            unit.invoke()
        }.coAwait()
    }

    private suspend fun init() {
        executeBlocking {
            initDependencyInjection()
        }

        initConfigManager()

        executeBlocking {
            clearTempFiles()
        }

        var isPlatformInstalled = false

        executeBlocking {
            isPlatformInstalled = initSetupManager()
        }

        // Init MariaDB before plugins
        initMariaDBManager()

        executeBlocking {
            initPluginManager()

            initPermissionRegistry()

            loadPlugins()
        }

        // Gate 0 (doc 04 section 7) is a suspend step of the boot, not a runBlocking inside executeBlocking: the install
        // code runs its own executeBlocking work, which queued behind the blocked worker and never ran (BOOT-02).
        reconcileCompatibility()

        executeBlocking {
            startPlugins()
        }

        syncHostedPanoUrls()

        if (!isPlatformInstalled) {
            isPlatformInstalled = runHostedAutoSetup()
        }

        if (isPlatformInstalled) {
            initDatabaseManager()

            initWebhookDispatcher()

            initI18nManager()

            initServerManager()

            initNodeManager()

            initLocalNodeManager()

            initPluginUpdateSweeper()

            initUpdateManager()

            announceIncompatibleResources()

            initTelemetryManager()

            initPanoHostManager()

            initOnlinePlayerTracker()

            initServerMetricsRecorder()

            initScheduleRunner()

            initPanoBackupManager()

            initLicenseManager()

            // Must follow initI18nManager(): composing page.hbs resolves its title and message from
            // the translation bundle. Before setup that bundle is empty, and the manager is not
            // needed anyway (isEnabled() requires setupDone, and resolveCompiledPage() composes on
            // demand once FinishAPI has loaded the translations).
            executeBlocking {
                initMaintenanceModeManager()
            }
        }

        executeBlocking {
            initUiManager()

            initRoutes()

            runBlocking {
                initAcmeManager()
            }
        }

        hookCommands()
    }

    private suspend fun initAcmeManager() {
        logger.info("Initializing ACME manager")

        acmeManager = applicationContext.getBean(AcmeManager::class.java)

        acmeManager.init(router)
    }

    private suspend fun initI18nManager() {
        logger.info("Initializing i18n manager")

        val i18nManager = applicationContext.getBean(I18nManager::class.java)

        i18nManager.init()
    }

    private suspend fun initUpdateManager() {
        logger.info("Initializing update manager")

        val updateManager = applicationContext.getBean(UpdateManager::class.java)

        updateManager.init()
    }

    private fun initTelemetryManager() {
        logger.info("Initializing telemetry manager")

        val telemetryManager = applicationContext.getBean(TelemetryManager::class.java)

        telemetryManager.init()
    }

    /**
     * Pano Host first boot: finishes setup from the control plane's order-form answers (or prefills
     * the installer) before the UI manager picks setup-ui or the panel/theme. True when setup is now done.
     */
    private suspend fun runHostedAutoSetup(): Boolean = try {
        applicationContext.getBean(HostedAutoSetupRunner::class.java).run()
    } catch (e: Throwable) {
        if (e is VirtualMachineError) throw e
        logger.error("Pano Host automatic setup failed, the installer runs: {}", e.javaClass.simpleName)
        false
    }

    /**
     * Pano Host only: takes the website and API addresses of this instance's environment before the
     * installer or the panel start, so neither sends the owner to panomc.com from dev or local.
     */
    private suspend fun syncHostedPanoUrls() {
        if (!HostedEnvConfig.current.isHosted) return

        try {
            applicationContext.getBean(PanoHostManager::class.java).syncPanoUrls()
        } catch (e: Throwable) {
            if (e is VirtualMachineError) throw e
            logger.warn("Pano Host: could not take the environment's addresses: {}", e.javaClass.simpleName)
        }
    }

    /** Pano Host only: tells the control plane this instance supports panel SSO. */
    private fun initPanoHostManager() {
        val panoHostManager = applicationContext.getBean(PanoHostManager::class.java)

        if (!panoHostManager.ssoEnabled) return

        logger.info("Initializing Pano Host integration")

        panoHostManager.announceCapabilities()

        // Linked Pano Host Minecraft servers: unlisted ones become unavailable, never deleted.
        applicationContext.getBean(com.panomc.platform.hosted.PanoHostNodeService::class.java).reconcileInBackground()
    }

    /** Arms the webhook timer now that the database is up, so deliveries left from the last run go out at once. */
    private fun initWebhookDispatcher() {
        try {
            logger.info("Initializing webhook dispatcher")

            applicationContext.getBean(com.panomc.platform.webhook.WebhookDispatcher::class.java).start()
        } catch (e: Throwable) {
            if (e is VirtualMachineError) throw e

            logger.error("The webhook dispatcher could not be armed; it starts with the first publish", e)
        }
    }

    private fun initOnlinePlayerTracker() {
        logger.info("Initializing online player tracker")

        val onlinePlayerTracker = applicationContext.getBean(OnlinePlayerTracker::class.java)

        onlinePlayerTracker.start()
    }

    private fun initServerMetricsRecorder() {
        logger.info("Initializing server metrics recorder")

        val serverMetricsRecorder =
            applicationContext.getBean(com.panomc.platform.server.metrics.ServerMetricsRecorder::class.java)

        serverMetricsRecorder.start()
    }

    private fun initScheduleRunner() {
        logger.info("Initializing server schedule runner")

        val scheduleRunner =
            applicationContext.getBean(com.panomc.platform.server.schedule.ScheduleRunner::class.java)

        scheduleRunner.start()
    }

    private fun initPanoBackupManager() {
        logger.info("Initializing Pano Backup manager")

        applicationContext.getBean(com.panomc.platform.backup.PanoBackupManager::class.java).start()
    }

    private fun initLicenseManager() {
        logger.info("Initializing license manager (renewal sweep)")

        val licenseManager = applicationContext.getBean(com.panomc.platform.license.LicenseManager::class.java)

        licenseManager.init()
    }

    private fun initPluginManager() {
        logger.info("Initializing plugin manager")

        pluginManager = applicationContext.getBean(PluginManager::class.java)
    }

    private fun loadPlugins() {
        logger.info("Loading plugins")

        pluginManager.loadPlugins()
    }

    private fun startPlugins() {
        logger.info("Starting enabled plugins")

        pluginManager.startPlugins()
    }

    /**
     * Gate 0: replaces plugins and themes outside the supported API level with a compatible store version, after they
     * are loaded (so the gate has judged them) and before they are started and before the theme is prepared. A boot
     * with nothing refused pays one catalog scan. Never fails the boot: a reconcile that cannot run leaves the refused
     * resources refused, as without it.
     */
    private suspend fun reconcileCompatibility() {
        try {
            applicationContext.getBean(CompatibilityReconciler::class.java).reconcile(atBoot = true)
        } catch (e: Throwable) {
            if (e is VirtualMachineError || e is kotlinx.coroutines.CancellationException) throw e

            logger.error("The compatibility reconcile failed; refused plugins and themes stay refused", e)
        }
    }

    /**
     * Tells the admins about the resources the boot reconcile left refused. Needs the database and the
     * notification manager, which the reconcile itself runs before.
     */
    private suspend fun announceIncompatibleResources() {
        try {
            applicationContext.getBean(CompatibilityReconciler::class.java).announceRefusals()
        } catch (e: Throwable) {
            if (e is VirtualMachineError) throw e

            logger.error("Could not announce the incompatible resources", e)
        }
    }

    private fun initPermissionRegistry() {
        logger.info("Initializing permission registry")

        val permissionRegistry = applicationContext.getBean(PermissionRegistry::class.java)

        permissionRegistry.initialize(applicationContext)

        pluginManager.addLifecycleListener(permissionRegistry)
    }

    internal fun clearTempFiles() {
        val uploadsFolderTempFolder = File(configManager.config.fileUploadsFolder + File.separator + "temp")

        uploadsFolderTempFolder.deleteRecursively()

        File(AppConstants.TEMP_FOLDER).deleteRecursively()
    }

    private fun initDependencyInjection() {
        logger.info("Initializing dependency injection")

        SpringConfig.setDefaults(vertx, logger)

        applicationContext = AnnotationConfigApplicationContext()
        applicationContext.register(SpringConfig::class.java)
        applicationContext.beanFactory.registerSingleton("main", this)
        applicationContext.beanFactory.registerSingleton("commandManager", commandManager)
        applicationContext.refresh()
    }

    // Reads/repairs maintenance/page.hbs and loads the ban store, so it must run inside
    // executeBlocking and before initRoutes() registers the maintenance gate.
    private fun initMaintenanceModeManager() {
        logger.info("Initializing maintenance mode manager")

        val maintenanceModeManager = applicationContext.getBean(MaintenanceModeManager::class.java)

        maintenanceModeManager.init()
    }

    private fun initUiManager() {
        logger.info("Initializing UI manager")

        uiManager = applicationContext.getBean(UIManager::class.java)

        uiManager.init()
    }

    private suspend fun initConfigManager() {
        logger.info("Initializing config manager")

        configManager = applicationContext.getBean(ConfigManager::class.java)

        try {
            configManager.init()
        } catch (e: Exception) {
            logger.error(e.message ?: e.toString(), e)
        }
    }

    private fun initSetupManager(): Boolean {
        logger.info("Checking is platform installed")

        val setupManager = applicationContext.getBean(SetupManager::class.java)

        if (!setupManager.isSetupDone()) {
            logger.info("Platform is not installed! Skipping database manager initializing")

            return false
        }

        logger.info("Platform is installed")

        return true
    }

    private suspend fun initMariaDBManager() {
        val setupManager = applicationContext.getBean(SetupManager::class.java)
        if (configManager.config.database.type == "portable" && setupManager.isSetupDone()) {
            logger.info("Starting Portable MariaDB...")
            val mariaDBManager = applicationContext.getBean(MariaDBManager::class.java)
            mariaDBManager.start()
        }
    }

    private suspend fun initDatabaseManager() {
        logger.info("Initializing database manager")
        databaseManager = applicationContext.getBean(DatabaseManager::class.java)
        databaseManager.init()

        val pluginDatabaseManager = applicationContext.getBean(PluginDatabaseManager::class.java)

        pluginDatabaseManager.checkOrphanedPlugins()
    }

    private suspend fun initServerManager() {
        logger.info("Initializing server manager")

        val serverManager = applicationContext.getBean(ServerManager::class.java)

        serverManager.init()
    }

    private suspend fun initNodeManager() {
        logger.info("Initializing node manager")

        val nodeManager = applicationContext.getBean(NodeManager::class.java)

        nodeManager.init()
    }

    private fun initPluginUpdateSweeper() {
        logger.info("Initializing plugin update sweeper")

        applicationContext.getBean(PluginUpdateSweeper::class.java).init()
    }

    private suspend fun initLocalNodeManager() {
        logger.info("Initializing local node manager")

        localNodeManager = applicationContext.getBean(LocalNodeManager::class.java)

        localNodeManager.init()

        // The daemon jar Pano hands to every node and Pano Agent has to be this release's, also on
        // an install that runs no local node and right after Pano updated itself.
        applicationContext.getBean(NodeJarSync::class.java).syncInBackground()
    }

    private fun initRoutes() {
        logger.info("Initializing routes")

        try {
            val routerProvider = applicationContext.getBean(RouterProvider::class.java)
            routerProvider.initialize()
            router = applicationContext.getBean(Router::class.java)
        } catch (e: Exception) {
            throw StartupFailure("Failed to initialize routes.", e)
        }
    }

    private fun startWebServer() {
        val serverConfig = configManager.config.server

        // Vert.x may throw on junk HTTP: bad % escapes in path, HTTP/1.x without Host (RFC 9112), etc.
        val safeRouter = catchBadClientRequests(router)

        if (serverConfig.sslMode == PanoConfig.Companion.SslMode.DISABLED) {
            startHttpServer(serverConfig, safeRouter)
        } else {
            val httpHandler =
                if (serverConfig.redirectHttps) {
                    catchBadClientRequests(getHttpRedirectHandler(serverConfig, safeRouter))
                } else {
                    safeRouter
                }
            startHttpServer(serverConfig, httpHandler)
            startHttpsServer(serverConfig, safeRouter)
        }
    }

    /**
     * Turns common client/protocol garbage into HTTP 400 instead of "Unhandled exception in router".
     * Does not cover pre-handler codec errors (e.g. TLS or HTML sent to a plain HTTP port — see ConnectionBase logs).
     */
    private fun catchBadClientRequests(handler: Handler<HttpServerRequest>): Handler<HttpServerRequest> {
        return Handler { req ->
            try {
                handler.handle(req)
            } catch (e: IllegalArgumentException) {
                if (e.message?.contains("Invalid escape sequence") == true) {
                    respond400IfOpen(req)
                } else {
                    throw e
                }
            } catch (e: VertxException) {
                if (e.message?.contains("Host") == true && e.message?.contains("required") == true) {
                    respond400IfOpen(req)
                } else {
                    throw e
                }
            }
        }
    }

    private fun respond400IfOpen(req: HttpServerRequest) {
        if (!req.response().ended()) {
            req.response().setStatusCode(400).end()
        }
    }

    private fun buildPanoUrlFromWebsiteUrl(): String? {
        val raw = configManager.config.websiteUrl.trim()
        if (raw.isEmpty()) return null
        var base = raw.trimEnd('/')
        if (base.endsWith("/panel", ignoreCase = true)) {
            base = base.substring(0, base.length - 6).trimEnd('/')
        }
        return base.ifEmpty { null }
    }

    private fun buildLocalPanoUrl(scheme: String, host: String, port: Int): String {
        val h = when (host) {
            "0.0.0.0" -> "127.0.0.1"
            "[::]", "::" -> "127.0.0.1"
            else -> host
        }
        val defaultPort = if (scheme == "https") 443 else 80
        val p = if (port == defaultPort) "" else ":$port"
        return "$scheme://$h$p"
    }

    private fun logWebServerReady(scheme: String, host: String, port: Int) {
        val startup = TimeUtil.getStartupTime()
        logger.info("Started listening on $scheme://$host:$port, ready to rock & roll! (${startup}s)")
        val green = CONSOLE_BOLD_GREEN
        val reset = CONSOLE_RESET
        val fromConfig = buildPanoUrlFromWebsiteUrl()
        if (fromConfig != null) {
            logger.info("${green}You can visit your Pano at: $fromConfig$reset")

            val explicitPort = WebsiteUrlUtil.explicitPort(configManager.config.websiteUrl)
            if (explicitPort != null && explicitPort == port) {
                logger.warn(
                    "website-url ('${configManager.config.websiteUrl}') includes port :$explicitPort, the same " +
                            "port Pano listens on internally. If visitors reach your site through a reverse proxy " +
                            "(Nginx/Apache/Cloudflare), remove the port from website-url (e.g. https://your-domain.com) " +
                            "so redirects and email/cookie links don't leak the internal port. If Pano is exposed " +
                            "directly on this port, you can ignore this."
                )
            }
        } else {
            val fallback = buildLocalPanoUrl(scheme, host, port)
            logger.info("${green}You can visit your Pano at: $fallback (set website-url in config to your public site URL if users reach Pano through a different host or port).$reset")
        }
        UiConsole.markReady()
    }

    private fun startHttpServer(serverConfig: PanoConfig.Companion.ServerConfig, handler: Handler<HttpServerRequest>) {
        val host = serverConfig.host
        val port = serverConfig.httpPort
        val isSslEnabled = serverConfig.sslMode != PanoConfig.Companion.SslMode.DISABLED

        logger.info("Creating HTTP server on port $port")
        vertx.createHttpServer(PlainHttpServerOptions.create()).requestHandler(handler).listen(port, host).onSuccess {
                if (isSslEnabled) {
                    logger.info("HTTP server is listening on $port. Ready for ACME challenges if needed.")
                    if (serverConfig.sslMode == PanoConfig.Companion.SslMode.LETS_ENCRYPT) {
                        acmeManager.prepareCertificates()
                    }
                } else {
                    logWebServerReady("http", host, port)
                }
            }.onFailure { result ->
                // Stay up: a shutdown here closes the console (and the GUI window) before the owner
                // can read why the port could not be taken.
                val message = ListenFailure.message("http", host, port, result, OPERATING_SYSTEM, "http-port")
                if (isSslEnabled) {
                    logger.warn(message)
                } else {
                    logger.error(message)
                }
                UiConsole.markReady()
            }
    }

    private fun startHttpsServer(serverConfig: PanoConfig.Companion.ServerConfig, handler: Handler<HttpServerRequest>) {
        val (options, canStart) = prepareHttpsOptions(serverConfig)

        if (serverConfig.sslMode == PanoConfig.Companion.SslMode.LETS_ENCRYPT) {
            // A first issuance starts the HTTPS server, a renewal swaps the certificate of the running one.
            acmeManager.onCertificateIssued = { certOptions ->
                vertx.runOnContext {
                    val running = httpsServer
                    if (running != null) {
                        running.updateSSLOptions(ServerSSLOptions().setKeyCertOptions(certOptions)).onSuccess {
                            logger.info("HTTPS server now uses the renewed Let's Encrypt certificate.")
                        }.onFailure { logger.error("Failed to apply the renewed Let's Encrypt certificate: ${it.message}") }
                    } else {
                        listenHttps(HttpServerOptions().setSsl(true).setKeyCertOptions(certOptions), serverConfig, handler)
                    }
                }
            }
        }

        if (!canStart) {
            UiConsole.markReady()
            return
        }

        listenHttps(options, serverConfig, handler)
    }

    private fun listenHttps(
        options: HttpServerOptions,
        serverConfig: PanoConfig.Companion.ServerConfig,
        handler: Handler<HttpServerRequest>
    ) {
        val host = serverConfig.host
        val port = serverConfig.httpsPort

        logger.info("Creating HTTPS server on port $port (Mode: ${serverConfig.sslMode})")
        vertx.createHttpServer(options).requestHandler(handler).listen(port, host).onSuccess {
                httpsServer = it
                logWebServerReady("https", host, port)
            }.onFailure { result ->
                logger.error(ListenFailure.message("https", host, port, result, OPERATING_SYSTEM, "https-port"))
                UiConsole.markReady()
            }
    }

    private fun getHttpRedirectHandler(
        serverConfig: PanoConfig.Companion.ServerConfig,
        delegate: Handler<HttpServerRequest>
    ): Handler<HttpServerRequest> {
        return Handler { req ->
            if (req.path().startsWith("/.well-known/acme-challenge/")) {
                delegate.handle(req)
            } else {
                val hostHeader = req.getHeader("Host")
                val domain = if (hostHeader != null) {
                    if (hostHeader.startsWith("[")) hostHeader.substringBefore("]:") + "]" else hostHeader.substringBefore(
                        ":"
                    )
                } else {
                    try {
                        java.net.URI(configManager.config.websiteUrl).host
                    } catch (e: Exception) {
                        null
                    }
                }

                if (domain == null || domain == "0.0.0.0") {
                    delegate.handle(req)
                } else {
                    val port = serverConfig.httpsPort
                    val portSuffix = if (port == 443) "" else ":$port"
                    val query = if (req.query().isNullOrBlank()) "" else "?" + req.query()
                    val redirectTo = "https://$domain$portSuffix${req.path()}$query"

                    req.response().setStatusCode(301).putHeader("Location", redirectTo).end()
                }
            }
        }
    }

    private fun prepareHttpsOptions(serverConfig: PanoConfig.Companion.ServerConfig): Pair<HttpServerOptions, Boolean> {
        val options = HttpServerOptions()
        var canStart = false

        when (serverConfig.sslMode) {
            PanoConfig.Companion.SslMode.MANUAL -> {
                val cert = serverConfig.sslCert
                val key = serverConfig.sslKey
                if (!cert.isNullOrBlank() && !key.isNullOrBlank()) {
                    try {
                        options.setSsl(true).setKeyCertOptions(
                                PemKeyCertOptions().setCertValue(Buffer.buffer(cert)).setKeyValue(Buffer.buffer(key))
                            )
                        canStart = true
                    } catch (e: Exception) {
                        logger.error("Failed to load SSL certificates: ${e.message}")
                    }
                } else {
                    logger.error("SSL Mode is MANUAL but certificates are missing!")
                }
            }

            PanoConfig.Companion.SslMode.LETS_ENCRYPT -> {
                acmeManager.getCertificateOptions()?.let {
                    options.setSsl(true).setKeyCertOptions(it)
                    canStart = true
                } ?: logger.warn("Let's Encrypt certificates are not found locally. Requesting new ones...")
            }

            else -> {}
        }
        return options to canStart
    }
}