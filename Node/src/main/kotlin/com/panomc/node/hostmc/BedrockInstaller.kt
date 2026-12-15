package com.panomc.node.hostmc

import com.panomc.node.files.ZipTool
import com.panomc.node.host.HostPlatform
import com.panomc.node.server.ServerSpec
import com.panomc.node.task.TaskSink
import com.panomc.node.util.Downloader
import com.panomc.node.util.SafeDelete
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import java.io.File
import java.net.URI

/**
 * Bedrock Dedicated Server, the one software that is not a jar: Mojang's Linux zip, unpacked into
 * the server directory and started as `./bedrock_server` (see `ServerProcess.buildCommand`).
 *
 * x86-64 only: Mojang ships no arm64 build, and the control plane places Bedrock servers on
 * `amd64` Portals only; a node on anything else refuses with `BEDROCK_ARCH_UNSUPPORTED`.
 *
 * An update keeps what the owner made: `worlds/`, `server.properties`, `allowlist.json`,
 * `permissions.json` are never overwritten by the zip's defaults.
 */
class BedrockInstaller(
    private val backend: HostMcBackend,
    private val reporter: TaskSink,
    private val registerServer: (File, ServerSpec) -> Unit,
    private val serverName: () -> String,
    private val fetch: (String) -> String = HostSoftwareResolver::httpGet,
    private val download: (String, File) -> Unit = { url, file -> Downloader.download(url, file) { } },
    private val arch: () -> String = { HostPlatform.arch }
) : HostInstall.Native {
    override fun install(taskId: String, request: HostInstall.Request) {
        if (arch() != "x64") {
            throw ControlException(422, "BEDROCK_ARCH_UNSUPPORTED", "Bedrock Dedicated runs only on x86-64 hosts.")
        }

        if (backend.isRunning()) {
            backend.power("STOP")
            waitStopped()
        }

        val url = resolve(request.mcVersion)
        val directory = backend.serverDirectory
        val archive = File(directory.parentFile, ".bedrock-${HostMcConfig.SERVER_ID}.zip")
        val unpacked = File(directory.parentFile, ".bedrock-${HostMcConfig.SERVER_ID}")

        reporter.running(taskId, HostMcConfig.SERVER_ID, HostInstall.KIND, 10, "Downloading Bedrock Dedicated ${request.mcVersion}")

        try {
            download(url, archive)

            if (!ZipTool.isZip(archive)) {
                throw ControlException(502, "UPSTREAM_ERROR", "What Mojang served is not a zip.")
            }

            reporter.running(taskId, HostMcConfig.SERVER_ID, HostInstall.KIND, 60, "Unpacking")

            SafeDelete.tree(unpacked)
            unpacked.mkdirs()
            ZipTool.extract(unpacked, archive, unpacked)

            directory.mkdirs()

            unpacked.walkTopDown().filter { it.isFile }.forEach { file ->
                val relative = file.relativeTo(unpacked).invariantSeparatorsPath
                val target = File(directory, relative)

                if (target.exists() && KEPT.any { relative == it || relative.startsWith("$it/") }) {
                    return@forEach
                }

                target.parentFile?.mkdirs()
                file.copyTo(target, overwrite = true)
            }
        } finally {
            archive.delete()
            SafeDelete.tree(unpacked)
        }

        val binary = File(directory, BINARY)

        if (!binary.isFile) {
            throw ControlException(502, "UPSTREAM_ERROR", "The Bedrock zip carried no $BINARY.")
        }

        binary.setExecutable(true, false)

        registerServer(
            directory,
            ServerSpec(
                uuid = HostMcConfig.SERVER_ID,
                name = request.motd ?: serverName(),
                software = SOFTWARE,
                version = request.mcVersion,
                port = PORT,
                jar = BINARY,
                crashRestart = true
            )
        )
    }

    /** The zip for [version]; `latest` asks Mojang's download API which one that is. */
    fun resolve(version: String): String {
        if (!version.equals("latest", ignoreCase = true)) {
            return "https://www.minecraft.net/bedrockdedicatedserver/bin-linux/bedrock-server-$version.zip"
        }

        val links = JsonObject(fetch(LINKS_API)).getJsonObject("result")?.getJsonArray("links") ?: JsonArray()
        val url = links.mapNotNull { it as? JsonObject }
            .firstOrNull { it.getString("downloadType") == "serverBedrockLinux" }
            ?.getString("downloadUrl")
            ?: throw ControlException(502, "UPSTREAM_ERROR", "Mojang's download API listed no Linux Bedrock server.")

        val host = runCatching { URI(url).host?.lowercase() }.getOrNull()

        if (host == null || !(host == "minecraft.net" || host.endsWith(".minecraft.net"))) {
            throw ControlException(502, "UPSTREAM_REFUSED", "Mojang's download API pointed somewhere else.")
        }

        return url
    }

    private fun waitStopped() {
        val deadline = System.currentTimeMillis() + STOP_WAIT_MILLIS

        while (backend.isRunning() || backend.state() == "STOPPING") {
            if (System.currentTimeMillis() > deadline) {
                backend.power("KILL")

                return
            }

            Thread.sleep(250)
        }
    }

    companion object {
        const val SOFTWARE = "bedrock"
        const val BINARY = "bedrock_server"
        const val PORT = 19132
        const val LINKS_API = "https://net-secondary.web.minecraft-services.net/api/v1.0/download/links"

        private const val STOP_WAIT_MILLIS = 60_000L

        val KEPT = listOf("worlds", "server.properties", "allowlist.json", "permissions.json")
    }
}
