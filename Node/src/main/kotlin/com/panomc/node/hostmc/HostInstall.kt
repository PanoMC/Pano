package com.panomc.node.hostmc

import com.panomc.node.net.InstallServerMessage
import com.panomc.node.net.InstallServerSpec
import com.panomc.node.net.ReinstallKeep
import com.panomc.node.task.TaskSink
import io.vertx.core.json.JsonObject

/**
 * `NODE_TASK install {software, mcVersion, build?, geyser, keepWorld: true, motd?}`.
 *
 * Java software is resolved by [HostSoftwareResolver] and installed by the node's own
 * `InstallService` (download / installer / BuildTools, reinstall with carry-over, Java check), as an
 * inner task `<taskId>:server` whose frames also reach `/v1/events`. A reinstall keeps the worlds
 * (`keepWorld`), plugins / mods and configs. Then every [Step] runs (Geyser, PROXY protocol, …) and
 * the outer task ends with what they report in its `DONE` frame.
 */
class HostInstall(
    private val backend: HostMcBackend,
    private val resolver: HostSoftwareResolver,
    private val reporter: TaskSink,
    /** `InstallService.install(message, reinstall)`. */
    private val runInstall: (InstallServerMessage, Boolean) -> Unit,
    /** The terminal frame of a task, from [HostMcController.terminal]. */
    private val terminal: (String) -> JsonObject?,
    private val serverName: () -> String,
    private val heapMb: Int?,
    /** [HostMcConfig.jvmArgs]: an install (also a software change) keeps the customer's JVM arguments. */
    private val jvmArgs: List<String> = emptyList()
) {
    /** Something an install does after the server files are in place. */
    fun interface Step {
        /** Adds what it did to [result]; throws [ControlException] to fail the install. */
        fun afterInstall(taskId: String, request: Request, result: JsonObject)
    }

    /**
     * [behindProxy] = the server is a backend its proxy reaches over the Portal's private network (no router in front):
     * the install leaves the server's PROXY reading off ([ProxyProtocolSetup]), or the proxy's logins would be dropped.
     * [viaVersion] = ViaVersion next to Geyser on a plugin server ([ViaVersionSetup]; null = an older control plane, left as it is).
     * [motd] = the server's name in the player's server list on a fresh install (never over a MOTD it already has; null =
     * the node's name, as before).
     */
    data class Request(
        val software: String, val mcVersion: String, val build: String?, val geyser: Boolean, val keepWorld: Boolean, val behindProxy: Boolean = false,
        val viaVersion: Boolean? = null,
        val motd: String? = null
    )

    /** Installs software no [HostSoftwareResolver] can (Bedrock). Null = not offered on this node. */
    fun interface Native {
        fun install(taskId: String, request: Request)
    }

    private val steps = mutableListOf<Step>()

    private val natives = mutableMapOf<String, Native>()

    fun addStep(step: Step) {
        steps += step
    }

    fun addNative(software: String, native: Native) {
        natives[software.uppercase()] = native
    }

    fun run(taskId: String, params: JsonObject) {
        val request = parse(params)
        val result = installServer(taskId, request)

        runSteps(taskId, request, result)

        reporter.done(
            taskId,
            HostMcConfig.SERVER_ID,
            KIND,
            "Installed ${request.software.lowercase()} ${request.mcVersion}",
            result
        )
    }

    /** The server files of [request] (no steps, no DONE): also what a modpack's loader is installed with. */
    fun installServer(taskId: String, request: Request): JsonObject {
        reporter.running(taskId, HostMcConfig.SERVER_ID, KIND, 1, "Preparing ${request.software.lowercase()} ${request.mcVersion}")

        val native = natives[request.software]

        if (native != null) {
            native.install(taskId, request)
        } else {
            installJava(taskId, request)
        }

        return JsonObject()
            .put("software", request.software)
            .put("mcVersion", request.mcVersion)
            .put("build", request.build)
    }

    /** Geyser, PROXY protocol, …: what every install does once the files are in place. */
    fun runSteps(taskId: String, request: Request, result: JsonObject) {
        steps.forEach { it.afterInstall(taskId, request, result) }
    }

    private fun installJava(taskId: String, request: Request) {
        if (request.software == HostSoftwareResolver.BEDROCK) {
            throw ControlException(422, "UNSUPPORTED_SOFTWARE", "Bedrock Dedicated is not available on this node.")
        }

        reporter.running(taskId, HostMcConfig.SERVER_ID, KIND, 2, "Looking up ${request.software.lowercase()} ${request.mcVersion}")

        val resolution = resolver.resolve(request.software, request.mcVersion, request.build)
        val inner = "$taskId$INNER_SUFFIX"

        val message = InstallServerMessage(
            serverUuid = HostMcConfig.SERVER_ID,
            taskId = inner,
            spec = InstallServerSpec(
                name = request.motd ?: serverName(),
                software = resolution.software,
                version = resolution.mcVersion,
                javaMajor = resolution.javaMajor,
                memoryMb = heapMb,
                jvmArgs = jvmArgs,
                port = GAME_PORT,
                acceptEula = true,
                downloadUrl = resolution.downloadUrl,
                installerUrl = resolution.installerUrl,
                build = resolution.buildSpec,
                keep = ReinstallKeep(worlds = request.keepWorld, plugins = true, configs = true)
            )
        )

        runInstall(message, backend.installed())

        val end = terminal(inner)

        if (end == null || end.getString("status") != "DONE") {
            throw ControlException(
                500,
                end?.getString("errorCode") ?: "INSTALL_FAILED",
                end?.getString("error") ?: "The server install did not finish."
            )
        }
    }

    companion object {
        const val KIND = "HOST_INSTALL"
        const val INNER_SUFFIX = ":server"

        /** The container's one Java port; the router and a dedicated IP both reach the server there. */
        const val GAME_PORT = 25565

        /** Software that can carry Geyser (+ Floodgate); on the proxies Bedrock players reach the whole network. */
        val GEYSER_SOFTWARE = setOf("PAPER", "SPIGOT", "PURPUR", "FABRIC", "NEOFORGE", "VELOCITY", "BUNGEECORD")

        /** The longest MOTD taken from the control plane (one server-list line). */
        const val MOTD_MAX = 59

        /** `motd`: one line, control characters dropped, at most [MOTD_MAX] characters; null when empty. */
        fun motdOf(params: JsonObject): String? =
            params.getString("motd")?.filterNot { it.isISOControl() }?.trim()?.take(MOTD_MAX)?.trim()?.takeIf { it.isNotEmpty() }

        fun parse(params: JsonObject): Request {
            val software = params.getString("software")?.uppercase()?.takeIf { it.isNotBlank() }
                ?: throw HostMcController.invalid("software", "required")
            val mcVersion = params.getString("mcVersion")?.takeIf { HostSoftwareResolver.isSafeSegment(it) }
                ?: throw HostMcController.invalid("mcVersion", "required")
            val build = params.getValue("build")?.toString()?.takeIf { it.isNotBlank() }
            val geyser = params.getBoolean("geyser", false)

            if (software == HostSoftwareResolver.MODPACK) {
                throw HostMcController.invalid("software", "use the modpack.install task for modpacks")
            }

            if (geyser && software !in GEYSER_SOFTWARE) {
                throw ControlException(422, "INVALID_INPUT", "geyser: unsupported_software")
            }

            return Request(
                software, mcVersion, build, geyser, params.getBoolean("keepWorld", true), params.getBoolean("behindProxy", false),
                params.getValue("viaVersion") as? Boolean,
                motdOf(params)
            )
        }
    }
}
