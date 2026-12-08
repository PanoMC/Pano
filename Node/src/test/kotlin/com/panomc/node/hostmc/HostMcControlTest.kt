package com.panomc.node.hostmc

import com.panomc.node.NodeCli
import com.panomc.node.net.InstallServerMessage
import com.panomc.node.server.JvmHeap
import com.panomc.node.server.ServerProcess
import com.panomc.node.server.ServerSpec
import com.panomc.node.util.NodeLogger
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.channels.Channels
import java.nio.file.Files

class HostMcControlTest {
    @TempDir
    lateinit var dir: File

    @AfterEach
    fun resetHeap() {
        JvmHeap.fixedHeapMb = null
    }

    @Test
    fun `reads the host-mc environment`() {
        val env = mapOf(
            "PANO_NODE_RUNTIME" to "host-mc",
            "PANO_NODE_SINGLE_SERVER" to "true",
            "PANO_NODE_CONTROL_SOCKET" to "/run/pano-node/control.sock",
            "PANO_NODE_JAVA_DIR" to "/opt/java",
            "PANO_NODE_HEAP_MB" to "3472",
            "PANO_NODE_DATA" to dir.path
        )

        val options = NodeCli.parse(emptyArray(), env::get)
        val hostMc = assertNotNull(options.hostMc).let { options.hostMc!! }

        assertEquals("HOST-MC", options.runtime)
        assertTrue(hostMc.singleServer)
        assertEquals(3472, hostMc.heapMb)
        assertEquals(File("/opt/java"), hostMc.javaDir)
        assertEquals(File("/run/pano-node/control.sock"), hostMc.controlSocket)
        assertEquals(File(dir.absoluteFile, "node"), hostMc.stateDir)
    }

    @Test
    fun `an ordinary node has no host-mc config and a bad heap is refused`() {
        assertNull(NodeCli.parse(emptyArray()) { null }.hostMc)

        assertThrows(IllegalArgumentException::class.java) {
            HostMcConfig.fromEnv(mapOf("PANO_NODE_HEAP_MB" to "12")::get, dir)
        }
        assertThrows(IllegalArgumentException::class.java) {
            HostMcConfig.fromEnv(mapOf("PANO_NODE_SINGLE_SERVER" to "maybe")::get, dir)
        }
    }

    @Test
    fun `the customer's JVM arguments come from PANO_NODE_JVM_ARGS and reach the start command`() {
        val config = HostMcConfig.fromEnv(mapOf("PANO_NODE_JVM_ARGS" to "  -XX:+UseZGC   -Dfoo=bar ")::get, dir)

        assertEquals(listOf("-XX:+UseZGC", "-Dfoo=bar"), config.jvmArgs)
        assertEquals(emptyList<String>(), HostMcConfig.fromEnv(mapOf<String, String>()::get, dir).jvmArgs)
        assertEquals(emptyList<String>(), HostMcConfig.parseJvmArgs("   "))

        val command = ServerProcess.buildCommand("java", "server.jar", ServerSpec(memoryMb = 4096, jvmArgs = config.jvmArgs), 21)

        assertTrue("-XX:+UseZGC" in command)
        assertTrue("-Dfoo=bar" in command)
    }

    @Test
    fun `a fixed heap is used as both Xms and Xmx`() {
        JvmHeap.fixedHeapMb = 3472

        val command = ServerProcess.buildCommand("java", "server.jar", ServerSpec(memoryMb = 4096), 21)

        assertTrue("-Xms3472M" in command)
        assertTrue("-Xmx3472M" in command)

        JvmHeap.fixedHeapMb = null

        assertFalse("-Xms3472M" in ServerProcess.buildCommand("java", "server.jar", ServerSpec(memoryMb = 4096), 21))
    }

    @Test
    fun `power, save and console methods reach the server`() {
        val backend = FakeBackend(dir).apply {
            installed = true
            software = "paper"
            state = "RUNNING"
        }
        val (controller, _) = controllerFor(backend)

        assertEquals(200, call(controller, "server.power", JsonObject().put("action", "restart")).status)
        assertEquals(listOf("RESTART"), backend.power)
        assertEquals("INVALID_INPUT", errorCode(call(controller, "server.power", JsonObject().put("action", "explode"))))

        call(controller, "save", JsonObject().put("mode", "off"))
        call(controller, "save", JsonObject().put("mode", "flush"))
        call(controller, "save", JsonObject().put("mode", "on"))
        assertEquals(listOf("save-off", "save-all flush", "save-on"), backend.commands)

        assertEquals(200, call(controller, "console.command", JsonObject().put("command", "say hi")).status)
        assertEquals("INVALID_INPUT", errorCode(call(controller, "console.command", JsonObject().put("command", "a\nb"))))

        val status = call(controller, "server.status").body.getJsonObject("result")
        assertEquals("RUNNING", status.getString("state"))
        assertEquals("UNKNOWN_METHOD", errorCode(call(controller, "nope")))
    }

