package app.pi.bridge

import androidx.compose.runtime.Immutable
import java.net.URI
import java.net.URLEncoder

/**
 * Immutable UI snapshot of one active built-in browser tab/session.
 * Consumed solely by the decoupled [app.pi.ui.browser.AgentBrowserHost] and top-bar/menu entry.
 * Note: Favicons are fetched by [id] keyed on [faviconVersion] so [Bitmap] never breaks Compose stability.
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
    val userOpened: Boolean = false,
    val audioMuted: Boolean = false,
    val httpStatus: Int = 0,
    val fcpMs: Long = 0L,
    val lcpMs: Long = 0L,
    val faviconVersion: Int = 0,
    val agentActionLabel: String? = null,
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
 * Zero-DOM visual presence event emitted whenever the AI performs a targeted page action
 * (click, hover, type, select, scroll, drag), rendered natively on a Compose overlay Canvas
 * above the WebView so websites and screenshots see zero DOM mutation.
 */
@Immutable
data class BrowserAgentVisualEvent(
    val seq: Long,
    val sessionId: String,
    val kind: String, // "click" | "type" | "hover" | "scroll" | "select" | "drag"
    val label: String,
    val vpX: Float,
    val vpY: Float,
    val rectLeft: Float = 0f,
    val rectTop: Float = 0f,
    val rectWidth: Float = 0f,
    val rectHeight: Float = 0f,
    val viewportWidth: Float = 1280f,
    val viewportHeight: Float = 800f,
    val ts: Long = System.currentTimeMillis(),
)

/**
 * Compact step entry in the live AI browser action timeline.
 */
@Immutable
data class BrowserTimelineEntry(
    val id: Long,
    val sessionId: String,
    val action: String,
    val detail: String,
    val ok: Boolean,
    val durationMs: Long,
    val ts: Long = System.currentTimeMillis(),
)

/**
 * Inline website permission request (camera, microphone, geolocation, DRM) surfaced cleanly
 * inside the browser overlay when a headed tab requests device capabilities.
 */
@Immutable
data class BrowserPermissionPrompt(
    val id: String,
    val sessionId: String,
    val origin: String,
    val resources: List<String>,
    val isGeolocation: Boolean = false,
)

/**
 * Configurable default search engine for plain-text queries entered into the browser omnibox.
 */
enum class BrowserSearchEngine(val id: String, val labelZh: String, val labelEn: String) {
    Bing("bing", "必应 Bing", "Bing"),
    Google("google", "Google", "Google"),
    Baidu("baidu", "百度", "Baidu"),
    DuckDuckGo("ddg", "DuckDuckGo", "DuckDuckGo"),
    ;

    fun searchUrl(query: String): String {
        val encoded = URLEncoder.encode(query, "UTF-8")
        return when (this) {
            Bing -> "https://www.bing.com/search?q=$encoded"
            Google -> "https://www.google.com/search?q=$encoded"
            Baidu -> "https://www.baidu.com/s?wd=$encoded"
            DuckDuckGo -> "https://duckduckgo.com/?q=$encoded"
        }
    }

    companion object {
        fun fromId(raw: String?): BrowserSearchEngine =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: Bing
    }
}

/**
 * Controls how the built-in browser presents itself during AI tool runs (2 modes):
 *  - [Background] (default): AI runs quietly in background; opens the draggable Floating window
 *    on Chat only when AI needs human help (`request_user`) or explicitly passes `headed=true`.
 *  - [Floating]: Whenever AI browses while you are on Chat, automatically opens the draggable,
 *    resizable Floating window so you can watch live without blocking Chat.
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
 * Switching between [Floating] and [FullScreen] preserves live WebView state with zero reload;
 * when [Hidden] with active sessions, the unified magnetic edge bubble is displayed.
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
 * Parsed element or scrollable-container ref, supporting both bare (`"e5"`, `"sc1"`) and
 * epoch-scoped (`"s3:e5"`, `"@s3:e5"`, `"[s3:sc1]"`) formats.
 */
