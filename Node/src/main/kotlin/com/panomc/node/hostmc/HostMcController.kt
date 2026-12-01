package com.panomc.node.hostmc

import com.panomc.node.NodeVersion
import com.panomc.node.task.InFlightTasks
import com.panomc.node.task.TaskSink
import com.panomc.node.util.NodeLogger
import io.vertx.core.json.JsonObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * What the controller needs from the daemon around it: the one server and the services that act on
 * it. An interface so the whole control API can be tested without a daemon, a socket or a JVM to
 * start.
 */
interface HostMcBackend {
    /** `/data/servers/main`, whether or not anything is installed there yet. */
    val serverDirectory: File

    /** Whether a server is registered (installed). */
    fun installed(): Boolean

    /** The installed server's software (`paper`, `bedrock`, …) or null. */
    fun software(): String?

    fun mcVersion(): String?

    /** `STOPPED`, `STARTING`, `RUNNING`, `STOPPING`, `CRASHED` or `NOT_INSTALLED`. */
    fun state(): String

    fun isRunning(): Boolean = state() == "RUNNING"

    fun power(action: String)

    /** Writes a line to the server's console; false when nothing could take it. */
    fun sendCommand(command: String): Boolean

    /** Players online / max and a name sample from the last status ping, when there was one. */
    fun players(): JsonObject?

    fun consoleHistory(limit: Int?, skip: Int?, query: String?): JsonObject

    fun consoleSearch(params: JsonObject): JsonObject

    fun pair(panoUrl: String, token: String): JsonObject

    fun unpair(): JsonObject

    fun paired(): Boolean
}

/**
 * The control API of a host-mc node (`agent-protocol.md` §5.3), behind [ControlSocketServer].
 *
 * | Route | Body → reply |
 * |---|---|
 * | `GET /v1/health` | → `{version, runtime, state, paired, busy}` |
 * | `POST /v1/call` | `{method, params}` → `{result}` — `NODE_CALL`, ≤ 30 s |
 * | `POST /v1/tasks` | `{taskId, op, params}` → 202 `{taskId, status: QUEUED}` — `NODE_TASK`; progress on `/v1/events` |
 * | `GET /v1/tasks/<taskId>` | → the task's last frame `{taskId, kind, status, percent, message, error, …}` |
 * | `POST /v1/pair` · `POST /v1/unpair` | `{panoUrl, token}` → `{paired}` — `NODE_PAIR` / `NODE_UNPAIR` |
 * | `GET /v1/events` | chunked NDJSON: `console`, `state`, `task`, `schedule` events (served by the socket) |
 *
 * Errors are `{error: {code, message}}` with 4xx/5xx. Methods and task ops are registered by the
 * feature classes ([register], [registerOp]); tasks run one at a time, in order (`task-queue`).
 */
