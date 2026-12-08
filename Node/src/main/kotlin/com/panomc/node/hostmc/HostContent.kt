package com.panomc.node.hostmc

import com.panomc.node.files.ZipTool
import com.panomc.node.net.InstallPluginMessage
import com.panomc.node.task.ModpackIndex
import com.panomc.node.task.PluginInstallService
import com.panomc.node.task.TaskSink
import com.panomc.node.util.Downloader
import com.panomc.node.util.PathSafety
import com.panomc.node.util.SafeDelete
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import java.io.File
import java.net.URI

/**
 * Modpacks and single plugins / mods on a host-mc node (`modpack.install`, `content.install`,
 * `content.remove`, `content.list`).
 *
 * Every URL here was resolved by the control plane (Modrinth / Hangar checked, CurseForge turned
 * into plain files with its API key, which pano-node never sees): this class only downloads, with
 * the checksum it was given, into paths checked against the server directory.
 *
 * A modpack is: the loader it needs (installed like any software, worlds kept), `mods/` replaced by
 * the pack's files, the pack's `overrides/` + `server-overrides/` on top, then the usual install
 * steps (PROXY-protocol mod, Geyser off). A `.mrpack` can be given whole (`mrpack {url, sha1}`): its
 * `modrinth.index.json` then supplies the files, loader and version.
 */
