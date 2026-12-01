package com.panomc.node.hostmc

import com.panomc.node.task.TaskSink
import com.panomc.node.util.NodeLogger
import io.vertx.core.json.JsonObject
import java.io.File
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit

/** A server that is whatever the test says it is, and remembers what was done to it. */
class FakeBackend(override val serverDirectory: File) : HostMcBackend {
    var installed = false
    var software: String? = null
    var version: String? = null
    var state = "NOT_INSTALLED"
    val commands = mutableListOf<String>()
    val power = mutableListOf<String>()
    var paired = false

    override fun installed() = installed
    override fun software() = software
    override fun mcVersion() = version
    override fun state() = state
    override fun power(action: String) {
        power += action
    }

    override fun sendCommand(command: String): Boolean {
        commands += command
        return state == "RUNNING"
    }

    override fun players(): JsonObject? = null
    override fun consoleHistory(limit: Int?, skip: Int?, query: String?) = JsonObject().put("limit", limit)
    override fun consoleSearch(params: JsonObject) = JsonObject().put("query", params.getString("query"))
    override fun pair(panoUrl: String, token: String): JsonObject {
        paired = true
        return JsonObject().put("paired", true).put("panoUrl", panoUrl)
    }

    override fun unpair(): JsonObject {
        paired = false
        return JsonObject().put("paired", false)
    }

    override fun paired() = paired
}

/** The node reporter as the controller sees it: every frame goes straight to [sink]. */
class FrameSink(var sink: (JsonObject) -> Unit = {}) : TaskSink {
    val frames = mutableListOf<JsonObject>()

    private fun send(taskId: String, kind: String, status: String, percent: Int, message: String?, error: String?, extra: JsonObject?) {
        val frame = HostMcController.frame(taskId, kind, status, percent, message, error)
        extra?.forEach { frame.put(it.key, it.value) }
        synchronized(frames) { frames += frame }
        sink(frame)
    }

    override fun running(taskId: String, serverUuid: String?, kind: String, percent: Int, message: String?) =
        send(taskId, kind, "RUNNING", percent, message, null, null)

    override fun done(taskId: String, serverUuid: String?, kind: String, message: String?, extra: JsonObject?) =
        send(taskId, kind, "DONE", 100, message, null, extra)

    override fun failed(taskId: String, serverUuid: String?, kind: String, error: String, extra: JsonObject?) =
        send(taskId, kind, "FAILED", 100, null, error, extra)
}

/** Runs every task on the calling thread, so a test reads the result right after submitting. */
class DirectExecutor : AbstractExecutorService() {
    override fun execute(command: Runnable) = command.run()
    override fun shutdown() {}
    override fun shutdownNow(): MutableList<Runnable> = mutableListOf()
    override fun isShutdown() = false
    override fun isTerminated() = false
    override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
}

fun controllerFor(backend: HostMcBackend, events: HostEvents = HostEvents()): Pair<HostMcController, FrameSink> {
    val sink = FrameSink()
    val controller = HostMcController(backend, events, sink, NodeLogger("test"), DirectExecutor())
    sink.sink = { controller.onTaskFrame(it) }
    return controller to sink
}

fun call(controller: HostMcController, method: String, params: JsonObject = JsonObject()): ControlResponse =
    try {
        controller.handle("POST", "/v1/call", JsonObject().put("method", method).put("params", params))
    } catch (exception: ControlException) {
        ControlResponse.error(exception.status, exception.code, exception.message ?: "")
    }

fun errorCode(response: ControlResponse): String? = response.body.getJsonObject("error")?.getString("code")