    @Test
    fun `bedrock saves with its own commands and a stopped server is not saved`() {
        val backend = FakeBackend(dir).apply {
            installed = true
            software = "bedrock"
            state = "RUNNING"
        }
        val (controller, _) = controllerFor(backend)

        call(controller, "save", JsonObject().put("mode", "off"))
        assertEquals(listOf("save hold"), backend.commands)

        backend.state = "STOPPED"
        val result = call(controller, "save", JsonObject().put("mode", "flush")).body.getJsonObject("result")
        assertEquals(false, result.getBoolean("applied"))
    }

    @Test
    fun `power on a node with nothing installed is refused`() {
        val (controller, _) = controllerFor(FakeBackend(dir))

        assertEquals("NOT_INSTALLED", errorCode(call(controller, "server.power", JsonObject().put("action", "start"))))
    }

    @Test
    fun `tasks are queued, reported and not accepted twice`() {
        val (controller, _) = controllerFor(FakeBackend(dir))
        var ran = 0

        controller.registerOp("noop") { _, _ -> ran++ }

        val accepted = controller.handle("POST", "/v1/tasks", JsonObject().put("taskId", "t1").put("op", "noop"))

        assertEquals(202, accepted.status)
        assertEquals(1, ran)
        assertEquals("DONE", controller.handle("GET", "/v1/tasks/t1", null).body.getString("status"))
        assertEquals(409, controller.handle("POST", "/v1/tasks", JsonObject().put("taskId", "t1").put("op", "noop")).status)
        assertEquals(404, controller.handle("POST", "/v1/tasks", JsonObject().put("taskId", "t2").put("op", "nope")).status)
        assertEquals(404, controller.handle("GET", "/v1/tasks/zzz", null).status)
    }

    @Test
    fun `a failing op ends its task FAILED with the code`() {
        val (controller, _) = controllerFor(FakeBackend(dir))

        controller.registerOp("boom") { _, _ -> throw ControlException(422, "NOPE", "no") }
        controller.handle("POST", "/v1/tasks", JsonObject().put("taskId", "t9").put("op", "boom"))

        val frame = controller.handle("GET", "/v1/tasks/t9", null).body

        assertEquals("FAILED", frame.getString("status"))
        assertEquals("NOPE", frame.getString("errorCode"))
    }

    @Test
    fun `pairing needs a URL and a token`() {
        val backend = FakeBackend(dir)
        val (controller, _) = controllerFor(backend)

        assertThrows(ControlException::class.java) {
            controller.handle("POST", "/v1/pair", JsonObject().put("panoUrl", "ftp://x").put("token", "t"))
        }

        val reply = controller.handle("POST", "/v1/pair", JsonObject().put("panoUrl", "https://kabuk.panomc.site/").put("token", "t"))

        assertEquals(true, reply.body.getJsonObject("result").getBoolean("paired"))
        assertEquals("https://kabuk.panomc.site", reply.body.getJsonObject("result").getString("panoUrl"))
        assertTrue(controller.handle("GET", "/v1/health", null).body.getBoolean("paired"))
    }

    @Test
    fun `install runs the node install as an inner task and ends DONE`() {
        val backend = FakeBackend(dir)
        val (controller, sink) = controllerFor(backend)
        val fetched = mutableListOf<String>()
        val resolver = HostSoftwareResolver { url ->
            fetched += url
            """[{"id":7,"channel":"STABLE","downloads":{"server:default":{"url":"https://fill-data.papermc.io/p.jar"}}}]"""
        }
        var installed: InstallServerMessage? = null
        val install = HostInstall(
            backend, resolver, sink,
            runInstall = { message, _ ->
                installed = message
                sink.done(message.taskId!!, "main", "INSTALL", "ok")
            },
            terminal = controller::terminal,
            serverName = { "kabuk" },
            heapMb = 3472
        )
        controller.registerOp("install") { taskId, params -> install.run(taskId, params) }

        controller.handle(
            "POST", "/v1/tasks",
            JsonObject().put("taskId", "i1").put("op", "install")
                .put("params", JsonObject().put("software", "PAPER").put("mcVersion", "1.21.4").put("geyser", false))
        )

        val message = installed!!
        assertEquals("i1:server", message.taskId)
        assertEquals("main", message.serverUuid)
        assertEquals("https://fill-data.papermc.io/p.jar", message.spec!!.downloadUrl)
        assertEquals(25565, message.spec!!.port)
        assertEquals(3472, message.spec!!.memoryMb)
        assertEquals(true, message.spec!!.keep!!.worlds)
        assertEquals("DONE", controller.terminal("i1")!!.getString("status"))
    }

