package com.panomc.platform.ui

import com.panomc.platform.AppConstants
import com.panomc.platform.UIManager
import com.panomc.platform.config.ConfigManager
import io.vertx.core.Handler
import io.vertx.core.http.Cookie
import io.vertx.core.http.CookieSameSite
import io.vertx.core.http.HttpServerRequest
import io.vertx.ext.web.Router
import io.vertx.ext.web.RoutingContext
import io.vertx.httpproxy.BodyTransformers
import io.vertx.httpproxy.MediaType
import io.vertx.httpproxy.ProxyInterceptor
import io.vertx.kotlin.coroutines.dispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.Logger
import org.springframework.beans.factory.config.ConfigurableBeanFactory
import org.springframework.context.annotation.Lazy
import org.springframework.context.annotation.Scope
import org.springframework.stereotype.Component
import java.util.concurrent.ConcurrentHashMap

/**
 * Theme previews on a public demo (Pano started with `--demo`, `demo-themes.enabled = true`).
 *
 * `GET /theme/<id>` starts that theme next to the active one, remembers it in the [COOKIE_NAME]
 * cookie and redirects to `/`. From then on that visitor's page requests are proxied to the preview
 * theme, and the APIs that answer per theme (site info: theme settings, home page) read the same
 * cookie, which a theme's server-side fetches forward. Visitors without the cookie see the active
 * theme as before. `/theme/exit` drops the cookie.
 *
 * At most `max-running` preview themes run at once: starting another stops the least recently used
 * one, and a theme nobody used for `idle-stop-minutes` is stopped. Premium themes are licensed like
 * any start (the demo's panomc.com account must own them) and their license is renewed here.
 */
