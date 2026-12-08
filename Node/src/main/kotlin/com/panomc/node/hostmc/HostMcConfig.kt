package com.panomc.node.hostmc

import java.io.File

/**
 * How a pano-node inside a Pano Host Minecraft container is set up (`PANO_NODE_RUNTIME=host-mc`).
 *
 * The container runs this daemon and exactly one server it supervises (`/data/servers/main`). The
 * Portal agent outside drives it over [controlSocket]; a Pano is linked later, if ever (`NODE_PAIR`),
 * so a host-mc node starts and serves its socket without being paired.
 *
 * Read from the environment the agent sets (`agent-protocol.md` §5.3, `workload-model.md` §Runtime):
 * `PANO_NODE_SINGLE_SERVER`, `PANO_NODE_CONTROL_SOCKET`, `PANO_NODE_JAVA_DIR`, `PANO_NODE_HEAP_MB`, `PANO_NODE_JVM_ARGS`.
 */
data class HostMcConfig(
    /** Only the one server [SERVER_ID] may exist; an install for any other id is refused. */
    val singleServer: Boolean = true,
    /** The HTTP-over-unix-socket endpoint the agent talks to. */
    val controlSocket: File,
    /** Read-only shared JREs (`/opt/java/<major>`), searched like `<data>/java`. Null = none. */
    val javaDir: File? = null,
    /** The server JVM's fixed heap (`-Xms` = `-Xmx`), derived by the control plane. Null = node default. */
    val heapMb: Int? = null,
    /**
     * The customer's extra JVM arguments (`PANO_NODE_JVM_ARGS`, space separated, already checked by the control plane and the
     * agent). They are the server's `jvmArgs`: written into server.json on every boot and every install, so a changed value
     * (the agent recreates the container) and a software change both keep them; empty = none.
     */
    val jvmArgs: List<String> = emptyList(),
    /** Where host-mc keeps its own state (schedules, pending commands, pairing): `/data/node`. */
    val stateDir: File
) {
    companion object {
        const val RUNTIME = "HOST-MC"

        /** The id (and directory name under `servers/`) of the one server of a host-mc node. */
        const val SERVER_ID = "main"

        const val ENV_SINGLE_SERVER = "PANO_NODE_SINGLE_SERVER"
        const val ENV_CONTROL_SOCKET = "PANO_NODE_CONTROL_SOCKET"
        const val ENV_JAVA_DIR = "PANO_NODE_JAVA_DIR"
        const val ENV_HEAP_MB = "PANO_NODE_HEAP_MB"
        const val ENV_JVM_ARGS = "PANO_NODE_JVM_ARGS"

        const val DEFAULT_CONTROL_SOCKET = "/run/pano-node/control.sock"

        /** Below this a heap is a typo, not a server (the smallest tier gets 1664). */
        const val MIN_HEAP_MB = 256

        /** `PANO_NODE_JVM_ARGS` → arguments (whitespace separated, only options: launch still filters unsafe ones). */
        fun parseJvmArgs(raw: String?): List<String> =
            raw?.trim()?.split(Regex("\\s+"))?.filter { it.startsWith("-") }.orEmpty()

        fun fromEnv(env: (String) -> String?, dataDir: File): HostMcConfig {
            val singleServer = env(ENV_SINGLE_SERVER)?.trim()?.lowercase()?.let { value ->
                when (value) {
                    "true", "1", "yes", "on" -> true
                    "false", "0", "no", "off" -> false
                    else -> throw IllegalArgumentException("$ENV_SINGLE_SERVER must be true or false, not \"$value\".")
                }
            } ?: true

            val heapMb = env(ENV_HEAP_MB)?.trim()?.takeIf { it.isNotEmpty() }?.let { value ->
                val parsed = value.toIntOrNull()
                    ?: throw IllegalArgumentException("$ENV_HEAP_MB must be a number of megabytes, not \"$value\".")

                if (parsed < MIN_HEAP_MB) {
                    throw IllegalArgumentException("$ENV_HEAP_MB must be at least $MIN_HEAP_MB, not $parsed.")
                }

                parsed
            }

            return HostMcConfig(
                singleServer = singleServer,
                controlSocket = File(env(ENV_CONTROL_SOCKET)?.trim()?.ifEmpty { null } ?: DEFAULT_CONTROL_SOCKET),
                javaDir = env(ENV_JAVA_DIR)?.trim()?.ifEmpty { null }?.let { File(it) },
                heapMb = heapMb,
                jvmArgs = parseJvmArgs(env(ENV_JVM_ARGS)),
                stateDir = File(dataDir, "node")
            )
        }
    }
}