    @Test
    fun `geyser on vanilla is refused as unsupported software`() {
        val exception = assertThrows(ControlException::class.java) {
            HostInstall.parse(JsonObject().put("software", "VANILLA").put("mcVersion", "1.21.4").put("geyser", true))
        }

        assertEquals("geyser: unsupported_software", exception.message)
    }

    @Test
    fun `a socket file that vanished is bound again`() {
        assumeTrue(Runtime.version().feature() >= 16, "needs a JDK with unix sockets")

        val socketFile = File(dir, "w.sock")
        val events = HostEvents()
        val backend = FakeBackend(dir).apply { installed = true; state = "RUNNING"; software = "paper" }
        val (controller, _) = controllerFor(backend, events)
        val server = ControlSocketServer(socketFile, controller, events, NodeLogger("test"), watchMillis = 50)

        server.start()

        try {
            Files.delete(socketFile.toPath())

            val deadline = System.currentTimeMillis() + 5000
            while (!socketFile.exists() && System.currentTimeMillis() < deadline) Thread.sleep(20)

            val reply = request(socketFile, "POST", "/v1/call", """{"method":"server.status"}""")
            assertTrue(reply.startsWith("HTTP/1.1 200"), reply)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `the socket answers calls and streams events`() {
        // Unix sockets need JDK 16+; the node's tests run on its Java 11 toolchain unless told otherwise.
        assumeTrue(Runtime.version().feature() >= 16, "needs a JDK with unix sockets")

        val socketFile = File(dir, "c.sock")
        val events = HostEvents()
        val backend = FakeBackend(dir).apply { installed = true; state = "RUNNING"; software = "paper" }
        val (controller, _) = controllerFor(backend, events)
        val server = ControlSocketServer(socketFile, controller, events, NodeLogger("test"))

        server.start()

        try {
            val reply = request(socketFile, "POST", "/v1/call", """{"method":"server.status"}""")

            assertTrue(reply.startsWith("HTTP/1.1 200"), reply)
            assertTrue(reply.contains("\"state\":\"RUNNING\""), reply)

            val bad = request(socketFile, "POST", "/v1/call", "not json")
            assertTrue(bad.startsWith("HTTP/1.1 400"), bad)

            ControlSocketServer.openUnixClient().use { client ->
                client.connect(ControlSocketServer.unixAddress(socketFile))
                val out = Channels.newOutputStream(client)
                out.write("GET /v1/events HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
                out.flush()

                val reader = BufferedReader(InputStreamReader(Channels.newInputStream(client)))
                assertTrue(reader.readLine().startsWith("HTTP/1.1 200"))

                val deadline = System.currentTimeMillis() + 5000
                while (events.subscriberCount == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)

                events.publish("console", JsonObject().put("line", "Done (1.2s)!"))

                var found = false
                while (!found && System.currentTimeMillis() < deadline) {
                    val line = reader.readLine() ?: break
                    found = line.contains("Done (1.2s)!")
                }
                assertTrue(found)
            }
        } finally {
            server.stop()
        }

        assertFalse(Files.exists(socketFile.toPath()))
    }

    @Test
    fun `requests are read and answered as plain HTTP 1-1`() {
        val crlf = "\r\n"
        val request = ControlSocketServer.readRequest(
            "POST /v1/call?x=1 HTTP/1.1${crlf}Content-Length: 2$crlf$crlf{}".byteInputStream()
        )!!

        assertEquals("POST", request.method)
        assertEquals("/v1/call", request.path)
        assertEquals(JsonObject(), request.body)

        assertThrows(IllegalArgumentException::class.java) {
            ControlSocketServer.readRequest("POST / HTTP/1.1${crlf}Transfer-Encoding: chunked$crlf$crlf".byteInputStream())
        }
        assertThrows(IllegalArgumentException::class.java) {
            ControlSocketServer.readRequest("POST / HTTP/1.1${crlf}Content-Length: 999999999$crlf$crlf".byteInputStream())
        }

        val out = java.io.ByteArrayOutputStream()
        ControlSocketServer.write(out, ControlResponse.error(409, "NOT_RUNNING", "no"))
        val text = out.toString(Charsets.UTF_8)

        assertTrue(text.startsWith("HTTP/1.1 409 Conflict$crlf"), text)
        assertTrue(text.endsWith("{\"error\":{\"code\":\"NOT_RUNNING\",\"message\":\"no\"}}"), text)
    }

private fun request(socket: File, method: String, path: String, body: String): String =
        ControlSocketServer.openUnixClient().use { client ->
            client.connect(ControlSocketServer.unixAddress(socket))
            val bytes = body.toByteArray()
            val out = Channels.newOutputStream(client)
            out.write("$method $path HTTP/1.1\r\nHost: x\r\nContent-Length: ${bytes.size}\r\n\r\n".toByteArray())
            out.write(bytes)
            out.flush()
            String(Channels.newInputStream(client).readAllBytes())
        }
}
