package com.panomc.node.hostmc

import io.vertx.core.json.JsonObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * What a host-mc node tells the agent without being asked: console lines, server state, task
 * frames, schedule triggers. Each `GET /v1/events` stream is one [Subscription].
 *
 * A subscriber that does not read is dropped from, not waited on: its queue is bounded and the
 * oldest events go first, so a stuck agent never blocks the server's console.
 */
class HostEvents(private val capacity: Int = 4096) {
    private val subscriptions = ConcurrentHashMap.newKeySet<Subscription>()

    fun publish(type: String, payload: JsonObject = JsonObject()) {
        val event = payload.copy().put("type", type).put("at", System.currentTimeMillis())

        subscriptions.forEach { it.offer(event) }
    }

    fun subscribe(): Subscription = Subscription().also { subscriptions.add(it) }

    fun closeAll() {
        subscriptions.forEach { it.close() }
    }

    val subscriberCount: Int get() = subscriptions.size

    inner class Subscription : AutoCloseable {
        private val queue = LinkedBlockingQueue<JsonObject>(capacity)

        @Volatile
        var dropped = 0L
            private set

        internal fun offer(event: JsonObject) {
            while (!queue.offer(event)) {
                queue.poll()
                dropped++
            }
        }

        /** The next event, or null when nothing came within [timeoutMillis]. */
        fun next(timeoutMillis: Long): JsonObject? = queue.poll(timeoutMillis, TimeUnit.MILLISECONDS)

        override fun close() {
            subscriptions.remove(this)
        }
    }
}
