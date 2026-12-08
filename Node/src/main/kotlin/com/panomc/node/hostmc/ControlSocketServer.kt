package com.panomc.node.hostmc

import com.panomc.node.util.NodeLogger
import io.vertx.core.json.JsonObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.ProtocolFamily
import java.net.SocketAddress
import java.net.StandardProtocolFamily
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One answer of the control API: an HTTP status and a JSON body. */
data class ControlResponse(val status: Int, val body: JsonObject) {
    companion object {
        fun ok(body: JsonObject = JsonObject()) = ControlResponse(200, body)

        fun error(status: Int, code: String, message: String) =
            ControlResponse(status, JsonObject().put("error", JsonObject().put("code", code).put("message", message)))
    }
}

/** What answers the requests the socket reads; `/v1/events` is served by the socket itself. */
fun interface ControlRoutes {
    fun handle(method: String, path: String, body: JsonObject?): ControlResponse
}

/**
 * The control socket of a host-mc node: HTTP/1.1 + JSON on a unix socket
 * (`/run/pano-node/control.sock`), the only door the Portal agent has into the container.
 *
 * No authentication beyond the socket's directory (0700 on the host): whoever can open the socket
 * is the agent. One request per connection (`Connection: close`), bodies capped at [MAX_BODY], so a
 * plain JDK `HttpClient`-less agent (curl `--unix-socket`, Vert.x, Netty) needs nothing special.
 *
 * `GET /v1/events` is the one streaming route: a chunked NDJSON stream of [HostEvents] (console
 * lines, server state, task progress, schedule triggers) that stays open until the agent closes it.
 *
 * Plain JDK (`UnixDomainSocketAddress`, JDK 16+) rather than Vert.x: Vert.x binds unix sockets only
 * with its native transports, which this daemon does not ship.
 */