internal data class ParsedBrowserRef(
    val ref: String,
    val epoch: Long? = null,
) {
    val isScrollContainer: Boolean get() = ref.startsWith("sc")
}

private val EPOCH_REF_REGEX = Regex("""^(?:s([1-9]\d*):)?((?:e|sc)[1-9]\d*)$""")

/**
 * Parses an interactive element or scroll-container ref (`"e5"`, `"@e5"`, `"[e5]"`, `"s3:e5"`, `"sc1"`).
 * Rejects 0-indexed (`"e0"`, `"sc0"`) and arbitrary CSS selectors.
 */
internal fun parseBrowserRef(raw: String?): ParsedBrowserRef? {
    val cleaned = raw?.trim().orEmpty()
        .removePrefix("[")
        .removeSuffix("]")
        .removePrefix("@")
        .trim()
        .lowercase()
    if (cleaned.isEmpty()) return null
    val match = EPOCH_REF_REGEX.matchEntire(cleaned) ?: return null
    val epoch = match.groupValues[1].takeIf { it.isNotEmpty() }?.toLongOrNull()
    val ref = match.groupValues[2]
    return ParsedBrowserRef(ref = ref, epoch = epoch)
}

/**
 * Normalizes an interactive element ref passed by AI (`"e5"`, `"@e5"`, `"[e5]"`, `"s3:e5"` -> `"e5"`).
 * Refs are 1-indexed (`e1`, `sc1`, ...), so `"e0"` is rejected.
 */
internal fun normalizeBrowserRef(raw: String?): String? = parseBrowserRef(raw)?.ref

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

private val SNAPSHOT_REF_PREFIX_REGEX = Regex("""^(\s*)(?:s\d+:)?(?:e|sc)\d+\s+""")

private fun isSnapshotGroupHeader(line: String): Boolean {
    if (line.startsWith("  ")) return false
    return line.startsWith("[frame ") ||
        line.startsWith("[modal") ||
        line.startsWith("[nav") ||
        line.startsWith("[form") ||
        line.startsWith("[row") ||
        line.startsWith("[item") ||
        line.startsWith("[tablist]") ||
        line.startsWith("[menu]") ||
        line.startsWith("[header]") ||
        line.startsWith("[footer]")
}

private data class ScopedSnapshotLine(
    val raw: String,
    val key: String,
    val parentHeader: String?,
)

private fun parseScopedSnapshotLines(tree: String): List<ScopedSnapshotLine> {
    val lines = tree.lineSequence().map { it.trimEnd() }.filter { it.isNotEmpty() }.toList()
    val out = ArrayList<ScopedSnapshotLine>(lines.size)
    var currentFrame = ""
    var currentGroup = ""
    for (line in lines) {
        if (line.startsWith("[frame ")) {
            currentFrame = line
            currentGroup = ""
            out.add(ScopedSnapshotLine(raw = line, key = line, parentHeader = null))
            continue
        }
        if (isSnapshotGroupHeader(line)) {
            currentGroup = line
            val headerKey = if (currentFrame.isNotEmpty()) "$currentFrame\u0000$line" else line
            out.add(ScopedSnapshotLine(raw = line, key = headerKey, parentHeader = currentFrame.takeIf { it.isNotEmpty() }))
            continue
        }
        val indented = line.startsWith("  ")
        if (!indented) {
            currentGroup = ""
        }
        val stripped = SNAPSHOT_REF_PREFIX_REGEX.replaceFirst(line, "$1")
        val scopePrefix = buildString {
            if (currentFrame.isNotEmpty()) append(currentFrame).append('\u0000')
            if (indented && currentGroup.isNotEmpty()) append(currentGroup).append('\u0000')
        }
        val parent = when {
            indented && currentGroup.isNotEmpty() -> currentGroup
            currentFrame.isNotEmpty() -> currentFrame
            else -> null
        }
        out.add(ScopedSnapshotLine(raw = line, key = scopePrefix + stripped, parentHeader = parent))
    }
    return out
}

/**
 * Bounded Myers O(ND) edit-script op for structural snapshot diffing.
 * Returns null if edit distance exceeds [maxEditDistance] (very large full-page replacement).
 */
