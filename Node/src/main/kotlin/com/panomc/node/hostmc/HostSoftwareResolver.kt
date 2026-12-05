package com.panomc.node.hostmc

import com.panomc.node.net.BuildSpec
import com.panomc.node.server.MinecraftJavaVersions
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Where the server software of a host-mc install comes from.
 *
 * On an ordinary node Pano resolves the download and the node only fetches it. A host-mc node gets
 * `NODE_TASK install {software, mcVersion, build?}` from the Portal agent with no URL, so it asks
 * the same upstreams Pano's `ServerSoftwareCatalog` asks, at the same hosts (no other address is
 * ever built), and turns the answer into what [com.panomc.node.task.InstallService] already runs.
 */
class HostSoftwareResolver(
    private val fetch: (String) -> String = ::httpGet
) {
    /** What an install needs: exactly one of [downloadUrl], [installerUrl], [buildSpec]. */
    data class Resolution(
        val software: String,
        val mcVersion: String,
        val build: String?,
        val downloadUrl: String? = null,
        val installerUrl: String? = null,
        val buildSpec: BuildSpec? = null,
        val sha1: String? = null,
        val javaMajor: Int? = null
    )

    fun resolve(software: String, mcVersion: String, build: String? = null): Resolution {
        if (!isSafeSegment(mcVersion) || (build != null && !isSafeSegment(build))) {
            throw ControlException(422, "INVALID_INPUT", "The version or build is not a usable value.")
        }

        return when (software.uppercase()) {
            VANILLA -> vanilla(mcVersion)
            PAPER -> paper(mcVersion, build)
            // Paper's multi-threaded fork, from the same PaperMC API; its game version picks the Java (owner 2026-12-05).
            FOLIA -> paperProject("folia", mcVersion, build).copy(javaMajor = MinecraftJavaVersions.minimumFor(mcVersion))
            // The proxies (owner 2026-12-05): [mcVersion] is the proxy's own version (Velocity `3.4.0-SNAPSHOT`, BungeeCord
            // a Jenkins build number or `latest`), not a game version, so the Java is fixed: both run on 21.
            VELOCITY -> paperProject("velocity", mcVersion, build).copy(javaMajor = PROXY_JAVA)
            BUNGEECORD -> bungeeCord(mcVersion)
            PURPUR -> purpur(mcVersion, build)
            FABRIC -> fabric(mcVersion, build)
            FORGE -> forge(mcVersion, build)
            NEOFORGE -> neoForge(mcVersion, build)
            SPIGOT -> Resolution(
                software = "spigot",
                mcVersion = mcVersion,
                build = null,
                buildSpec = BuildSpec(
                    tool = BuildSpec.BUILDTOOLS,
                    rev = mcVersion,
                    toolUrl = BUILDTOOLS_JAR,
                    javaMajor = MinecraftJavaVersions.minimumFor(mcVersion)
                )
            )
            else -> throw ControlException(422, "INVALID_INPUT", "Unknown software \"$software\".")
        }
    }

    private fun vanilla(version: String): Resolution {
        val manifest = json(MOJANG_VERSION_MANIFEST)
        val entry = manifest.getJsonArray("versions", JsonArray()).mapNotNull { it as? JsonObject }
            .firstOrNull { it.getString("id") == version }
            ?: throw notFound("Minecraft $version")

        val details = json(entry.getString("url").also { requireHost(it, MOJANG_HOSTS) })
        val server = details.getJsonObject("downloads")?.getJsonObject("server")
            ?: throw notFound("a server jar for Minecraft $version")
        val url = server.getString("url").also { requireHost(it, MOJANG_HOSTS) }

        return Resolution(
            software = "vanilla",
            mcVersion = version,
            build = null,
            downloadUrl = url,
            sha1 = server.getString("sha1"),
            javaMajor = details.getJsonObject("javaVersion")?.getInteger("majorVersion")
        )
    }

    private fun paper(version: String, build: String?): Resolution = paperProject("paper", version, build)

    /** A PaperMC "fill" project (`paper`, `folia`, `velocity`): the given build, else the newest stable one. */
    private fun paperProject(project: String, version: String, build: String?): Resolution {
        val builds = JsonArray(fetch("$PAPER_API_BASE/projects/$project/versions/$version/builds"))
            .mapNotNull { it as? JsonObject }

        val chosen = if (build != null) {
            builds.firstOrNull { it.getValue("id")?.toString() == build.removePrefix("$project#") }
                ?: throw notFound("$project build $build for $version")
        } else {
            builds.firstOrNull { it.getString("channel")?.uppercase() in STABLE_CHANNELS } ?: builds.firstOrNull()
                ?: throw notFound("a $project build for $version")
        }

        val download = chosen.getJsonObject("downloads")?.getJsonObject("server:default")
            ?: throw notFound("a $project download for $version")
        val url = download.getString("url").also { requireHost(it, PAPER_DOWNLOAD_HOSTS) }

        return Resolution(project, version, chosen.getValue("id")?.toString(), downloadUrl = url)
    }

    /**
     * BungeeCord from md-5's Jenkins (the same place Pano's catalog uses): `latest` = the last successful build, else a
     * build number. Its "version" is the build.
     */
    private fun bungeeCord(version: String): Resolution {
        val reference = if (version.equals(BUNGEECORD_LATEST, ignoreCase = true)) BUNGEECORD_LAST_SUCCESSFUL else version

        if (reference != BUNGEECORD_LAST_SUCCESSFUL && version.toIntOrNull() == null) {
            throw notFound("BungeeCord build $version")
        }

        return Resolution(
            "bungeecord",
            version,
            reference.takeIf { it != BUNGEECORD_LAST_SUCCESSFUL },
            downloadUrl = "$BUNGEECORD_CI_BASE/$reference/artifact/$BUNGEECORD_ARTIFACT_PATH",
            javaMajor = PROXY_JAVA
        )
    }

    private fun purpur(version: String, build: String?): Resolution {
        val chosen = build ?: json("$PURPUR_API_BASE/$version").getJsonObject("builds")?.getString("latest")
            ?: throw notFound("a Purpur build for $version")

        if (!isSafeSegment(chosen)) {
            throw notFound("a usable Purpur build for $version")
        }

        return Resolution("purpur", version, chosen, downloadUrl = "$PURPUR_API_BASE/$version/$chosen/download")
    }

    private fun fabric(version: String, build: String?): Resolution {
        val loader = build?.removePrefix("fabric-loader")?.trim()?.ifEmpty { null }
            ?: JsonArray(fetch("$FABRIC_META_BASE/versions/loader/$version"))
                .mapNotNull { (it as? JsonObject)?.getJsonObject("loader") }
                .let { loaders -> loaders.firstOrNull { it.getBoolean("stable", false) } ?: loaders.firstOrNull() }
                ?.getString("version")
            ?: throw notFound("a Fabric loader for $version")

        val installer = JsonArray(fetch("$FABRIC_META_BASE/versions/installer"))
            .mapNotNull { it as? JsonObject }
            .let { list -> list.firstOrNull { it.getBoolean("stable", false) } ?: list.firstOrNull() }
            ?.getString("version")
            ?: throw notFound("a Fabric installer")

        if (!isSafeSegment(loader) || !isSafeSegment(installer)) {
            throw notFound("a usable Fabric loader for $version")
        }

        return Resolution(
            "fabric",
            version,
            loader,
            downloadUrl = "$FABRIC_META_BASE/versions/loader/$version/$loader/$installer/server/jar"
        )
    }

    private fun forge(version: String, build: String?): Resolution {
        val chosen = build ?: json(FORGE_PROMOTIONS).getJsonObject("promos")?.let { promos ->
            promos.getString("$version-recommended") ?: promos.getString("$version-latest")
        } ?: throw notFound("a Forge build for $version")

        if (!isSafeSegment(chosen)) {
            throw notFound("a usable Forge build for $version")
        }

        return Resolution(
            "forge",
            version,
            chosen,
            installerUrl = "$FORGE_MAVEN/net/minecraftforge/forge/$version-$chosen/forge-$version-$chosen-installer.jar"
        )
    }

    private fun neoForge(version: String, build: String?): Resolution {
        val chosen = build ?: run {
            var newest: String? = null

            json(NEOFORGE_VERSIONS).getJsonArray("versions", JsonArray()).mapNotNull { it as? String }.forEach { candidate ->
                if (neoForgeGameVersion(candidate) != version) {
                    return@forEach
                }

                // Later in the list is newer; a beta never replaces a finished build.
                if (newest == null || !candidate.contains('-') || newest!!.contains('-')) {
                    newest = candidate
                }
            }

            newest
        } ?: throw notFound("a NeoForge build for $version")

        if (!isSafeSegment(chosen)) {
            throw notFound("a usable NeoForge build for $version")
        }

        return Resolution(
            "neoforge",
            version,
            chosen,
            installerUrl = "$NEOFORGE_MAVEN/net/neoforged/neoforge/$chosen/neoforge-$chosen-installer.jar"
        )
    }

    private fun json(url: String): JsonObject = JsonObject(fetch(url))

    private fun notFound(what: String) = ControlException(422, "VERSION_NOT_FOUND", "Could not find $what upstream.")

    private fun requireHost(url: String?, hosts: Set<String>) {
        val uri = runCatching { URI(url ?: "") }.getOrNull()

        if (uri == null || !uri.scheme.equals("https", true) || uri.host?.lowercase() !in hosts) {
            throw ControlException(502, "UPSTREAM_REFUSED", "An upstream answered with a download from an unexpected host.")
        }
    }

    companion object {
        const val VANILLA = "VANILLA"
        const val PAPER = "PAPER"
        const val SPIGOT = "SPIGOT"
        const val PURPUR = "PURPUR"
        const val FORGE = "FORGE"
        const val NEOFORGE = "NEOFORGE"
        const val FABRIC = "FABRIC"
        const val BEDROCK = "BEDROCK"
        const val MODPACK = "MODPACK"
        const val FOLIA = "FOLIA"
        const val VELOCITY = "VELOCITY"
        const val BUNGEECORD = "BUNGEECORD"

        /** The proxies: no world, no game version; the PROXY-protocol / Geyser steps skip them. */
        val PROXIES = setOf(VELOCITY, BUNGEECORD)

        /** The Java the proxies run on (Velocity 3.4+ needs 21; BungeeCord runs on anything from 8). */
        const val PROXY_JAVA = 21

        const val BUNGEECORD_CI_BASE = "https://ci.md-5.net/job/BungeeCord"
        const val BUNGEECORD_ARTIFACT_PATH = "bootstrap/target/BungeeCord.jar"
        const val BUNGEECORD_LATEST = "latest"
        const val BUNGEECORD_LAST_SUCCESSFUL = "lastSuccessfulBuild"

        const val MOJANG_VERSION_MANIFEST = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"
        val MOJANG_HOSTS = setOf("piston-meta.mojang.com", "piston-data.mojang.com", "launcher.mojang.com", "launchermeta.mojang.com")
        const val PAPER_API_BASE = "https://fill.papermc.io/v3"
        val PAPER_DOWNLOAD_HOSTS = setOf("fill-data.papermc.io", "fill.papermc.io", "api.papermc.io")
        const val PURPUR_API_BASE = "https://api.purpurmc.org/v2/purpur"
        const val FABRIC_META_BASE = "https://meta.fabricmc.net/v2"
        const val FORGE_PROMOTIONS = "https://files.minecraftforge.net/net/minecraftforge/forge/promotions_slim.json"
        const val FORGE_MAVEN = "https://maven.minecraftforge.net"
        const val NEOFORGE_VERSIONS = "https://maven.neoforged.net/api/maven/versions/releases/net/neoforged/neoforge"
        const val NEOFORGE_MAVEN = "https://maven.neoforged.net/releases"
        const val BUILDTOOLS_JAR =
            "https://hub.spigotmc.org/jenkins/job/BuildTools/lastSuccessfulBuild/artifact/target/BuildTools.jar"

        private val STABLE_CHANNELS = setOf("STABLE", "RECOMMENDED")
        private val SAFE_SEGMENT = Regex("^[A-Za-z0-9._+-]{1,128}$")

        fun isSafeSegment(value: String?): Boolean =
            value != null && SAFE_SEGMENT.matches(value) && !value.all { it == '.' }

        /** Same reading as Pano's catalog: `21.1.255` → 1.21.1, `20.0.x` → 1.20, `26.1.2.114` → 26.1.2. */
        fun neoForgeGameVersion(build: String): String? {
            val numbers = build.substringBefore('-').split('.').map { it.toIntOrNull() ?: return null }

            return when {
                numbers.size == 3 && numbers[0] in 20..25 ->
                    if (numbers[1] == 0) "1.${numbers[0]}" else "1.${numbers[0]}.${numbers[1]}"

                numbers.size == 4 && numbers[0] >= 26 ->
                    if (numbers[2] == 0) "${numbers[0]}.${numbers[1]}" else "${numbers[0]}.${numbers[1]}.${numbers[2]}"

                else -> null
            }
        }

        private val client: HttpClient by lazy {
            HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(15)).build()
        }

        fun httpGet(url: String): String {
            val response = client.send(
                HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).header("User-Agent", "pano-node").GET().build(),
                HttpResponse.BodyHandlers.ofString()
            )

            if (response.statusCode() !in 200..299) {
                throw ControlException(502, "UPSTREAM_ERROR", "$url answered HTTP ${response.statusCode()}.")
            }

            return response.body()
        }
    }
}