@Lazy
@Component
@Scope(value = ConfigurableBeanFactory.SCOPE_SINGLETON)
class DemoThemeManager(
    private val uiManager: UIManager,
    private val configManager: ConfigManager,
    private val vertx: io.vertx.core.Vertx,
    private val logger: Logger
) {
    private class Preview(val port: Int, val handler: Handler<RoutingContext>) {
        @Volatile
        var lastUsed: Long = System.currentTimeMillis()
    }

    private val previews = ConcurrentHashMap<String, Preview>()
    private val startLock = Mutex()

    @Volatile
    private var timerId: Long? = null

    val enabled: Boolean get() = uiManager.demoThemesEnabled()

    /** The installed themes that can be previewed: the configured ids, minus the active theme. */
    fun previewableThemes(): List<String> {
        val installed = uiManager.installedThemeList.map { it.id }.toSet()

        return configManager.config.effectiveDemoThemes.themes.orEmpty()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it in installed && it != uiManager.activeTheme }
            .distinct()
    }

    /** The preview theme [request] asked for with the cookie, null when none or not previewable. */
    fun requestedTheme(request: HttpServerRequest): String? {
        if (!enabled) return null

        val id = request.getCookie(COOKIE_NAME)?.value?.trim().orEmpty()

        return id.takeIf { it.isNotEmpty() && it in previewableThemes() }
    }

    /** The theme whose per-theme data an API call of [context] should see: the preview theme, else the active one. */
    fun themeFor(context: RoutingContext): String = requestedTheme(context.request()) ?: uiManager.activeTheme

    fun register(router: Router) {
        if (!enabled) return

        router.get("/theme/:themeId").order(3).handler(::handleSwitch)

        // Order 3: after the maintenance and usage-mode gates (2), before the panel (4) and the site (5) proxies.
        router.route("/*").order(3).handler(::handlePage)

        if (timerId == null) {
            timerId = vertx.setPeriodic(TICK_MS) {
                CoroutineScope(vertx.dispatcher()).launch { tick() }
            }
        }

        logger.info("Demo theme previews are on for: {}", previewableThemes().joinToString().ifEmpty { "(no installed theme)" })
    }

    private fun handleSwitch(context: RoutingContext) {
        val id = context.pathParam("themeId")?.trim().orEmpty()

        if (id == EXIT_ID || id == uiManager.activeTheme) {
            context.response().addCookie(cookie("").setMaxAge(0))
            redirectHome(context)

            return
        }

        if (id !in previewableThemes()) {
            context.next()

            return
        }

        context.request().pause()

        CoroutineScope(vertx.dispatcher()).launch {
            try {
                ensureRunning(id)
                context.response().addCookie(cookie(id).setMaxAge(COOKIE_MAX_AGE_SECONDS))
                redirectHome(context)
            } catch (t: Throwable) {
                logger.warn("Demo theme '{}' could not be started: {}", id, t.message)
                context.response().addCookie(cookie("").setMaxAge(0))
                redirectHome(context)
            } finally {
                context.request().resume()
            }
        }
    }

    private fun handlePage(context: RoutingContext) {
        val path = context.normalizedPath()

        if (RESERVED_PREFIXES.any { path == it || path.startsWith("$it/") }) {
            context.next()

            return
        }

        val id = requestedTheme(context.request())

        if (id == null) {
            context.next()

            return
        }

        val running = previews[id]

        if (running != null && uiManager.runningPort(id) == running.port) {
            running.lastUsed = System.currentTimeMillis()
            running.handler.handle(context)

            return
        }

        context.request().pause()

        CoroutineScope(vertx.dispatcher()).launch {
            val preview = try {
                ensureRunning(id)
            } catch (t: Throwable) {
                logger.warn("Demo theme '{}' could not be started: {}", id, t.message)
                null
            }

            if (preview == null) {
                // Back to the active theme for this visitor instead of an error page.
                context.response().addCookie(cookie("").setMaxAge(0))
                context.next()
            } else {
                preview.handler.handle(context)
            }

            context.request().resume()
        }
    }

    private suspend fun ensureRunning(id: String): Preview = startLock.withLock {
        val existing = previews[id]

        if (existing != null && uiManager.runningPort(id) == existing.port) {
            existing.lastUsed = System.currentTimeMillis()

            return@withLock existing
        }

        previews.remove(id)

        val max = configManager.config.effectiveDemoThemes.maxRunning.takeIf { it > 0 } ?: DEFAULT_MAX_RUNNING

        while (previews.size >= max) {
            val oldest = previews.entries.minByOrNull { it.value.lastUsed } ?: break

            stop(oldest.key, "to make room for '$id'")
        }

        val port = uiManager.startPreviewTheme(id)
        val title = uiManager.installedThemeList.find { it.id == id }?.title ?: id
        val preview = Preview(port, uiManager.createPreviewProxyHandler(id, port, listOf(bannerInterceptor(title))))

        previews[id] = preview
        logger.info("Demo theme '{}' is running on port {} ({} of {} previews).", id, port, previews.size, max)

        preview
    }

    private fun stop(id: String, reason: String) {
        previews.remove(id)
        uiManager.stopUI(id)
        logger.info("Demo theme '{}' stopped {}.", id, reason)
    }

    private suspend fun tick() {
        val idleMinutes = configManager.config.effectiveDemoThemes.idleStopMinutes.takeIf { it > 0 } ?: DEFAULT_IDLE_MINUTES
        val idleBefore = System.currentTimeMillis() - idleMinutes * 60_000L

        startLock.withLock {
            previews.entries.filter { it.value.lastUsed < idleBefore }.forEach { stop(it.key, "after $idleMinutes idle minutes") }
        }

        for (id in previews.keys.toList()) {
            try {
                uiManager.refreshPreviewThemeLicense(id)
            } catch (t: Throwable) {
                logger.warn("License renewal of demo theme '{}' failed: {}", id, t.message)
            }
        }
    }

    private fun cookie(value: String): Cookie = Cookie.cookie(COOKIE_NAME, value)
        .setPath("/")
        .setHttpOnly(true)
        .setSameSite(CookieSameSite.LAX)

    private fun redirectHome(context: RoutingContext) {
        context.response()
            .setStatusCode(302)
            .putHeader("Location", "/")
            .putHeader("Cache-Control", "no-store")
            .end()
    }

    /**
     * Adds the "previewing <theme>" bar to the theme's HTML pages; it links to /theme/exit with a full page load
     * (a client-side navigation would fetch the preview theme's chunks after its cookie is gone).
     */
    private fun bannerInterceptor(title: String): ProxyInterceptor = ProxyInterceptor.builder()
        // The body is rewritten, so the upstream must not compress it.
        .filteringRequestHeaders(setOf("accept-encoding"))
        .transformingResponseBody(
            BodyTransformers.transform(MediaType.parse("text/html"), MediaType.parse("text/html"), MAX_HTML_BYTES) { buffer ->
                io.vertx.core.buffer.Buffer.buffer(injectBanner(buffer.toString(Charsets.UTF_8), title))
            }
        )
        .build()

    companion object {
        const val COOKIE_NAME = AppConstants.COOKIE_PREFIX + "demo_theme"
        const val EXIT_ID = "exit"

        private const val COOKIE_MAX_AGE_SECONDS = 24L * 60 * 60
        private const val TICK_MS = 60_000L

        // A theme page inlines its SSR data (several hundred KB); past this the proxy answers 500.
        private const val MAX_HTML_BYTES = 16L * 1024 * 1024
        private const val DEFAULT_MAX_RUNNING = 5
        private const val DEFAULT_IDLE_MINUTES = 30

        private val RESERVED_PREFIXES = listOf("/panel", "/api", "/_pano", "/theme")

        internal fun injectBanner(html: String, title: String): String {
            val index = html.lastIndexOf("</body>", ignoreCase = true)

            if (index < 0) return html

            return html.substring(0, index) + bannerHtml(title) + html.substring(index)
        }

        internal fun bannerHtml(title: String): String {
            val safeTitle = title
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")

            return """<div id="pano-demo-theme-bar" style="position:fixed;left:16px;bottom:16px;z-index:2147483647;""" +
                """display:flex;gap:12px;align-items:center;padding:8px 14px;border-radius:999px;""" +
                """background:rgba(17,17,17,.88);color:#fff;font:500 13px/1.4 system-ui,sans-serif;""" +
                """box-shadow:0 4px 16px rgba(0,0,0,.3)"><span>Theme preview: <b>$safeTitle</b></span>""" +
                """<a href="/theme/$EXIT_ID" data-sveltekit-reload rel="external" style="color:#9ecbff;text-decoration:none">Exit</a></div>"""
        }
    }
}