class HostMcController(
    private val backend: HostMcBackend,
    private val events: HostEvents,
    private val reporter: TaskSink,
    private val logger: NodeLogger,
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "pano-host-task").apply { isDaemon = true }
    }
) : ControlRoutes {
    /** One `NODE_CALL` method: params in, result out; throw [ControlException] to refuse. */
    fun interface Method {
        fun call(params: JsonObject): Any?
    }

    /** One `NODE_TASK` op: reports through the reporter; returning without a terminal frame is DONE. */
    fun interface Op {
        fun run(taskId: String, params: JsonObject)
    }

    private val methods = ConcurrentHashMap<String, Method>()

    private val ops = ConcurrentHashMap<String, Op>()

    /** Every task's last frame, by id. Bounded: the oldest finished ones are forgotten first. */
    private val frames = object : LinkedHashMap<String, JsonObject>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JsonObject>?): Boolean = size > MAX_FRAMES
    }

    @Volatile
    private var busyTask: String? = null

    init {
        register("server.status") { status() }
        register("server.power") { params -> power(params) }
        register("console.history") { params ->
            backend.consoleHistory(params.getInteger("limit"), params.getInteger("skip"), params.getString("query"))
        }
        register("console.search") { params -> backend.consoleSearch(params) }
        register("console.command") { params ->
            val command = params.getString("command")?.trim()?.takeIf { it.isNotEmpty() && '\n' !in it && '\r' !in it }
                ?: throw invalid("command", "a single line is required")

            requireRunning()

            JsonObject().put("sent", backend.sendCommand(command))
        }
        register("save") { params -> save(params) }
        register("node.pair") { params -> pair(params) }
        register("node.unpair") { backend.unpair() }
    }

    fun register(name: String, method: Method) {
        methods[name] = method
    }

    fun registerOp(name: String, op: Op) {
        ops[name] = op
    }

    /** Fed with every task frame the node's reporter sends (installs, plugin downloads, …). */
    fun onTaskFrame(frame: JsonObject) {
        val taskId = frame.getString("taskId") ?: return

        synchronized(frames) { frames[taskId] = frame.copy() }

        events.publish("task", frame)
    }

    override fun handle(method: String, path: String, body: JsonObject?): ControlResponse = when {
        method == "GET" && path == "/v1/health" -> ControlResponse.ok(health())
        method == "POST" && path == "/v1/call" -> call(body ?: JsonObject())
        method == "POST" && path == "/v1/tasks" -> submit(body ?: JsonObject())
        method == "GET" && path.startsWith("/v1/tasks/") -> task(path.removePrefix("/v1/tasks/"))
        method == "POST" && path == "/v1/pair" -> ControlResponse.ok(JsonObject().put("result", pair(body ?: JsonObject())))
        method == "POST" && path == "/v1/unpair" -> ControlResponse.ok(JsonObject().put("result", backend.unpair()))
        else -> ControlResponse.error(404, "NOT_FOUND", "No route $method $path.")
    }

    fun call(body: JsonObject): ControlResponse {
        val name = body.getString("method") ?: throw invalid("method", "required")
        val method = methods[name] ?: return ControlResponse.error(404, "UNKNOWN_METHOD", "No method \"$name\".")
        val params = body.getJsonObject("params") ?: JsonObject()

        return ControlResponse.ok(JsonObject().put("result", method.call(params)))
    }

    fun submit(body: JsonObject): ControlResponse {
        val taskId = body.getString("taskId")?.takeIf { TASK_ID.matches(it) } ?: throw invalid("taskId", "required")
        val opName = body.getString("op") ?: throw invalid("op", "required")
        val params = body.getJsonObject("params") ?: JsonObject()

        if (opName == "java.ensure") {
            throw ControlException(501, "AGENT_SIDE", "java.ensure is done by the Portal agent, not pano-node.")
        }

        val op = ops[opName] ?: return ControlResponse.error(404, "UNKNOWN_OP", "No task op \"$opName\".")
        val kind = kindOf(opName)

        synchronized(frames) {
            if (frames.containsKey(taskId)) {
                return ControlResponse.error(409, "TASK_EXISTS", "Task $taskId was already submitted.")
            }

            frames[taskId] = frame(taskId, kind, "QUEUED", 0, null, null)
        }

        executor.execute {
            busyTask = taskId

            try {
                op.run(taskId, params)

                if (terminal(taskId) == null) {
                    reporter.done(taskId, HostMcConfig.SERVER_ID, kind, null)
                }
            } catch (exception: ControlException) {
                reporter.failed(taskId, HostMcConfig.SERVER_ID, kind, "${exception.code}: ${exception.message}",
                    JsonObject().put("errorCode", exception.code))
            } catch (exception: Exception) {
                logger.warn("Task $taskId ($opName) failed: ${exception.message}")

                reporter.failed(taskId, HostMcConfig.SERVER_ID, kind, InFlightTasks.errorOf(exception))
            } finally {
                busyTask = null
            }
        }

        return ControlResponse(202, JsonObject().put("taskId", taskId).put("status", "QUEUED"))
    }

    fun task(taskId: String): ControlResponse {
        val frame = synchronized(frames) { frames[taskId]?.copy() }
            ?: return ControlResponse.error(404, "UNKNOWN_TASK", "No task $taskId.")

        return ControlResponse.ok(frame)
    }

    /** The task's terminal frame (`DONE` / `FAILED`), or null while it runs. */
    fun terminal(taskId: String): JsonObject? = synchronized(frames) {
        frames[taskId]?.takeIf { it.getString("status") == "DONE" || it.getString("status") == "FAILED" }?.copy()
    }

    fun shutdown() {
        executor.shutdownNow()
    }

    private fun health(): JsonObject = JsonObject()
        .put("version", NodeVersion.VERSION)
        .put("runtime", HostMcConfig.RUNTIME)
        .put("state", backend.state())
        .put("paired", backend.paired())
        .put("busy", busyTask)

    private fun status(): JsonObject = JsonObject()
        .put("installed", backend.installed())
        .put("state", backend.state())
        .put("software", backend.software())
        .put("mcVersion", backend.mcVersion())
        .put("players", backend.players())
        .put("busy", busyTask)

    private fun power(params: JsonObject): JsonObject {
        val action = params.getString("action")?.lowercase()

        if (action !in POWER_ACTIONS) {
            throw invalid("action", "one of ${POWER_ACTIONS.joinToString("|")}")
        }

        if (!backend.installed()) {
            throw ControlException(409, "NOT_INSTALLED", "No server is installed yet.")
        }

        backend.power(action!!.uppercase())

        return JsonObject().put("accepted", true).put("state", backend.state())
    }

    /** `save {mode off|flush|on}` around a snapshot; a stopped server has nothing unsaved. */
    private fun save(params: JsonObject): JsonObject {
        val mode = params.getString("mode")?.lowercase()

        if (mode !in SAVE_MODES) {
            throw invalid("mode", "one of off|flush|on")
        }

        if (!backend.isRunning()) {
            return JsonObject().put("applied", false).put("reason", "NOT_RUNNING")
        }

        val bedrock = backend.software().equals("bedrock", ignoreCase = true)
        val command = when (mode) {
            "off" -> if (bedrock) "save hold" else "save-off"
            "flush" -> if (bedrock) "save query" else "save-all flush"
            else -> if (bedrock) "save resume" else "save-on"
        }

        return JsonObject().put("applied", backend.sendCommand(command)).put("command", command)
    }

    private fun pair(params: JsonObject): JsonObject {
        val panoUrl = params.getString("panoUrl")?.trim()?.trimEnd('/')
            ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
            ?: throw invalid("panoUrl", "an http(s) URL is required")
        val token = params.getString("token")?.trim()?.takeIf { it.isNotEmpty() } ?: throw invalid("token", "required")

        return backend.pair(panoUrl, token)
    }

    private fun requireRunning() {
        if (!backend.isRunning()) {
            throw ControlException(409, "NOT_RUNNING", "The server is not running.")
        }
    }

    companion object {
        val POWER_ACTIONS = setOf("start", "stop", "restart", "kill")
        val SAVE_MODES = setOf("off", "flush", "on")

        private val TASK_ID = Regex("^[A-Za-z0-9._:-]{1,128}$")
        private const val MAX_FRAMES = 256

        /** `modpack.install` → `HOST_MODPACK_INSTALL`, the `kind` on its frames. */
        fun kindOf(op: String) = "HOST_" + op.uppercase().replace('.', '_')

        fun invalid(field: String, reason: String) =
            ControlException(422, "INVALID_INPUT", "$field: $reason")

        fun frame(taskId: String, kind: String, status: String, percent: Int, message: String?, error: String?): JsonObject =
            JsonObject()
                .put("taskId", taskId)
                .put("serverUuid", HostMcConfig.SERVER_ID)
                .put("kind", kind)
                .put("status", status)
                .put("percent", percent)
                .put("message", message)
                .put("error", error)
    }
}