private fun computeMyersOps(
    prevKeys: List<String>,
    curKeys: List<String>,
    maxEditDistance: Int = 240,
): List<Pair<Char, Int>>? {
    val n = prevKeys.size
    val m = curKeys.size
    if (n == 0 && m == 0) return emptyList()
    val maxD = minOf(maxEditDistance, n + m)
    val offset = maxD
    val v = IntArray(2 * maxD + 1)
    val trace = ArrayList<IntArray>(minOf(maxD + 1, 64))

    var foundD = -1
    outer@ for (d in 0..maxD) {
        trace.add(v.copyOf())
        var k = -d
        while (k <= d) {
            var x = when {
                d == 0 -> 0
                k == -d || (k != d && v[offset + k - 1] < v[offset + k + 1]) -> v[offset + k + 1]
                else -> v[offset + k - 1] + 1
            }
            var y = x - k
            while (x < n && y < m && prevKeys[x] == curKeys[y]) {
                x++
                y++
            }
            v[offset + k] = x
            if (x >= n && y >= m) {
                foundD = d
                break@outer
            }
            k += 2
        }
    }
    if (foundD < 0) return null

    // Backtrack edit script from (n, m) -> (0, 0).
    val reversed = ArrayList<Pair<Char, Int>>(n + m)
    var x = n
    var y = m
    for (d in foundD downTo 1) {
        val prevV = trace[d]
        val k = x - y
        val prevK = if (k == -d || (k != d && prevV[offset + k - 1] < prevV[offset + k + 1])) {
            k + 1
        } else {
            k - 1
        }
        val prevX = prevV[offset + prevK]
        val prevY = prevX - prevK
        while (x > prevX && y > prevY) {
            x--
            y--
            reversed.add('=' to y)
        }
        if (x == prevX) {
            y--
            reversed.add('+' to y)
        } else {
            x--
            reversed.add('-' to x)
        }
    }
    while (x > 0 && y > 0) {
        x--
        y--
        reversed.add('=' to y)
    }
    reversed.reverse()
    return reversed
}

/**
 * Computes an ordered, ref-shift-tolerant structural Myers diff between two ARIA snapshot trees.
 *  - Uses scoped semantic keys (`[frame]/[row]/[form] + stripped line`) so duplicate controls
 *    across different cards/rows (e.g. `button "Delete"`) are NEVER falsely cancelled out.
 *  - Preserves enclosing group header context (`  [row "Order #42"]`) above changed indented nodes
 *    so the AI always knows which card, row, or modal a changed control belongs to.
 */
