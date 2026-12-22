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
 * Controls how the built-in browser presents itself during AI tool runs (2 modes):
 *  - [Background] (default): AI runs quietly in background; opens the draggable Floating window
 *    on Chat only when AI needs human help (`request_user`) or explicitly passes `headed=true`.
 *  - [Floating]: Whenever AI browses while you are on Chat, automatically opens the draggable,
 *    resizable Floating window so you can watch live without blocking Chat.
 *
 * Across both modes, AI never forces full-screen and never hijacks non-Chat screens
 * (Settings, Workbench, Terminal, Sessions). Users can expand to full-screen in one tap anytime.
 */
enum class BrowserDisplayMode(val id: String) {
    Background("background"),
    Floating("floating"),
    ;

    companion object {
        fun fromId(raw: String?, legacyDefaultHeaded: Boolean = false): BrowserDisplayMode =
            when (raw?.trim()?.lowercase()) {
                "floating", "always_show", "headed", "live" -> Floating
                "background", "auto", "headless", "quiet" -> Background
                else -> if (legacyDefaultHeaded) Floating else Background
            }
    }
}

/**
 * Presentation mode of the built-in browser overlay.
 * Switching between [Floating] and [FullScreen] moves the live WebView in-place with zero reload.
 */
enum class BrowserOverlayMode {
    Hidden,
    Floating,
    FullScreen,
}

/**
 * Pure visibility decision helper for AI-triggered browser presentation.
 * All AI-initiated headed opens reuse the draggable/resizable [BrowserOverlayMode.Floating] window
 * by default so Chat is never rudely hijacked by a forced full-screen takeover.
 */
internal fun resolveAutoBrowserOverlayMode(
    mode: BrowserDisplayMode,
    requestedHeaded: Boolean?,
    isUserRequest: Boolean,
    isChatForeground: Boolean,
): BrowserOverlayMode {
    if (!isChatForeground) return BrowserOverlayMode.Hidden
    if (isUserRequest) return BrowserOverlayMode.Floating
    return when (mode) {
        BrowserDisplayMode.Floating ->
            if (requestedHeaded == false) BrowserOverlayMode.Hidden else BrowserOverlayMode.Floating
        BrowserDisplayMode.Background ->
            if (requestedHeaded == true) BrowserOverlayMode.Floating else BrowserOverlayMode.Hidden
    }
}

/**
 * Normalizes an interactive element ref passed by AI (`"e5"`, `"@e5"`, `"[e5]"` -> `"e5"`).
 * Refs are 1-indexed (`e1`, `e2`, ...), so `"e0"` is rejected.
 */
internal fun normalizeBrowserRef(raw: String?): String? {
    val cleaned = raw?.trim().orEmpty()
        .removePrefix("[")
        .removeSuffix("]")
        .removePrefix("@")
        .trim()
        .lowercase()
    if (cleaned.isEmpty()) return null
    return cleaned.takeIf { Regex("""^e[1-9]\d*$""").matches(it) }
}

/**
 * Converts AI click coordinates into CSS viewport coordinates.
 * When [coordSpace] is `"image"` (pixel coordinates measured on the last screenshot), scales
 * accurately using the recorded screenshot-to-viewport dimensions so there is zero scaling drift.
 */
internal fun mapBrowserClickCoords(
    x: Double,
    y: Double,
    coordSpace: String?,
    lastImageWidth: Int,
    lastImageHeight: Int,
    viewportWidth: Int,
    viewportHeight: Int,
): Pair<Double, Double> {
    if (coordSpace?.trim()?.equals("image", ignoreCase = true) == true &&
        lastImageWidth > 0 && lastImageHeight > 0 &&
        viewportWidth > 0 && viewportHeight > 0
    ) {
        return (x * viewportWidth.toDouble() / lastImageWidth.toDouble()) to
            (y * viewportHeight.toDouble() / lastImageHeight.toDouble())
    }
    return x to y
}

/**
 * Normalizes `snapshot` scope parameter:
 *  - `"auto"` (default): automatically scopes to the topmost visible modal/dialog when open,
 *    otherwise scans the full page.
 *  - `"all"`: always scans the full document even when a modal/dialog is open.
 *  - `"viewport"`: restricts output to elements intersecting the current viewport.
 */
internal fun normalizeSnapshotScope(raw: String?, viewportOnly: Boolean): String {
    if (viewportOnly) return "viewport"
    return when (raw?.trim()?.lowercase()) {
        "all", "full", "page" -> "all"
        "viewport", "visible" -> "viewport"
        else -> "auto"
    }
}

/**
 * Decides whether `screenshot` on a currently headed tab should capture at the session's full
 * configured viewport (`session.width × session.height`, e.g. `1280×800`) via its hardware
 * [android.hardware.display.VirtualDisplay] (with a zero-flicker frozen frame in the floating
 * window) rather than copying the live on-screen floating rectangle via `PixelCopy`.
 *
 * - Never detaches while the user is actively interacting (`userTakeover` or `request_user`) so
 *   IME keyboards and focus are never disturbed.
 * - Always normalizes floating-window captures (or any size mismatch when AI is driving) so
 *   dragging/resizing the floating PiP window never shrinks or distorts AI screenshots.
 */
