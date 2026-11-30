package com.panomc.platform.config

import com.google.gson.GsonBuilder
import com.google.gson.annotations.SerializedName
import com.panomc.platform.Main.Companion.IS_DEV
import com.panomc.platform.api.config.ConfigComment
import com.panomc.platform.api.config.ConfigSection
import com.panomc.platform.Main.Companion.STAGE
import com.panomc.platform.ReleaseStage
import com.panomc.platform.ui.FrontendMode
import com.panomc.platform.util.KeyGeneratorUtil
import com.panomc.platform.util.UpdatePeriod
import com.panomc.platform.util.UpdateSource
import com.panomc.platform.util.UsageMode
import com.panomc.platform.util.deserializer.UpdatePeriodDeserializer
import com.panomc.platform.util.deserializer.UpdateSourceDeserializer
import com.panomc.platform.util.deserializer.UsageModeDeserializer
import io.vertx.core.json.JsonObject
import java.net.URI
import java.util.*

data class PanoConfig(
    @ConfigComment("Configuration version used for migrations (DO NOT manually change).")
    @SerializedName("config-version") var version: Int,

    @ConfigComment("Enable or disable development mode (default: false).")
    @SerializedName("development-mode") var developmentMode: Boolean = false,

    @ConfigComment("Interface language code, e.g. \"en-US\" or \"tr\" (languages can be added in the panel).")
    var locale: String = "en-US",

    @ConfigComment("Allow users to choose their own language from available locales (default: true).")
    @SerializedName("allow-user-locale-selection") var allowUserLocaleSelection: Boolean = true,

    @ConfigComment("Website display name.")
    @SerializedName("website-name") var websiteName: String = "",

    @ConfigComment("Short description of the website (used in metadata).")
    @SerializedName("website-description") var websiteDescription: String = "",

    @ConfigComment("Public URL of your website. Required for emails, cookies and other platform features.")
    @SerializedName("website-url") var websiteUrl: String = "",

    @ConfigComment("If true, requests to non-canonical hosts are redirected to website-url.")
    @SerializedName("website-url-redirect") var websiteUrlRedirect: Boolean = true,

    @ConfigComment(
        "How this installation is used:",
        "  WEBSITE — website only (today's classic Pano).",
        "  SERVERS — Minecraft server management only; public theme pages (except sign-in) redirect to /panel.",
        "  BOTH    — website + server management (default).",
        "Change it in Panel → Settings → Platform → Preferences."
    )
    // Nullable for the same reason as mc-server-connection / telemetry below: a hand-edited or
    // partially merged config.conf missing this key deserialises to null through Gson's Unsafe
    // path. Read it through effectiveUsageMode.
    @SerializedName("usage-mode") var usageMode: UsageMode? = UsageMode.BOTH,

    @ConfigComment("Registration agreement shown to users (supports HTML).")
    @SerializedName("register-agreement") var registerAgreement: String = "",

    @ConfigComment("Support email used for notifications and password resets.")
    @SerializedName("support-email") var supportEmail: String = "",

    @ConfigComment("Minecraft server IP shown to players; they can copy it to connect.")
    @SerializedName("server-ip-address") var serverIpAddress: String = "play.ipadress.com",

    @ConfigComment("Minecraft server game version shown in the theme (e.g. \"1.8.x\").")
    @SerializedName("server-game-version") var serverGameVersion: String = "1.8.x",

    @ConfigComment("SEO keywords for the website.")
    var keywords: List<String> = emptyList(),

    @ConfigSection("Setup Progress (Internal)")
    @ConfigComment(
        "Tracks installation progress. Always stop Pano before editing.",
        "Only modify if instructed by support; improper edits may break the installation."
    )
    var setup: SetupConfig = SetupConfig(),

    @ConfigSection("Database")
    @ConfigComment("Warning: changing type or prefix after installation is not supported and requires a reinstall.")
    var database: DatabaseConfig = DatabaseConfig(),

    @ConfigSection("Pano Account (managed by Pano — do not edit manually)")
    @ConfigComment(
        "Required for Marketplace features (updates, store installs).",
        "Manage linking in Panel → Settings → Platform."
    )
    @SerializedName("pano-account") var panoAccount: PanoAccountConfig = PanoAccountConfig(),

    @ConfigComment("Active theme ID; falls back to \"vanilla-theme\" if invalid. Change via Panel → View → Themes.")
    @SerializedName("current-theme") var currentTheme: String = "vanilla-theme",

    @ConfigSection("Front-end")
    @ConfigComment(
        "Who serves the website's pages at / (usage-mode = SERVERS still wins and serves none):",
        "  THEME      — a theme run by Pano: current-theme above (default).",
        "  CUSTOM_APP — an app uploaded in the panel, run by Pano: custom-app = its folder id under custom-apps/.",
        "  EXTERNAL   — Pano proxies the pages to upstream-url, e.g. \"http://127.0.0.1:4000\".",
        "  NONE       — no pages: / goes to the panel (or site-url), everything else is a 404.",
        "  site-url       — where visitors are, when that is not website-url. Empty = website-url.",
        "  descriptor-url — EXTERNAL / NONE: the front-end descriptor (default <upstream-url>/.well-known/pano-frontend.json).",
        "  dev-url        — THEME + development-mode only: a theme dev server, e.g. \"http://localhost:3000\". While it",
        "                   is set Pano does not start the theme and proxies / to it.",
        "Change it in Panel → Appearance → Front-end. A broken value can be fixed here: set mode = \"THEME\".",
    )
    // Nullable for the same reason as the blocks below: a config.conf whose version is already 39 but
    // which is missing this block still deserialises the field to null. Read it through effectiveFrontend.
    @SerializedName("frontend") var frontend: FrontendConfig? = FrontendConfig(),

    // Demo installs only (started with --demo), so it has no migration: an install without the block
    // deserialises it to null and the feature is off. Read it through effectiveDemoThemes.
    @ConfigComment(
        "Theme previews for a public demo (only used when Pano runs with --demo):",
        "  enabled           - true serves /theme/<id>: it remembers the theme in a cookie and the site",
        "                      is shown with that theme to that visitor; /theme/exit goes back.",
        "  themes            - the installed theme ids that can be previewed.",
        "  max-running       - how many preview themes may run at once; the least recently used stops.",
        "  idle-stop-minutes - a preview theme nobody used for this long is stopped."
    )
    @SerializedName("demo-themes") var demoThemes: DemoThemesConfig? = null,

    @ConfigSection("Email (SMTP)")
    @ConfigComment(
        "Optional during setup; configurable later via Panel → Settings → Platform.",
        "Without SMTP, password recovery and verification emails will not work."
    )
    var email: EmailConfig = EmailConfig(),

    @ConfigSection("Server")
    @ConfigComment("Network bindings and TLS. For complex setups a reverse proxy (Nginx, Apache, Cloudflare) also works.")
    var server: ServerConfig = ServerConfig(),

    @ConfigComment("Launches the setup wizard, panel and theme engine at startup.")
    @SerializedName("init-ui") var initUi: Boolean = true,

    @ConfigComment("Auto-generated Base64 authentication key — DO NOT modify manually.")
    @SerializedName("jwt-key") var jwtKey: String = generateJwtKey(),

    @ConfigComment("Update check frequency: ONCE_PER_DAY, ONCE_PER_WEEK or ONCE_PER_MONTH.")
    @SerializedName("update-period") var updatePeriod: UpdatePeriod = UpdatePeriod.ONCE_PER_DAY,

    @ConfigComment(
        "Update stream to follow:",
        "  ALPHA   — early access, high risk of bugs and breaking changes.",
        "  BETA    — pre-release, lower risk than alpha but may still have bugs.",
        "  RELEASE — most stable, less frequent updates.",
        "Note: \"stable\" maps to ReleaseStage.RELEASE in code."
    )
    @SerializedName("release-channel") var releaseChannel: ReleaseStage = STAGE,

    @ConfigComment(
        "Where Pano asks which Pano and Pano MC plugin release is the newest:",
        "  AUTO     — the Pano API (api.panomc.com) first, GitHub when it cannot answer (default).",
        "  PANO_API — the Pano API only.",
        "  GITHUB   — GitHub only (api.github.com allows 60 anonymous requests an hour per IP).",
        "Downloads always come from the GitHub release and are verified with its .sha256 file."
    )
    // Nullable for the same reason as the blocks below: a config.conf missing this key deserialises
    // to null through Gson's Unsafe path. Read it through effectiveUpdateSource.
    @SerializedName("update-source") var updateSource: UpdateSource? = UpdateSource.AUTO,

    @ConfigComment("Folder where user-uploaded files are stored.")
    @SerializedName("file-uploads-folder") var fileUploadsFolder: String = "file-uploads",

    @ConfigSection("File Paths (auto-managed — do not edit manually)")
    @ConfigComment(
        "Controlled by Panel → Settings → Website.",
        "Only \"faviconFile\" and \"websiteLogoFile\" are supported.",
        "Each entry has: path (relative file path) and hash (SHA-256 integrity check)."
    )
    @SerializedName("file-paths") var filePaths: FilePaths = FilePaths(),

    @ConfigSection("Pano Service URLs (managed automatically — DO NOT modify)")
    @ConfigComment("Changing these can break connectivity with the Pano ecosystem.")
    @SerializedName("pano-api-url") var panoApiUrl: String = PANO_API_URL_PRODUCTION,

    @SerializedName("pano-website-url") var panoWebsiteUrl: String = PANO_WEBSITE_URL_PRODUCTION,

    @ConfigComment("Enables the Pano MC plugin authentication endpoint. Disable for added security if unused.")
    @SerializedName("accept-plugin-auth") var acceptPluginAuth: Boolean = true,

    @ConfigComment("Max commands stored in terminal and GUI console history (0 to disable, default: 50).")
    @SerializedName("console-history-limit") var consoleHistoryLimit: Int = 50,

    @ConfigSection("Authentication")
    val auth: AuthConfig = AuthConfig(),

    @ConfigSection("Maintenance Mode")
    @ConfigComment(
        "Controlled by Panel → Settings → Platform → Maintenance Mode.",
        "Recovery: if you lock yourself out, set enabled = false here — the change is picked up",
        "within ~5 seconds without restarting Pano."
    )
    var maintenance: MaintenanceConfig = MaintenanceConfig(),

    @ConfigSection("Minecraft Server Connection")
    @ConfigComment("Application-level WebSocket heartbeat for connected Minecraft servers.")
    // Nullable despite ConfigMigration27To28 always writing this block: PanoConfig has no no-arg
    // constructor, so Gson allocates it via Unsafe, and a config.conf that has config-version = 28
    // (so the migration never runs) but is missing this block regardless -- hand-edited, partially
    // merged, or restored from a backup with the version bumped -- deserialises this field to null
    // at runtime no matter what the Kotlin type says. Callers must read it with a safe call and
    // fall back to the default, same as ServerManager does.
    @SerializedName("mc-server-connection") var mcServerConnection: McServerConnectionConfig? = McServerConnectionConfig(),

    @ConfigSection("Telemetry")
    @ConfigComment(
        "Pano sends usage data to panomc.com once a day so we can see which versions, themes and",
        "plugins are actually in use and spend our time on what people really run.",
        "Sent: an anonymous install id, the Pano version, stage and release channel, the runtime",
        "(Java version, operating system, architecture, CPU cores, max memory), your website URL",
        "and its domain, the active theme plus the installed plugin/theme inventory, and aggregate",
        "counts (users, posts, open tickets, Minecraft servers, online players).",
        "Never sent: usernames, e-mail addresses, IP addresses, passwords or any site content.",
        "Set enabled = false to opt out. Panel -> Settings writes this same key.",
        "Details: https://panomc.com/docs/platform/configuration/telemetry/"
    )
    // Nullable for the same reason as mc-server-connection above: a config.conf that already has
    // config-version = 29 (so ConfigMigration28To29 never runs) but is missing this block --
    // hand-edited, partially merged, or restored from a backup with the version bumped -- still
    // deserialises this field to null. Callers must read it with a safe call and default to
    // enabled, the same way TelemetryManager does.
    @SerializedName("telemetry") var telemetry: TelemetryConfig? = TelemetryConfig(),

    @ConfigSection("Local Node")
    @ConfigComment(
        "The pano-node daemon Pano runs on this same machine to install and supervise managed",
        "Minecraft servers. It is set up from Panel -> Servers -> Nodes; nothing here starts one",
        "on its own.",
        "  enabled        - false stops Pano from ever spawning or supervising a local node.",
        "  jar-path       - path to pano-node.jar. Empty means \"find it next to Pano, or unpack",
        "                   the one bundled in this Pano\".",
        "  stop-with-pano - true stops the daemon when Pano shuts down. The default is false so",
        "                   restarting Pano does not take every managed server down with it."
    )
    // Nullable for the same reason as the blocks above: a config.conf whose version is already 31
    // but which is missing this block still deserialises the field to null. Read it through
    // effectiveLocalNode.
    @SerializedName("local-node") var localNode: LocalNodeConfig? = LocalNodeConfig(),

    @ConfigSection("Managed Servers")
    @ConfigComment(
        "Settings for the Minecraft servers Pano installs and runs through a node.",
        "  plugin-jar-dir   - directory to take the pano-mc-plugin jars from instead of downloading",
        "                     them from GitHub. For plugin development: point it at a",
        "                     pano-mc-plugin checkout and the newest",
        "                     <module>/build/libs/pano-<platform>-*.jar is copied into every server",
        "                     Pano installs. Empty means \"use the newest published release\".",
        "  node-auto-update - true updates a node's pano-node daemon (and every Pano Agent) to the one",
        "                     this Pano serves as soon as it connects with an older one, at most once",
        "                     per node and version every 30 minutes, and never while it runs a task.",
        "                     Panel -> Settings -> Updates writes this same key. Default true.",
        "  accept-agent-links - false refuses every new Pano Agent link: the \"Link with the Pano",
        "                       Agent\" dialog mints no code, the codes already shown stop working and",
        "                       an agent that pairs with one is refused like a wrong code. Node",
        "                       pairing is unaffected. The dialog's switch writes this same key.",
        "                       Default true."
    )
    // Nullable for the same reason as the blocks above: a config.conf whose version is already 32
    // but which is missing this block still deserialises the field to null. Read it through
    // effectiveManagedServers.
    @SerializedName("managed-servers") var managedServers: ManagedServersConfig? = ManagedServersConfig(),

    @ConfigSection("Plugin Sources")
    @ConfigComment(
        "Where the panel searches for plugins and mods to install on a managed server.",
        "Modrinth and Hangar need no key and are always on.",
        "  curseforge-api-key - a CurseForge Eternal API key enables the CurseForge source.",
        "                       CurseForge requires every application to use its own key, so",
        "                       Pano cannot ship one: request one at",
        "                       https://console.curseforge.com and paste it here. Empty means",
        "                       the source is simply not offered."
    )
    // Nullable for the same reason as the blocks above: a config.conf whose version is already 33
    // but which is missing this block still deserialises the field to null. Read it through
    // effectivePluginSources.
    @SerializedName("plugin-sources") var pluginSources: PluginSourcesConfig? = PluginSourcesConfig(),

    @ConfigSection("Webhooks")
    @ConfigComment(
        "Webhooks send events (new user, new ticket, store orders, ...) to URLs you add in Panel -> Settings -> Webhooks.",
        "  allow-private-targets - true lets a webhook URL point at this machine or a private network",
        "                          (localhost, 10.x, 192.168.x). Link-local and cloud metadata addresses stay refused.",
        "                          Off by default, and always off on Pano Host."
    )
    // Nullable for the same reason as the blocks above: a config.conf whose version is already 40
    // but which is missing this block still deserialises the field to null. Read it through
    // effectiveWebhooks.
    @SerializedName("webhooks") var webhooks: WebhooksConfig? = WebhooksConfig(),
) {
    /** [webhooks] with the missing-block case resolved to the defaults. */
    val effectiveWebhooks: WebhooksConfig get() = webhooks ?: WebhooksConfig()

    /** [frontend] with the missing-block case resolved to the defaults. */
    val effectiveFrontend: FrontendConfig get() = frontend ?: FrontendConfig()

    /** [demoThemes] with the missing-block case resolved to the defaults (off). */
    val effectiveDemoThemes: DemoThemesConfig get() = demoThemes ?: DemoThemesConfig()

    /** [localNode] with the missing-block case resolved to the defaults. Always read it through this. */
    val effectiveLocalNode: LocalNodeConfig get() = localNode ?: LocalNodeConfig()

    /** [managedServers] with the missing-block case resolved to the defaults. */
    val effectiveManagedServers: ManagedServersConfig get() = managedServers ?: ManagedServersConfig()

    /** [pluginSources] with the missing-block case resolved to the defaults. */
    val effectivePluginSources: PluginSourcesConfig get() = pluginSources ?: PluginSourcesConfig()

    /**
     * [usageMode] with the null case (key missing from config.conf) resolved to the default.
     * Always read the usage mode through this, never the raw field.
     */
    val effectiveUsageMode: UsageMode get() = usageMode ?: UsageMode.BOTH

    /** [updateSource] with the missing-key case resolved to [UpdateSource.AUTO]. */
    val effectiveUpdateSource: UpdateSource get() = updateSource ?: UpdateSource.AUTO

    /**
     * JWT `iss` plugins expect when verifying license tokens. No extra config key: uses the
     * hostname of [panoWebsiteUrl] (scheme and port stripped, e.g. `https://dev.panomc.com` →
     * `dev.panomc.com`, `https://local.panomc.com:3003` → `local.panomc.com`). If the website URL
     * is missing or unparsable, falls back to [panoApiUrl] via [issuerHintFromLicenseApiHost]
     * (`api.panomc.com` → `panomc.com`, `api-dev.panomc.com` → `dev.panomc.com`, else the API host).
     */
    fun resolvedLicenseJwtIssuer(): String {
        hostnameFromHttpUrl(panoWebsiteUrl.trim())?.takeIf { it.isNotBlank() }?.let { return it }
        val apiHost = hostnameFromHttpUrl(panoApiUrl.trim())
        if (!apiHost.isNullOrBlank()) {
            val fromApi = issuerHintFromLicenseApiHost(apiHost)
            if (fromApi.isNotBlank()) return fromApi
        }
        return "panomc.com"
    }

    companion object {
        data class SetupConfig(
            @ConfigComment("0 = restart setup wizard, 5 = setup complete.")
            var step: Int = 0
        )

        data class DatabaseConfig(
            @ConfigComment("\"mariadb\" (MySQL/MariaDB) or \"portable\" (MariaDB downloaded and run by Pano itself).")
            var type: String = "mariadb",

            @ConfigComment("Database host, e.g. \"127.0.0.1:3306\".")
            var host: String = "",

            @ConfigComment("Database name.")
            var name: String = "",

            var username: String = "",

            @ConfigComment("Can be empty if your database has no password.")
            var password: String? = "",

            @ConfigComment("Table prefix (do not change after installation).")
            var prefix: String = "pano_"
        )

        data class PanoAccountConfig(
            var username: String = "",
            var email: String = "",

            @ConfigComment("Secure token for your Pano account.")
            @SerializedName("access-token") var accessToken: String = "",

            @ConfigComment("Pano account ID.")
            @SerializedName("platform-id") var platformId: String = "",

            var connect: PanoAccountConnectConfig? = null
        )

        data class PanoAccountConnectConfig(
            @SerializedName("public-key") var publicKey: String,
            @SerializedName("private-key") var privateKey: String,
            var state: String
        )

        data class EmailConfig(
            var enabled: Boolean = false,

            @ConfigComment(
                "How mail is sent: \"SMTP\" (the settings below) or \"PANO_MAIL\" (the Pano Mail of the",
                "panomc.com account this Pano is connected to; the SMTP settings are not used)."
            )
            var provider: String = "SMTP",

            @ConfigComment("Sender, e.g. \"Pano <no-reply@domain.com>\" — usually the same as username.")
            var sender: String = "",

            @ConfigComment("SMTP host, e.g. \"smtp.gmail.com\".")
            var hostname: String = "",

            var port: Int = 465,

            @ConfigComment("Username, e.g. \"no-reply@domain.com\".")
            var username: String = "",

            var password: String = "",

            var ssl: Boolean = true,

            @ConfigComment("\"DISABLED\", \"OPTIONAL\" or \"REQUIRED\".")
            var starttls: String = "",

            @ConfigComment("Optional, mostly \"PLAIN\".")
            var authMethods: String = "",

            @ConfigComment(
                "Pano Host only: true = this block follows the instance's Pano Host mail (rewritten on",
                "every boot). Saving other mail settings in Panel -> Settings sets it to false, so they stay."
            )
            @SerializedName("host-managed")
            var hostManaged: Boolean = true,

            @ConfigComment(
                "Pano Host only: the sender used with Pano Host mail instead of the instance's default",
                "(kept across boots). Empty = the default."
            )
            @SerializedName("host-sender")
            var hostSender: String? = null,

            @ConfigComment(
                "Pano Host only: the customer's own SMTP settings, kept while Pano Host mail is in use so",
                "switching back to them loses nothing."
            )
            var custom: CustomSmtpConfig? = null
        )

        /** A copy of the mail block's SMTP fields (Pano Host: the customer's own server). */
        data class CustomSmtpConfig(
            var sender: String = "",
            var hostname: String = "",
            var port: Int = 465,
            var username: String = "",
            var password: String = "",
            var ssl: Boolean = true,
            var starttls: String = "",
            var authMethods: String = ""
        )

        data class ServerConfig(
            @ConfigComment("\"0.0.0.0\" exposes the panel externally; \"127.0.0.1\" restricts to local only.")
            var host: String = "0.0.0.0",

            @ConfigComment("HTTP port (usually 80).")
            @SerializedName("http-port") var httpPort: Int = if (IS_DEV) 8088 else 80,

            @ConfigComment("HTTPS port (usually 443).")
            @SerializedName("https-port") var httpsPort: Int = if (IS_DEV) 8443 else 443,

            @ConfigComment(
                "TLS mode:",
                "  DISABLED     — no HTTPS server.",
                "  LETS_ENCRYPT — auto-obtains a certificate (requires website-url, http-port=80, https-port=443).",
                "  MANUAL       — use ssl-cert and ssl-key below."
            )
            @SerializedName("ssl-mode") var sslMode: SslMode = SslMode.DISABLED,

            @ConfigComment("If true, all HTTP traffic is redirected to HTTPS.")
            @SerializedName("redirect-https") var redirectHttps: Boolean = false,

            @ConfigComment("Raw certificate content (only when ssl-mode = MANUAL).")
            @SerializedName("ssl-cert") var sslCert: String? = null,

            @ConfigComment("Raw private key content (only when ssl-mode = MANUAL).")
            @SerializedName("ssl-key") var sslKey: String? = null,

            @ConfigComment(
                "Max memory (MB) for EACH spawned UI runtime (setup-ui, panel-ui, active theme).",
                "Pano restarts a UI process that exceeds this (they are stateless renderers).",
                "Set 0 to disable the limit. Total RAM ≈ JVM (-Xmx…) + this × running UIs."
            )
            @SerializedName("ui-max-memory-mb") var uiMaxMemoryMb: Int = 200,

            @ConfigComment(
                "Reverse proxies allowed to declare the real client IP via X-Forwarded-For.",
                "The header is honoured ONLY when the connecting socket peer is listed here (single",
                "addresses or CIDR ranges) or is a loopback / private-network address (a local nginx",
                "or Docker proxy, see trust-private-proxies); otherwise the socket peer address itself is",
                "the client IP.",
                "List a public proxy here so its hop is skipped; behind Cloudflare add the word \"cloudflare\"",
                "(its published ranges). Without it every visitor looks like the Cloudflare edge address.",
                "Maintenance mode trusts only the addresses listed here.",
                "Example: [\"127.0.0.1\", \"::1\", \"cloudflare\", \"203.0.113.0/24\"]"
            )
            @SerializedName("trusted-proxies") var trustedProxies: List<String> = emptyList(),

            @ConfigComment(
                "true (default): loopback and private-network peers (a local nginx, a Docker bridge) may",
                "declare the client IP without being listed in trusted-proxies.",
                "false: forwarded IP headers are believed only from the peers listed in trusted-proxies.",
                "Set false when a NAT, a container port forward or a TCP proxy that does not rewrite the",
                "headers sits in front of Pano: there visitors could otherwise send any X-Forwarded-For."
            )
            // Nullable: a config.conf written before this key existed has no value for it, and a missing
            // value must keep today's behaviour (trusted). Read it as `!= false`.
            @SerializedName("trust-private-proxies") var trustPrivateProxies: Boolean? = true
        )

        data class AuthConfig(
            @ConfigComment("Require email verification before allowing login.")
            @SerializedName("require-email-verification") var requireEmailVerification: Boolean = true,

            @ConfigComment("Password hashing algorithm.")
            @SerializedName("password-hash-algorithm") var passwordHashAlgorithm: String = "ARGON2ID",
        )

        data class MaintenanceConfig(
            @ConfigComment(
                "Master switch. When enabled, normal visitors get the maintenance page instead of",
                "the theme and every public API endpoint returns 503. Users holding the bypass",
                "permission are unaffected. Panel, setup and the Minecraft plugin API keep working."
            )
            var enabled: Boolean = false,

            @ConfigComment(
                "Permission node required to bypass maintenance mode.",
                "Empty = the panel access permission (pano.panel.access.panel).",
                "You may set your own node instead, e.g. \"admins.test\". Wildcards are NOT allowed",
                "here: the node is matched as a literal target, so \"admins.*\" would only match",
                "users that literally hold \"admins.*\" (or \"*\")."
            )
            @SerializedName("bypass-permission-node") var bypassPermissionNode: String = "",

            @ConfigComment("Show a \"Log in\" button on the maintenance page.")
            @SerializedName("show-login-button") var showLoginButton: Boolean = true,

            @ConfigComment(
                "Path that serves the maintenance login form, e.g. \"/staff-entrance\".",
                "Empty = /login. Only honoured while show-login-button is false: hiding the",
                "button hides the button, it does not move the form."
            )
            @SerializedName("custom-login-url") var customLoginUrl: String = "",

            @ConfigComment("Show the website logo at the top of the maintenance page.")
            @SerializedName("show-site-logo") var showSiteLogo: Boolean = true,

            @ConfigComment("Maintenance page title (also the browser tab title). Empty = built-in default.")
            var title: String = "",

            @ConfigComment(
                "Maintenance page body (HTML, edited with the rich-text editor in the panel).",
                "Source of truth: maintenance/page.hbs is re-rendered from this on every save,",
                "so hand-edits to that file are overwritten the next time the panel saves."
            )
            @SerializedName("message-html") var messageHtml: String = "",

            @ConfigComment("Extra CSS injected into the maintenance page <style> block.")
            @SerializedName("custom-css") var customCss: String = "",

            @ConfigComment(
                "Wrong-password attempts from one IP before that IP is permanently banned from the",
                "maintenance login. 0 disables IP banning. Loopback addresses are never banned.",
                "Not exposed in the panel — this key is the only place to change it."
            )
            @SerializedName("max-login-attempts") var maxLoginAttempts: Int = 3,

            @ConfigComment(
                "True once the whole maintenance page has been written from the panel's full-page",
                "editor. maintenance/page.hbs then becomes the source of truth: Pano stops composing",
                "it from the fields above and stops replacing it when an update ships a new default",
                "design. Set back to false (or press \"Reset to default\" in the panel) to hand the",
                "page back to Pano."
            )
            @SerializedName("custom-page") var customPage: Boolean = false,
        )

        data class McServerConnectionConfig(
            @ConfigComment("Seconds between heartbeat pings sent to each connected Minecraft server.")
            @SerializedName("heartbeat-interval-seconds") var heartbeatIntervalSeconds: Int = DEFAULT_HEARTBEAT_INTERVAL_SECONDS,

            @ConfigComment("Seconds without a pong before a Minecraft server connection is considered dead.")
            @SerializedName("heartbeat-timeout-seconds") var heartbeatTimeoutSeconds: Int = DEFAULT_HEARTBEAT_TIMEOUT_SECONDS,
        ) {
            companion object {
                // Single source of truth for the heartbeat defaults, shared with ServerManager's
                // resolveHeartbeatSettings() fallback so a nonsense (or missing, see
                // PanoConfig.mcServerConnection) config value and the hardcoded default it falls
                // back to can never drift apart. Mirrors the client-side
                // PanoConfig.DEFAULT_HEARTBEAT_INTERVAL_SECONDS/DEFAULT_HEARTBEAT_TIMEOUT_SECONDS
                // in pano-mc-plugin.
                const val DEFAULT_HEARTBEAT_INTERVAL_SECONDS = 25
                const val DEFAULT_HEARTBEAT_TIMEOUT_SECONDS = 75
            }
        }

        data class LocalNodeConfig(
            @ConfigComment("Set to false to stop Pano from spawning or supervising a local node.")
            @SerializedName("enabled") var enabled: Boolean = true,

            @ConfigComment("Explicit path to pano-node.jar. Leave empty to let Pano find or download it.")
            @SerializedName("jar-path") var jarPath: String? = null,

            @ConfigComment("Java 11+ home (or java binary) the node runs on. Leave empty to use the Java Pano runs on.")
            @SerializedName("java-path") var javaPath: String? = null,

            @ConfigComment("Stop the local node when Pano stops. False keeps managed servers running.")
            @SerializedName("stop-with-pano") var stopWithPano: Boolean = false
        )

        data class ManagedServersConfig(
            @ConfigComment("Directory holding locally built pano-mc-plugin jars. Empty downloads them instead.")
            @SerializedName("plugin-jar-dir") var pluginJarDir: String? = null,
            @ConfigComment("Update every node (and Pano Agent) to the daemon this Pano serves when it connects.")
            @SerializedName("node-auto-update") var nodeAutoUpdate: Boolean = true,
            @ConfigComment("Accept new Pano Agent links. False mints no agent code and refuses the ones in use.")
            @SerializedName("accept-agent-links") var acceptAgentLinks: Boolean = true
        )

        data class FrontendConfig(
            @SerializedName("mode") var mode: String = "THEME",

            @SerializedName("custom-app") var customApp: String = "",

            @SerializedName("upstream-url") var upstreamUrl: String = "",

            @SerializedName("site-url") var siteUrl: String = "",

            @SerializedName("descriptor-url") var descriptorUrl: String = "",

            @SerializedName("dev-url") var devUrl: String = ""
        ) {
            /** [mode] as an enum; a hand-edited or unknown value counts as THEME. */
            val parsedMode: FrontendMode get() = FrontendMode.parse(mode)
        }

        data class DemoThemesConfig(
            @SerializedName("enabled") var enabled: Boolean = false,
            @SerializedName("themes") var themes: List<String>? = emptyList(),
            @SerializedName("max-running") var maxRunning: Int = 5,
            @SerializedName("idle-stop-minutes") var idleStopMinutes: Int = 30
        )

        data class WebhooksConfig(
            @SerializedName("allow-private-targets") var allowPrivateTargets: Boolean = false
        )

        data class PluginSourcesConfig(
            @ConfigComment("CurseForge Eternal API key. Empty leaves the CurseForge source disabled.")
            @SerializedName("curseforge-api-key") var curseForgeApiKey: String? = null
        )

        data class TelemetryConfig(
            @ConfigComment("Set to false to stop sending usage data. No other key is needed to opt out.")
            @SerializedName("enabled") var enabled: Boolean = true
        )

        enum class SslMode {
            DISABLED,
            LETS_ENCRYPT,
            MANUAL
        }

        data class FilePaths(
            var websiteLogoFile: FileInfo? = null,
            var faviconFile: FileInfo? = null
        )

        data class FileInfo(
            val path: String,
            val hash: String
        )

        private fun generateJwtKey(): String {
            val key = KeyGeneratorUtil.generateJWTKey()

            return String(Base64.getEncoder().encode(key.toByteArray()))
        }

        const val PANO_API_URL_PRODUCTION = "https://api.panomc.com"
        const val PANO_API_URL_DEVELOPMENT = "https://api-dev.panomc.com"
        const val PANO_WEBSITE_URL_PRODUCTION = "https://panomc.com"
        const val PANO_WEBSITE_URL_DEVELOPMENT = "https://dev.panomc.com"

        private val gson = GsonBuilder()
            .registerTypeAdapter(UpdatePeriod::class.java, UpdatePeriodDeserializer())
            .registerTypeAdapter(UsageMode::class.java, UsageModeDeserializer())
            .registerTypeAdapter(UpdateSource::class.java, UpdateSourceDeserializer())
            .create()

        fun from(jsonObject: JsonObject) = gson.fromJson(jsonObject.encode(), PanoConfig::class.java)
    }

    override fun toString(): String = gson.toJson(this)
}

private fun hostnameFromHttpUrl(raw: String): String? {
    if (raw.isEmpty()) return null
    return try {
        val normalized = if (raw.contains("://")) raw else "https://$raw"
        URI(normalized).host?.takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }
}

/**
 * Maps the license API host to the usual site `iss` for panomc deployments; otherwise returns the API host.
 */
private fun issuerHintFromLicenseApiHost(apiHost: String): String {
    Regex("^api\\.(.+)$").matchEntire(apiHost)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
        return it
    }
    Regex("^api-([^.]+)\\.(.+)$").matchEntire(apiHost)?.let { m ->
        val label = m.groupValues[1].trim()
        val rest = m.groupValues[2].trim()
        if (label.isNotEmpty() && rest.isNotEmpty()) return "$label.$rest"
    }
    return apiHost.trim()
}