class HostContent(
    private val backend: HostMcBackend,
    private val install: HostInstall,
    private val reporter: TaskSink,
    private val stateDir: File,
    /** `PluginInstallService.install`, which reports under the inner task id it is given. */
    private val installPlugin: (InstallPluginMessage) -> Unit,
    private val terminal: (String) -> JsonObject?,
    private val download: (String, File, String?) -> Unit = { url, file, sha1 -> Downloader.download(url, file, sha1 = sha1) { } }
) {
    private val contentFile get() = File(stateDir, "content.json")
    private val modpackFile get() = File(stateDir, "modpack.json")

    fun register(controller: HostMcController) {
        controller.registerOp("modpack.install") { taskId, params -> installModpack(taskId, params) }
        controller.registerOp("content.install") { taskId, params -> installContent(taskId, params) }
        controller.registerOp("content.remove") { taskId, params -> removeContent(taskId, params) }
        controller.register("content.list") { params -> list(kind(params)) }
        controller.register("modpack.get") { readObject(modpackFile) }
    }

    fun installModpack(taskId: String, params: JsonObject) {
        val kind = HostMcController.kindOf("modpack.install")
        val directory = backend.serverDirectory
        val work = File(directory.parentFile, ".modpack-${HostMcConfig.SERVER_ID}")

        SafeDelete.tree(work)

        try {
            val pack = readPack(taskId, params, work)

            if (pack.files.size > ModpackIndex.MAX_FILES) {
                throw HostMcController.invalid("files", "more than ${ModpackIndex.MAX_FILES} files")
            }

            val request = HostInstall.Request(
                loaderSoftware(pack.loader), pack.mcVersion, pack.loaderVersion, false, true, params.getBoolean("behindProxy", false)
            )

            install.installServer(taskId, request)

            reporter.running(taskId, HostMcConfig.SERVER_ID, kind, 60, "Downloading ${pack.files.size} pack files")

            // The previous pack's (or the previous loader's) mods go: what the pack lists is the set.
            SafeDelete.tree(File(directory, "mods"))

            pack.files.forEachIndexed { index, file ->
                val target = PathSafety.resolveRelative(directory, file.path)

                requireHttps(file.url, "files[$index].url")
                target.parentFile?.mkdirs()

                reporter.running(taskId, HostMcConfig.SERVER_ID, kind, 60 + index * 30 / pack.files.size.coerceAtLeast(1), file.path)

                download(file.url, target, file.sha1)
            }

            reporter.running(taskId, HostMcConfig.SERVER_ID, kind, 92, "Applying the pack's configs")

            pack.overrides?.let { applyOverrides(it, directory) }

            val result = JsonObject()
                .put("loader", request.software)
                .put("mcVersion", pack.mcVersion)
                .put("files", pack.files.size)

            install.runSteps(taskId, request, result)

            val modpack = JsonObject()
                .put("source", params.getString("source"))
                .put("projectId", params.getString("projectId"))
                .put("versionId", params.getString("versionId"))
                .put("name", params.getString("name") ?: pack.name)
                .put("loader", request.software)
                .put("mcVersion", pack.mcVersion)

            stateDir.mkdirs()
            modpackFile.writeText(modpack.encodePrettily())
            contentFile.delete()

            reporter.done(taskId, HostMcConfig.SERVER_ID, kind, "Installed the modpack", result.put("modpack", modpack))
        } finally {
            SafeDelete.tree(work)
        }
    }

    /** One file of a pack, already resolved. */
    data class PackFile(val path: String, val url: String, val sha1: String?)

    data class Pack(
        val name: String?,
        val loader: String?,
        val loaderVersion: String?,
        val mcVersion: String,
        val files: List<PackFile>,
        /** Unpacked directory holding `overrides/` and / or `server-overrides/`. */
        val overrides: File?
    )

    private fun readPack(taskId: String, params: JsonObject, work: File): Pack {
        val kind = HostMcController.kindOf("modpack.install")
        val mrpack = params.getJsonObject("mrpack")

        if (mrpack != null) {
            val url = mrpack.getString("url") ?: throw HostMcController.invalid("mrpack.url", "required")

            requireHttps(url, "mrpack.url")
            reporter.running(taskId, HostMcConfig.SERVER_ID, kind, 2, "Downloading the modpack")

            val unpacked = unpack(url, mrpack.getString("sha1"), work)
            val index = ModpackIndex.parse(File(unpacked, "modrinth.index.json").takeIf { it.isFile }?.readText())
                ?: throw ControlException(422, "NOT_A_MODPACK", "This archive carries no readable modrinth.index.json.")

            return Pack(
                name = index.name,
                loader = index.loader,
                loaderVersion = index.loaderVersion,
                mcVersion = index.minecraftVersion ?: throw ControlException(422, "NOT_A_MODPACK", "The pack names no Minecraft version."),
                files = index.files.map { entry ->
                    PackFile(entry.path, entry.downloads.firstOrNull { it.startsWith("https://") }
                        ?: throw ControlException(422, "NOT_A_MODPACK", "${entry.path} has no https download."), entry.sha1)
                },
                overrides = unpacked
            )
        }

        val files = (params.getJsonArray("files") ?: JsonArray()).mapIndexed { index, value ->
            val file = value as? JsonObject ?: throw HostMcController.invalid("files[$index]", "an object")

            PackFile(
                path = file.getString("path")?.takeIf { it.isNotBlank() } ?: throw HostMcController.invalid("files[$index].path", "required"),
                url = file.getString("url") ?: throw HostMcController.invalid("files[$index].url", "required"),
                sha1 = file.getString("sha1")
            )
        }

        val overrides = params.getJsonObject("overrides")?.let { overrides ->
            val url = overrides.getString("url") ?: throw HostMcController.invalid("overrides.url", "required")

            requireHttps(url, "overrides.url")
            reporter.running(taskId, HostMcConfig.SERVER_ID, kind, 2, "Downloading the pack's configs")

            unpack(url, overrides.getString("sha1"), work)
        }

        val loaderField = params.getString("loader") ?: throw HostMcController.invalid("loader", "required")

        return Pack(
            name = params.getString("name"),
            // `fabric-loader 0.16.10` (the control plane's mcBuild form) or just `fabric` + loaderVersion.
            loader = loaderField.substringBefore(' '),
            loaderVersion = params.getString("loaderVersion") ?: loaderField.substringAfter(' ', "").ifBlank { null },
            mcVersion = params.getString("mcVersion")?.takeIf { HostSoftwareResolver.isSafeSegment(it) }
                ?: throw HostMcController.invalid("mcVersion", "required"),
            files = files,
            overrides = overrides
        )
    }

    private fun unpack(url: String, sha1: String?, work: File): File {
        val archive = File(work, "pack.zip")
        val unpacked = File(work, "pack")

        work.mkdirs()
        download(url, archive, sha1)

        if (!ZipTool.isZip(archive)) {
            throw ControlException(422, "NOT_A_MODPACK", "What was downloaded is not a zip.")
        }

        unpacked.mkdirs()
        ZipTool.extract(unpacked, archive, unpacked)
        archive.delete()

        return unpacked
    }

    private fun applyOverrides(unpacked: File, directory: File) {
        OVERRIDE_DIRS.map { File(unpacked, it) }.filter { it.isDirectory }.forEach { source ->
            source.walkTopDown().filter { it.isFile }.forEach { file ->
                val target = PathSafety.resolveRelative(directory, file.relativeTo(source).invariantSeparatorsPath)

                target.parentFile?.mkdirs()
                file.copyTo(target, overwrite = true)
            }
        }
    }

    fun installContent(taskId: String, params: JsonObject) {
        val kind = kind(params)
        val fileName = params.getString("fileName")?.takeIf { PluginInstallService.isJarName(it) }
            ?: throw HostMcController.invalid("fileName", "a .jar file name")
        val url = params.getString("url") ?: throw HostMcController.invalid("url", "required")
        val source = params.getString("source")?.uppercase()?.takeIf { it in SOURCES }
            ?: throw HostMcController.invalid("source", "one of ${SOURCES.joinToString("|")}")

        requireHttps(url, "url")

        val sha256 = params.getString("sha256")?.lowercase()?.also { if (!SHA256.matches(it)) throw HostMcController.invalid("sha256", "64 hex digits") }

        // A GitHub release asset (BungeeGuard for a proxy network, owner decision K2): only a release download, pinned by SHA-256.
        if (source == "GITHUB") {
            if (!GITHUB_RELEASE.matches(url)) throw HostMcController.invalid("url", "a GitHub release download")
            if (sha256 == null) throw HostMcController.invalid("sha256", "required for GITHUB")
        }

        requireJavaServer()

        val inner = "$taskId:content"

        installPlugin(
            InstallPluginMessage(
                serverUuid = HostMcConfig.SERVER_ID,
                taskId = inner,
                downloadUrl = url,
                filename = fileName,
                targetDir = dirOf(kind),
                sha1 = params.getString("sha1"),
                sha256 = sha256,
                replaceFilename = params.getString("replaceFileName")?.takeIf { PluginInstallService.isJarName(it) }
            )
        )

        val end = terminal(inner)

        if (end?.getString("status") != "DONE") {
            throw ControlException(500, "INSTALL_FAILED", end?.getString("error") ?: "The download did not finish.")
        }

        val metadata = readObject(contentFile)

        metadata.put(
            "$kind/$fileName",
            JsonObject()
                .put("source", source)
                .put("projectId", params.getString("projectId"))
                .put("versionId", params.getString("versionId"))
        )

        stateDir.mkdirs()
        contentFile.writeText(metadata.encodePrettily())

        reporter.done(taskId, HostMcConfig.SERVER_ID, HostMcController.kindOf("content.install"), "Installed $fileName",
            JsonObject().put("fileName", fileName).put("restartRequired", backend.isRunning()))
    }

    fun removeContent(taskId: String, params: JsonObject) {
        val kind = kind(params)
        val fileName = params.getString("fileName")?.takeIf { PluginInstallService.isJarName(it) }
            ?: throw HostMcController.invalid("fileName", "a .jar file name")
        val directory = File(backend.serverDirectory, dirOf(kind))

        val removed = listOf(File(directory, fileName), File(directory, "$fileName$DISABLED_SUFFIX"))
            .filter { it.isFile }
            .map { it.delete() }
            .any { it }

        if (!removed) {
            throw ControlException(404, "NOT_FOUND", "No $kind $fileName.")
        }

        val metadata = readObject(contentFile)

        if (metadata.remove("$kind/$fileName") != null) {
            contentFile.writeText(metadata.encodePrettily())
        }

        reporter.done(taskId, HostMcConfig.SERVER_ID, HostMcController.kindOf("content.remove"), "Removed $fileName",
            JsonObject().put("fileName", fileName).put("restartRequired", backend.isRunning()))
    }

    fun list(kind: String): JsonArray {
        val metadata = readObject(contentFile)
        val directory = File(backend.serverDirectory, dirOf(kind))

        return JsonArray(
            directory.listFiles().orEmpty()
                .filter { it.isFile && (it.name.endsWith(".jar") || it.name.endsWith(".jar$DISABLED_SUFFIX")) }
                .sortedBy { it.name.lowercase() }
                .map { file ->
                    val name = file.name.removeSuffix(DISABLED_SUFFIX)

                    JsonObject()
                        .put("fileName", name)
                        .put("size", file.length())
                        .put("enabled", !file.name.endsWith(DISABLED_SUFFIX))
                        .put("source", metadata.getJsonObject("$kind/$name"))
                }
        )
    }

    private fun kind(params: JsonObject): String =
        params.getString("kind")?.lowercase()?.takeIf { it == "plugin" || it == "mod" }
            ?: throw HostMcController.invalid("kind", "plugin or mod")

    private fun dirOf(kind: String) = if (kind == "plugin") "plugins" else "mods"

    private fun requireJavaServer() {
        if (!backend.installed()) {
            throw ControlException(409, "NOT_INSTALLED", "No server is installed yet.")
        }

        if (backend.software().equals("bedrock", ignoreCase = true)) {
            throw ControlException(422, "UNSUPPORTED", "Bedrock Dedicated takes no plugins or mods.")
        }
    }

    private fun requireHttps(url: String, field: String) {
        val uri = runCatching { URI(url) }.getOrNull()

        if (uri == null || !uri.scheme.equals("https", true) || uri.host.isNullOrBlank()) {
            throw HostMcController.invalid(field, "an https URL is required")
        }
    }

    private fun readObject(file: File): JsonObject = try {
        if (file.isFile) JsonObject(file.readText()) else JsonObject()
    } catch (_: Exception) {
        JsonObject()
    }

    companion object {
        val SOURCES = setOf("MODRINTH", "HANGAR", "CURSEFORGE", "GITHUB")

        private val SHA256 = Regex("^[0-9a-f]{64}$")

        /** `https://github.com/<owner>/<repo>/releases/download/<tag>/<file>.jar`. */
        private val GITHUB_RELEASE = Regex("""^https://github\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+/releases/download/[A-Za-z0-9_.+-]+/[A-Za-z0-9_.+-]+\.jar$""")

        private val OVERRIDE_DIRS = listOf("overrides", "server-overrides")
        private const val DISABLED_SUFFIX = ".disabled"

        /** `fabric-loader` / `forge` / `neoforge` (Modrinth's keys, or the control plane's) as install software. */
        fun loaderSoftware(loader: String?): String = when (loader?.lowercase()) {
            "fabric", "fabric-loader" -> HostSoftwareResolver.FABRIC
            "forge" -> HostSoftwareResolver.FORGE
            "neoforge" -> HostSoftwareResolver.NEOFORGE
            null -> throw ControlException(422, "INVALID_INPUT", "loader: required")
            else -> throw ControlException(422, "UNSUPPORTED_LOADER", "loader: $loader is not supported")
        }
    }
}