internal fun computeBrowserSnapshotDiff(
    previousTree: String?,
    currentTree: String,
    maxDiffLines: Int = 140,
): BrowserSnapshotDiff {
    val curParsed = parseScopedSnapshotLines(currentTree)
    if (previousTree.isNullOrBlank()) {
        val shown = curParsed.take(maxDiffLines).joinToString("\n") { "+ ${it.raw}" }
        val suffix = if (curParsed.size > maxDiffLines) "\n... (${curParsed.size - maxDiffLines} more added lines)" else ""
        return BrowserSnapshotDiff(
            changed = curParsed.isNotEmpty(),
            addedCount = curParsed.size,
            removedCount = 0,
            diffText = shown + suffix,
        )
    }
    if (previousTree == currentTree) {
        return BrowserSnapshotDiff(
            changed = false,
            addedCount = 0,
            removedCount = 0,
            diffText = "(no interactive changes)",
        )
    }
    val prevParsed = parseScopedSnapshotLines(previousTree)
    val prevKeys = prevParsed.map { it.key }
    val curKeys = curParsed.map { it.key }

    val ops = computeMyersOps(prevKeys, curKeys)
    val outputLines = ArrayList<String>()
    var addedCount = 0
    var removedCount = 0
    var lastEmittedContext: String? = null

    fun ensureContext(parentHeader: String?) {
        if (parentHeader == null) {
            lastEmittedContext = null
        } else if (parentHeader != lastEmittedContext) {
            outputLines.add("  $parentHeader")
            lastEmittedContext = parentHeader
        }
    }

    if (ops != null) {
        for ((kind, idx) in ops) {
            when (kind) {
                '=' -> {
                    val item = curParsed[idx]
                    if (isSnapshotGroupHeader(item.raw) || item.parentHeader == null) {
                        lastEmittedContext = null
                    }
                }
                '-' -> {
                    val item = prevParsed[idx]
                    if (isSnapshotGroupHeader(item.raw)) {
                        lastEmittedContext = item.raw
                    } else {
                        ensureContext(item.parentHeader)
                    }
                    outputLines.add("- ${item.raw}")
                    removedCount++
                }
                '+' -> {
                    val item = curParsed[idx]
                    if (isSnapshotGroupHeader(item.raw)) {
                        lastEmittedContext = item.raw
                    } else {
                        ensureContext(item.parentHeader)
                    }
                    outputLines.add("+ ${item.raw}")
                    addedCount++
                }
            }
        }
    } else {
        // Fallback for massive full-page replacements exceeding edit distance cap.
        for (item in prevParsed) {
            outputLines.add("- ${item.raw}")
            removedCount++
        }
        for (item in curParsed) {
            outputLines.add("+ ${item.raw}")
            addedCount++
        }
    }

    if (addedCount == 0 && removedCount == 0) {
        return BrowserSnapshotDiff(
            changed = false,
            addedCount = 0,
            removedCount = 0,
            diffText = "(no interactive changes)",
        )
    }

    val clipped = outputLines.take(maxDiffLines)
    val sb = StringBuilder()
    for (i in clipped.indices) {
        if (i > 0) sb.append('\n')
        sb.append(clipped[i])
    }
    if (outputLines.size > maxDiffLines) {
        sb.append("\n... (").append(outputLines.size - maxDiffLines).append(" more diff lines)")
    }
    return BrowserSnapshotDiff(
        changed = true,
        addedCount = addedCount,
        removedCount = removedCount,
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
    val touchToTakeover: Boolean = true,
    val searchEngine: BrowserSearchEngine = BrowserSearchEngine.Bing,
    val agentActionLabel: String? = null,
    val agentRecentlyActive: Boolean = false,
    val agentVisualEvent: BrowserAgentVisualEvent? = null,
    val timeline: List<BrowserTimelineEntry> = emptyList(),
    val pendingUserRequest: BrowserUserRequest? = null,
    val pendingPermission: BrowserPermissionPrompt? = null,
    val hasFullScreenVideo: Boolean = false,
    val displayMode: BrowserDisplayMode = BrowserDisplayMode.Background,
    val latestDownload: BrowserDownloadNotice? = null,
    val recentDownloadCount: Int = 0,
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
 *  - Turns plain search terms into a clean search URL using [searchEngine] (defaults to Bing).
 */
internal fun normalizeUserBrowserInput(
    raw: String,
    searchEngine: BrowserSearchEngine = BrowserSearchEngine.Bing,
): String {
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
    return searchEngine.searchUrl(trimmed)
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

private const val FALLBACK_CHROME_FULL_VERSION = "136.0.0.0"

internal fun extractChromeFullVersion(defaultAndroidUa: String?): String =
    defaultAndroidUa?.let {
        Regex("""Chrome/(\d+\.\d+\.\d+\.\d+)""").find(it)?.groupValues?.getOrNull(1)
    } ?: FALLBACK_CHROME_FULL_VERSION

internal fun extractChromeMajorVersion(defaultAndroidUa: String?): String =
    extractChromeFullVersion(defaultAndroidUa).substringBefore('.').ifEmpty { "136" }

/**
 * Derives a clean Desktop Chrome User-Agent matching this device's real Chromium WebView
 * version so sites serve full desktop pages instead of mobile H5 views.
 */
internal fun buildDesktopBrowserUserAgent(defaultAndroidUa: String?): String {
    val chromeVer = extractChromeFullVersion(defaultAndroidUa)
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
