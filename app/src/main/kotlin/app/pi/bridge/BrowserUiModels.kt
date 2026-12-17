package app.pi.bridge

import androidx.compose.runtime.Immutable
import java.net.URI
import java.net.URLEncoder

/**
 * Immutable UI snapshot of one active built-in browser tab/session.
 * Consumed solely by the decoupled [app.pi.ui.browser.AgentBrowserOverlay] and top-bar/menu entry.
 */
@Immutable
data class BrowserTabSummary(
    val id: String,
    val url: String,
    val title: String,
    val loading: Boolean = false,
    val progress: Int = 100,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val frozen: Boolean = false,
    val desktopMode: Boolean = true,
    val isolatedProfile: Boolean = false,
    val lastError: String? = null,
)

/**
 * Active human-in-the-loop prompt emitted when the AI calls `web_browser(action="request_user")`.
 */
@Immutable
data class BrowserUserRequest(
    val requestId: String,
    val sessionId: String,
    val reason: String,
    val createdAtMs: Long,
)

/**
 * Reactive state exposed by [HeadlessBrowserEngine] to the decoupled UI layer.
 * Zero coupling with Pi engine or `ChatScreen` transcript state.
 */
@Immutable
data class BrowserUiState(
    val sessions: List<BrowserTabSummary> = emptyList(),
    val activeSessionId: String? = null,
    val blankTabActive: Boolean = false,
    val overlayVisible: Boolean = false,
    val userTakeover: Boolean = false,
    val agentActionLabel: String? = null,
    val pendingUserRequest: BrowserUserRequest? = null,
) {
    val hasActiveSessions: Boolean get() = sessions.isNotEmpty()

    val activeTab: BrowserTabSummary?
        get() = if (blankTabActive) {
            null
        } else {
            activeSessionId?.let { id -> sessions.firstOrNull { it.id == id } }
                ?: sessions.lastOrNull()
        }
}

/**
 * Normalizes user input from the built-in browser URL bar into a navigable URL:
 *  - Preserves explicit `http://`, `https://`, `about:`, `data:` URLs.
 *  - Promotes bare hostnames (`github.com`, `docs.pi.dev/guide`) to `https://...` and
 *    local/LAN targets (`localhost:3000`, `127.0.0.1:8080`, `192.168.1.1`) to `http://...`.
 *  - Turns plain search terms into a clean Bing search URL (reachable globally without VPN).
 */
internal fun normalizeUserBrowserInput(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    val lower = trimmed.lowercase()
    if (
        lower.startsWith("https://") ||
        lower.startsWith("http://") ||
        lower.startsWith("about:") ||
        lower.startsWith("data:")
    ) {
        return trimmed
    }
    val hasWhitespace = trimmed.any { it.isWhitespace() }
    if (!hasWhitespace) {
        val hostPart = trimmed.substringBefore('/').substringBefore('?').substringBefore('#').lowercase()
        val isLocal = hostPart == "localhost" ||
            hostPart.startsWith("localhost:") ||
            hostPart.startsWith("127.") ||
            hostPart.startsWith("192.168.") ||
            hostPart.startsWith("10.") ||
            hostPart.startsWith("[::1]")
        if (isLocal) {
            return "http://$trimmed"
        }
        val bareHost = hostPart.substringBefore(':')
        val looksLikeDomain = bareHost.contains('.') &&
            !bareHost.startsWith('.') &&
            !bareHost.endsWith('.') &&
            bareHost.substringAfterLast('.').length >= 2 &&
            bareHost.all { it.isLetterOrDigit() || it == '.' || it == '-' }
        if (looksLikeDomain) {
            return "https://$trimmed"
        }
    }
    val encoded = URLEncoder.encode(trimmed, "UTF-8")
    return "https://www.bing.com/search?q=$encoded"
}

/**
 * Extracts a compact, readable host label for floating pills and tabs.
 */
internal fun extractBrowserDisplayHost(url: String?): String {
    val trimmed = url?.trim().orEmpty()
    if (trimmed.isEmpty() || trimmed == "about:blank") return ""
    val parsed = runCatching { URI(trimmed) }.getOrNull()
    val host = parsed?.host?.trim().orEmpty()
    if (host.equals(WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN, ignoreCase = true)) {
        return "local"
    }
    if (host.isNotEmpty()) {
        return host.removePrefix("www.")
    }
    return trimmed.take(32)
}

/**
 * Derives a clean Desktop Chrome User-Agent matching this device's real Chromium WebView
 * version so sites serve full desktop pages instead of mobile H5 views.
 */
internal fun buildDesktopBrowserUserAgent(defaultAndroidUa: String?): String {
    val chromeVer = defaultAndroidUa?.let {
        Regex("""Chrome/(\d+\.\d+\.\d+\.\d+)""").find(it)?.groupValues?.getOrNull(1)
    } ?: "131.0.0.0"
    return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chromeVer Safari/537.36"
}

/**
 * Derives a clean Mobile Chrome User-Agent from Android WebView's default UA by stripping
 * the `; wv` in-app WebView token and legacy `Version/x.y` marker so websites serve their
 * standard Mobile Chrome layout instead of crippled embedded-WebView banners.
 */
internal fun buildMobileBrowserUserAgent(defaultAndroidUa: String?): String? {
    val raw = defaultAndroidUa?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return raw
        .replace(Regex(""";\s*wv\)"""), ")")
        .replace(Regex("""\s+Version/\d+(?:\.\d+)*"""), "")
}

/**
 * Resolves the effective User-Agent string:
 * - blank / `"desktop"` -> Desktop Chrome UA
 * - `"mobile"` -> Clean Mobile Chrome UA (strips `; wv`)
 * - `"default"` -> `null` (keeps stock Android WebView UA)
 * - any other string -> exact custom UA
 */
internal fun resolveBrowserUserAgent(requested: String?, defaultAndroidUa: String?): String? {
    val trimmed = requested?.trim().orEmpty()
    return when {
        trimmed.isEmpty() || trimmed.equals("desktop", ignoreCase = true) ->
            buildDesktopBrowserUserAgent(defaultAndroidUa)
        trimmed.equals("mobile", ignoreCase = true) ->
            buildMobileBrowserUserAgent(defaultAndroidUa)
        trimmed.equals("default", ignoreCase = true) ->
            null
        else -> trimmed
    }
}

/**
 * Upgrades well-known mobile subdomains whose desktop counterparts preserve URL paths cleanly
 * when the user explicitly toggles Mobile -> Desktop view. Leaves unknown domains intact so
 * toggling never causes spurious 404s.
 */
internal fun normalizeBrowserUrlForViewMode(rawUrl: String, toDesktop: Boolean): String {
    if (!toDesktop) return rawUrl
    val trimmed = rawUrl.trim()
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed
    val scheme = uri.scheme?.lowercase() ?: return trimmed
    if (scheme != "http" && scheme != "https") return trimmed
    val host = uri.host?.lowercase() ?: return trimmed
    val nextHost = when {
        host == "m.youtube.com" -> "www.youtube.com"
        host == "m.bilibili.com" -> "www.bilibili.com"
        host == "m.zhihu.com" -> "www.zhihu.com"
        host == "m.baidu.com" -> "www.baidu.com"
        host.endsWith(".m.wikipedia.org") -> host.replace(".m.wikipedia.org", ".wikipedia.org")
        else -> null
    } ?: return trimmed
    return runCatching {
        URI(
            uri.scheme,
            uri.rawUserInfo,
            nextHost,
            uri.port,
            uri.rawPath,
            uri.rawQuery,
            uri.rawFragment,
        ).toASCIIString()
    }.getOrDefault(trimmed)
}
