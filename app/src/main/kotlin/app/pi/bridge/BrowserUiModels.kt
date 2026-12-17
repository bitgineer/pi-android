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