internal fun shouldUseOffscreenFullViewportCapture(
    isHeaded: Boolean,
    hasVirtualDisplay: Boolean,
    userTakeover: Boolean,
    hasPendingUserRequest: Boolean,
    overlayMode: BrowserOverlayMode,
    currentViewWidth: Int,
    currentViewHeight: Int,
    targetWidth: Int,
    targetHeight: Int,
): Boolean {
    if (!isHeaded || !hasVirtualDisplay) return false
    if (userTakeover || hasPendingUserRequest) return false
    if (overlayMode == BrowserOverlayMode.Floating) return true
    return currentViewWidth != targetWidth || currentViewHeight != targetHeight
}

/**
 * Result of diffing two compact browser snapshot trees.
 */
internal data class BrowserSnapshotDiff(
    val changed: Boolean,
    val addedCount: Int,
    val removedCount: Int,
    val diffText: String,
)

/**
 * Computes a clean, ref-shift-tolerant line diff between two compact ARIA snapshot trees.
 * Strips leading `e<N> ` ref prefixes only when matching unchanged nodes so inserting a single
 * banner or modal item does not cause false-positive churn across every shifted ref below it,
 * while preserving the real current refs (`+ e14 button "Confirm"`) in the output.
 */
internal fun computeBrowserSnapshotDiff(
    previousTree: String?,
    currentTree: String,
    maxDiffLines: Int = 140,
): BrowserSnapshotDiff {
    val curLines = currentTree.lineSequence().map { it.trimEnd() }.filter { it.isNotEmpty() }.toList()
    if (previousTree.isNullOrBlank()) {
        val shown = curLines.take(maxDiffLines).joinToString("\n") { "+ $it" }
        val suffix = if (curLines.size > maxDiffLines) "\n... (${curLines.size - maxDiffLines} more added lines)" else ""
        return BrowserSnapshotDiff(
            changed = curLines.isNotEmpty(),
            addedCount = curLines.size,
            removedCount = 0,
            diffText = shown + suffix,
        )
    }
    val prevLines = previousTree.lineSequence().map { it.trimEnd() }.filter { it.isNotEmpty() }.toList()
    val refPrefixRegex = Regex("""^(\s*)e\d+\s+""")
    fun semanticKey(line: String): String = refPrefixRegex.replaceFirst(line, "$1")

    val prevCounts = LinkedHashMap<String, Int>()
    for (line in prevLines) {
        val k = semanticKey(line)
        prevCounts[k] = (prevCounts[k] ?: 0) + 1
    }
    val curCounts = LinkedHashMap<String, Int>()
    for (line in curLines) {
        val k = semanticKey(line)
        curCounts[k] = (curCounts[k] ?: 0) + 1
    }

    val remainingPrev = HashMap(prevCounts)
    val addedLines = ArrayList<String>()
    for (line in curLines) {
        val k = semanticKey(line)
        val avail = remainingPrev[k] ?: 0
        if (avail > 0) {
            remainingPrev[k] = avail - 1
        } else {
            addedLines.add("+ $line")
        }
    }

    val remainingCur = HashMap(curCounts)
    val removedLines = ArrayList<String>()
    for (line in prevLines) {
        val k = semanticKey(line)
        val avail = remainingCur[k] ?: 0
        if (avail > 0) {
            remainingCur[k] = avail - 1
        } else {
            removedLines.add("- $line")
        }
    }

    if (addedLines.isEmpty() && removedLines.isEmpty()) {
        return BrowserSnapshotDiff(
            changed = false,
            addedCount = 0,
            removedCount = 0,
            diffText = "(no interactive changes)",
        )
    }

    val combined = ArrayList<String>(addedLines.size + removedLines.size)
    combined.addAll(removedLines)
    combined.addAll(addedLines)
    val clipped = combined.take(maxDiffLines)
    val sb = StringBuilder()
    for (i in clipped.indices) {
        if (i > 0) sb.append('\n')
        sb.append(clipped[i])
    }
    if (combined.size > maxDiffLines) {
        sb.append("\n... (").append(combined.size - maxDiffLines).append(" more diff lines)")
    }
    return BrowserSnapshotDiff(
        changed = true,
        addedCount = addedLines.size,
        removedCount = removedLines.size,
        diffText = sb.toString(),
    )
}

/**
 * Minimal UI notification emitted when a browser download starts, progresses, completes, cancels, or fails.
 */
@Immutable
data class BrowserDownloadNotice(
    val id: String,
    val filename: String,
    val status: String, // "downloading" | "completed" | "failed" | "cancelled"
    val bytes: Long = 0L,
    val totalBytes: Long = -1L,
    val progressPercent: Int = -1,
    val speedBytesPerSec: Long = 0L,
    val mimeType: String = "application/octet-stream",
    val targetLabel: String = "",
    val contentUri: String? = null,
    val hostPath: String? = null,
    val exportedToPublic: Boolean = false,
    val error: String? = null,
    val ts: Long = System.currentTimeMillis(),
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
    val overlayMode: BrowserOverlayMode = BrowserOverlayMode.Hidden,
    val userTakeover: Boolean = false,
    val agentActionLabel: String? = null,
    val agentRecentlyActive: Boolean = false,
    val pendingUserRequest: BrowserUserRequest? = null,
    val displayMode: BrowserDisplayMode = BrowserDisplayMode.Background,
    val latestDownload: BrowserDownloadNotice? = null,
) {
    val overlayVisible: Boolean get() = overlayMode != BrowserOverlayMode.Hidden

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