class ControlSocketServer(
    private val socketFile: File,
    private val routes: ControlRoutes,
    private val events: HostEvents,
    private val logger: NodeLogger,
    /** How often [watchSocket] checks that the socket file is still there (0 = never). */
    private val watchMillis: Long = SOCKET_WATCH_MILLIS
) {
    private val running = AtomicBoolean(false)

    private var channel: ServerSocketChannel? = null

    private var acceptor: Thread? = null

    private val workers: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "pano-control").apply { isDaemon = true }
    }

    private var watcher: Thread? = null

    fun start() {
        running.set(true)
        bind()

        if (watchMillis > 0) {
            watcher = Thread({ watchSocket() }, "pano-control-watch").apply {
                isDaemon = true
                start()
            }
        }
    }

    /**
     * The socket file can vanish under a listening server (a second node process starting and stopping in the container,
     * a cleanup of the mounted directory): the agent then finds nothing to connect to, for good (seen on the sim Portal
     * 2026-12-08: "not connected" for 30+ min, only a container recreate helped). The file is checked every [watchMillis]
     * and the socket bound again when it is gone.
     */
    private fun watchSocket() {
        while (running.get()) {
            try {
                Thread.sleep(watchMillis)
            } catch (_: InterruptedException) {
                return
            }

            if (running.get() && !socketFile.exists()) {
                logger.warn("Control socket file ${socketFile.path} is gone; binding it again.")

                runCatching { bind() }.onFailure { logger.warn("Binding the control socket again failed: ${it.message}") }
            }
        }
    }

    @Synchronized
    private fun bind() {
        socketFile.absoluteFile.parentFile?.mkdirs()

        // A socket file left by the previous run (a crash, a container restart) would make bind fail.
        Files.deleteIfExists(socketFile.toPath())

        val server = openUnix()

        server.bind(unixAddress(socketFile))

        // Owner only inside the container as well; the host side's 0700 directory is the real guard.
        runCatching {
            socketFile.setReadable(false, false)
            socketFile.setWritable(false, false)
            socketFile.setReadable(true, true)
            socketFile.setWritable(true, true)
        }

        val old = channel

        channel = server
        runCatching { old?.close() }

        acceptor = Thread({ acceptLoop(server) }, "pano-control-accept").apply {
            isDaemon = true
            start()
        }

        logger.info("Control socket listening on ${socketFile.path}.")
    }

    fun stop() {
        running.set(false)

        watcher?.interrupt()
        runCatching { channel?.close() }

        events.closeAll()

        workers.shutdownNow()
        workers.awaitTermination(2, TimeUnit.SECONDS)

        runCatching { Files.deleteIfExists(socketFile.toPath()) }
    }

    private fun acceptLoop(server: ServerSocketChannel) {
        // A server replaced by [bind] (its file was gone) ends its loop once it is closed.
        while (running.get() && server.isOpen) {
            val client = try {
                server.accept()
            } catch (exception: Exception) {
                if (running.get() && server.isOpen) {
                    logger.warn("Control socket accept failed: ${exception.message}")
                }

                continue
            }

            workers.execute { serve(client) }
        }
    }

    private fun serve(client: SocketChannel) {
        client.use {
            val input = BufferedInputStream(Channels.newInputStream(client))
            val output = Channels.newOutputStream(client)

            val request = try {
                readRequest(input)
            } catch (exception: IllegalArgumentException) {
                write(output, ControlResponse.error(400, "BAD_REQUEST", exception.message ?: "Unreadable request."))

                return
            } ?: return

            if (request.method == "GET" && request.path == EVENTS_PATH) {
                streamEvents(output)

                return
            }

            val response = try {
                routes.handle(request.method, request.path, request.body)
            } catch (exception: ControlException) {
                ControlResponse.error(exception.status, exception.code, exception.message ?: exception.code)
            } catch (exception: Exception) {
                logger.warn("Control request ${request.method} ${request.path} failed: ${exception.message}")

                ControlResponse.error(500, "INTERNAL", exception.message ?: exception.toString())
            }

            runCatching { write(output, response) }
        }
    }

    private fun streamEvents(output: OutputStream) {
        val head = "HTTP/1.1 200 OK\r\nContent-Type: application/x-ndjson\r\nTransfer-Encoding: chunked\r\n" +
            "Connection: close\r\n\r\n"

        output.write(head.toByteArray(Charsets.US_ASCII))
        output.flush()

        val subscription = events.subscribe()

        try {
            while (running.get()) {
                val event = subscription.next(KEEPALIVE_MILLIS)
                val line = (event?.encode() ?: "{\"type\":\"ping\"}") + "\n"
                val bytes = line.toByteArray(Charsets.UTF_8)

                output.write("${Integer.toHexString(bytes.size)}\r\n".toByteArray(Charsets.US_ASCII))
                output.write(bytes)
                output.write("\r\n".toByteArray(Charsets.US_ASCII))
                output.flush()
            }
        } catch (_: Exception) {
            // The agent went away; nothing to tell anybody.
        } finally {
            subscription.close()
        }
    }

    internal data class Request(val method: String, val path: String, val body: JsonObject?)

    companion object {
        const val EVENTS_PATH = "/v1/events"

        const val MAX_BODY = 4 * 1024 * 1024
        private const val MAX_HEADER_LINE = 8192
        private const val MAX_HEADERS = 64
        private const val KEEPALIVE_MILLIS = 15_000L
        const val SOCKET_WATCH_MILLIS = 15_000L

        /**
         * Unix sockets need JDK 16+; the node is compiled for 11 (ordinary nodes still run there), so
         * the two JDK 16 entry points are looked up at run time. The -mc image runs on 21.
         */
        internal fun openUnix(): ServerSocketChannel {
            val unix = StandardProtocolFamily.valueOf("UNIX")

            return ServerSocketChannel::class.java.getMethod("open", ProtocolFamily::class.java)
                .invoke(null, unix) as ServerSocketChannel
        }

        internal fun openUnixClient(): SocketChannel {
            val unix = StandardProtocolFamily.valueOf("UNIX")

            return SocketChannel::class.java.getMethod("open", ProtocolFamily::class.java)
                .invoke(null, unix) as SocketChannel
        }

        internal fun unixAddress(file: File): SocketAddress =
            Class.forName("java.net.UnixDomainSocketAddress")
                .getMethod("of", java.nio.file.Path::class.java)
                .invoke(null, file.toPath()) as SocketAddress

        internal fun readRequest(input: InputStream): Request? {
            val requestLine = readLine(input) ?: return null
            val parts = requestLine.split(' ')

            require(parts.size == 3 && parts[2].startsWith("HTTP/1.")) { "Not an HTTP/1.x request line." }

            var length = 0
            var headers = 0

            while (true) {
                val line = readLine(input) ?: throw IllegalArgumentException("The headers ended early.")

                if (line.isEmpty()) {
                    break
                }

                require(++headers <= MAX_HEADERS) { "Too many headers." }

                val name = line.substringBefore(':').trim().lowercase()
                val value = line.substringAfter(':', "").trim()

                if (name == "content-length") {
                    length = value.toIntOrNull() ?: throw IllegalArgumentException("Bad Content-Length.")
                }

                require(name != "transfer-encoding") { "Send a Content-Length, not a chunked body." }
            }

            require(length in 0..MAX_BODY) { "The body is larger than $MAX_BODY bytes." }

            val body = if (length > 0) {
                val bytes = input.readNBytes(length)

                require(bytes.size == length) { "The body ended early." }

                try {
                    JsonObject(String(bytes, Charsets.UTF_8))
                } catch (_: Exception) {
                    throw IllegalArgumentException("The body is not a JSON object.")
                }
            } else {
                null
            }

            return Request(parts[0].uppercase(), parts[1].substringBefore('?'), body)
        }

        private fun readLine(input: InputStream): String? {
            val buffer = ByteArrayOutputStream()

            while (true) {
                val byte = input.read()

                if (byte == -1) {
                    return if (buffer.size() == 0) null else buffer.toString(Charsets.US_ASCII)
                }

                if (byte == '\n'.code) {
                    val text = buffer.toString(Charsets.US_ASCII)

                    return text.removeSuffix("\r")
                }

                buffer.write(byte)

                require(buffer.size() <= MAX_HEADER_LINE) { "A header line is too long." }
            }
        }

        internal fun write(output: OutputStream, response: ControlResponse) {
            val body = response.body.encode().toByteArray(Charsets.UTF_8)
            val head = "HTTP/1.1 ${response.status} ${reason(response.status)}\r\n" +
                "Content-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"

            output.write(head.toByteArray(Charsets.US_ASCII))
            output.write(body)
            output.flush()
        }

        private fun reason(status: Int) = when (status) {
            200 -> "OK"
            202 -> "Accepted"
            400 -> "Bad Request"
            404 -> "Not Found"
            409 -> "Conflict"
            422 -> "Unprocessable Entity"
            501 -> "Not Implemented"
            else -> "Status"
        }
    }
}

/** A refusal with a machine-readable [code], turned into `{error: {code, message}}`. */
class ControlException(val status: Int, val code: String, message: String) : RuntimeException(message)
