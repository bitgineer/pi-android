package app.pi.bridge

import android.content.Context
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.webkit.WebSettings
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Advanced Agent & Headless browser operations for [HeadlessBrowserEngine]:
 *  - Hardened `document_start` runtime script: desktop/mobile-consistent stealth patches,
 *    2-stage `fetch`/`XHR` telemetry (requestBody + redacted response headers + up to 64 KB body),
 *    `URL.createObjectURL` retention + delayed revoke, and CSP-proof 512 KB chunked `WebMessage`
 *    download streaming (`blob_start`/`blob_chunk`/`blob_end`/`blob_error`, `data_download`,
 *    `http_download_intent`, and `window.__piStreamFetchDownload`).
 *  - Modifier key combo parser + native Android [KeyEvent] dispatcher (`isTrusted=true`).
 *  - Local/LAN self-signed SSL host classifier.
 *  - `drag` (clean `buildTargetResolveJs(varPrefix="dst")` + rAF-paced pointer/DnD + native touch).
 *  - `fill_form` (single-lock atomic batch form filling with accurate `<select>` vs text routing).
 *  - `handle_dialog`, `storage`, multi-origin `state`, `route`, `console`, `offline`.
 *  - `batch` (multi-step sequential execution with `bail` & automatic `sessionId` chaining).
 *  - `tab` (`list` / `new` / `switch` / `close` tab management).
 */

internal data class ParsedKeyCombo(
    val key: String,
    val code: String,
    val keyCode: Int,
    val ctrlKey: Boolean = false,
    val altKey: Boolean = false,
    val shiftKey: Boolean = false,
    val metaKey: Boolean = false,
)

private val NAMED_KEY_MAP: Map<String, Triple<String, String, Int>> = mapOf(
    "enter" to Triple("Enter", "Enter", 13),
    "return" to Triple("Enter", "Enter", 13),
    "escape" to Triple("Escape", "Escape", 27),
    "esc" to Triple("Escape", "Escape", 27),
    "tab" to Triple("Tab", "Tab", 9),
    "backspace" to Triple("Backspace", "Backspace", 8),
    "delete" to Triple("Delete", "Delete", 46),
    "del" to Triple("Delete", "Delete", 46),
    "space" to Triple(" ", "Space", 32),
    " " to Triple(" ", "Space", 32),
    "arrowdown" to Triple("ArrowDown", "ArrowDown", 40),
    "down" to Triple("ArrowDown", "ArrowDown", 40),
    "arrowup" to Triple("ArrowUp", "ArrowUp", 38),
    "up" to Triple("ArrowUp", "ArrowUp", 38),
    "arrowleft" to Triple("ArrowLeft", "ArrowLeft", 37),
    "left" to Triple("ArrowLeft", "ArrowLeft", 37),
    "arrowright" to Triple("ArrowRight", "ArrowRight", 39),
    "right" to Triple("ArrowRight", "ArrowRight", 39),
    "pagedown" to Triple("PageDown", "PageDown", 34),
    "pageup" to Triple("PageUp", "PageUp", 33),
    "home" to Triple("Home", "Home", 36),
    "end" to Triple("End", "End", 35),
    "insert" to Triple("Insert", "Insert", 45),
    "f1" to Triple("F1", "F1", 112),
    "f2" to Triple("F2", "F2", 113),
    "f3" to Triple("F3", "F3", 114),
    "f4" to Triple("F4", "F4", 115),
    "f5" to Triple("F5", "F5", 116),
    "f6" to Triple("F6", "F6", 117),
    "f7" to Triple("F7", "F7", 118),
    "f8" to Triple("F8", "F8", 119),
    "f9" to Triple("F9", "F9", 120),
    "f10" to Triple("F10", "F10", 121),
    "f11" to Triple("F11", "F11", 122),
    "f12" to Triple("F12", "F12", 123),
)

/**
 * Parses Playwright/agent-browser key chords like `"Control+a"`, `"Ctrl+Shift+Z"`, `"Meta+k"`,
 * `"Shift+Enter"`, `"Alt+ArrowLeft"`, or single keys like `"Enter"`, `"Space"`, `"/"`.
 */
internal fun parseBrowserKeyCombo(rawKey: String): ParsedKeyCombo {
    val trimmed = rawKey.trim()
    if (trimmed == "+") {
        return ParsedKeyCombo(key = "+", code = "Equal", keyCode = 187, shiftKey = true)
    }
    val parts = trimmed.split('+').map { it.trim() }.filter { it.isNotEmpty() }
    if (parts.isEmpty()) {
        return ParsedKeyCombo(key = "", code = "", keyCode = 0)
    }
    var ctrl = false
    var alt = false
    var shift = false
    var meta = false
    val mainToken = parts.last()
    for (i in 0 until parts.size - 1) {
        when (parts[i].lowercase(Locale.US)) {
            "control", "ctrl" -> ctrl = true
            "alt", "option" -> alt = true
            "shift" -> shift = true
            "meta", "cmd", "command", "super", "win", "controlormeta" -> meta = true
        }
    }
    val named = NAMED_KEY_MAP[mainToken.lowercase(Locale.US)]
    if (named != null) {
        return ParsedKeyCombo(
            key = named.first,
            code = named.second,
            keyCode = named.third,
            ctrlKey = ctrl,
            altKey = alt,
            shiftKey = shift,
            metaKey = meta,
        )
    }
    if (mainToken.length == 1) {
        val ch = mainToken[0]
        val upper = ch.uppercaseChar()
        val code = when {
            ch in 'a'..'z' || ch in 'A'..'Z' -> "Key$upper"
            ch in '0'..'9' -> "Digit$ch"
            else -> mainToken
        }
        return ParsedKeyCombo(
            key = if (shift && ch in 'a'..'z') upper.toString() else mainToken,
            code = code,
            keyCode = upper.code,
            ctrlKey = ctrl,
            altKey = alt,
            shiftKey = shift,
            metaKey = meta,
        )
    }
    return ParsedKeyCombo(
        key = mainToken,
        code = mainToken,
        keyCode = 0,
        ctrlKey = ctrl,
        altKey = alt,
        shiftKey = shift,
        metaKey = meta,
    )
}

/**
 * Pure mapping from a browser DOM key name to an Android [KeyEvent] keyCode for native
 * `isTrusted=true` key dispatch into Chromium WebView.
 */
internal fun mapBrowserKeyToAndroidKeyCode(key: String): Int? {
    val trimmed = key.trim()
    if (trimmed.isEmpty()) return null
    return when (trimmed.lowercase(Locale.US)) {
        "enter", "return" -> KeyEvent.KEYCODE_ENTER
        "escape", "esc" -> KeyEvent.KEYCODE_ESCAPE
        "tab" -> KeyEvent.KEYCODE_TAB
        "backspace" -> KeyEvent.KEYCODE_DEL
        "delete", "del" -> KeyEvent.KEYCODE_FORWARD_DEL
        "space", " " -> KeyEvent.KEYCODE_SPACE
        "arrowup", "up" -> KeyEvent.KEYCODE_DPAD_UP
        "arrowdown", "down" -> KeyEvent.KEYCODE_DPAD_DOWN
        "arrowleft", "left" -> KeyEvent.KEYCODE_DPAD_LEFT
        "arrowright", "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
        "pageup" -> KeyEvent.KEYCODE_PAGE_UP
        "pagedown" -> KeyEvent.KEYCODE_PAGE_DOWN
        "home" -> KeyEvent.KEYCODE_MOVE_HOME
        "end" -> KeyEvent.KEYCODE_MOVE_END
        "insert" -> KeyEvent.KEYCODE_INSERT
        "f1" -> KeyEvent.KEYCODE_F1
        "f2" -> KeyEvent.KEYCODE_F2
        "f3" -> KeyEvent.KEYCODE_F3
        "f4" -> KeyEvent.KEYCODE_F4
        "f5" -> KeyEvent.KEYCODE_F5
        "f6" -> KeyEvent.KEYCODE_F6
        "f7" -> KeyEvent.KEYCODE_F7
        "f8" -> KeyEvent.KEYCODE_F8
        "f9" -> KeyEvent.KEYCODE_F9
        "f10" -> KeyEvent.KEYCODE_F10
        "f11" -> KeyEvent.KEYCODE_F11
        "f12" -> KeyEvent.KEYCODE_F12
        "-" -> KeyEvent.KEYCODE_MINUS
        "=" -> KeyEvent.KEYCODE_EQUALS
        "[" -> KeyEvent.KEYCODE_LEFT_BRACKET
        "]" -> KeyEvent.KEYCODE_RIGHT_BRACKET
        "\\" -> KeyEvent.KEYCODE_BACKSLASH
        ";" -> KeyEvent.KEYCODE_SEMICOLON
        "'" -> KeyEvent.KEYCODE_APOSTROPHE
        "," -> KeyEvent.KEYCODE_COMMA
        "." -> KeyEvent.KEYCODE_PERIOD
        "/" -> KeyEvent.KEYCODE_SLASH
        "`" -> KeyEvent.KEYCODE_GRAVE
        else -> {
            if (trimmed.length == 1) {
                val ch = trimmed[0].uppercaseChar()
                when (ch) {
                    in 'A'..'Z' -> KeyEvent.KEYCODE_A + (ch.code - 'A'.code)
                    in '0'..'9' -> KeyEvent.KEYCODE_0 + (ch.code - '0'.code)
                    else -> null
                }
            } else {
                null
            }
        }
    }
}

internal fun buildAndroidMetaState(combo: ParsedKeyCombo): Int {
    var meta = 0
    if (combo.ctrlKey) meta = meta or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
    if (combo.altKey) meta = meta or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
    if (combo.shiftKey) meta = meta or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
    if (combo.metaKey) meta = meta or KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON
    return meta
}

internal fun HeadlessBrowserEngine.dispatchNativeWebViewKeyEvent(
    session: BrowserSession,
    combo: ParsedKeyCombo,
): Boolean {
    if (session.destroyed || session.renderProcessGone) return false
    val keyCode = mapBrowserKeyToAndroidKeyCode(combo.key) ?: return false
    val metaState = buildAndroidMetaState(combo)
    val latch = CountDownLatch(1)
    var dispatched = false
    mainHandler.post {
        try {
            if (!session.destroyed && !session.renderProcessGone) {
                val wv = session.webView
                if (!wv.hasFocus()) {
                    wv.requestFocus()
                }
                val now = SystemClock.uptimeMillis()
                val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState)
                val up = KeyEvent(now, now + 18L, KeyEvent.ACTION_UP, keyCode, 0, metaState)
                val dOk = wv.dispatchKeyEvent(down)
                val uOk = wv.dispatchKeyEvent(up)
                dispatched = dOk || uOk
            }
        } finally {
            latch.countDown()
        }
    }
    latch.await(1_000L, TimeUnit.MILLISECONDS)
    return dispatched
}

/**
 * Returns true ONLY for strictly local/LAN development hosts (`localhost`, `127.0.0.1`, `::1`,
 * RFC1918 private IPs, `*.local`) where self-signed dev HTTPS certificates are safe to proceed.
 * Public internet hosts ALWAYS return false (must be explicitly opted in via `ignoreHttpsErrors=true`).
 */
internal fun isLocalDevHttpsHost(rawHost: String?): Boolean {
    val host = rawHost?.trim()?.lowercase(Locale.US)?.trim('[', ']') ?: return false
    if (host.isEmpty()) return false
    if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host.endsWith(".localhost") || host.endsWith(".local")) {
        return true
    }
    if (host.startsWith("127.") || host.startsWith("10.") || host.startsWith("192.168.")) {
        return true
    }
    if (host.startsWith("172.")) {
        val second = host.removePrefix("172.").substringBefore('.').toIntOrNull()
        if (second != null && second in 16..31) return true
    }
    return runCatching {
        val addr = InetAddress.getByName(host)
        addr.isLoopbackAddress || addr.isSiteLocalAddress
    }.getOrDefault(false)
}

/**
 * Matches a request URL + HTTP method against a [BrowserRouteRule].
 * Supports wildcard `*` globs (e.g. `https://api.example.com/v1/users*`), regex (`re:...`), or plain substring match.
 */
internal fun matchBrowserRouteRule(url: String, method: String?, rule: BrowserRouteRule): Boolean {
    if (!rule.method.isNullOrBlank() && !rule.method.equals(method.orEmpty(), ignoreCase = true)) {
        return false
    }
    val pat = rule.pattern.trim()
    if (pat.isEmpty() || pat == "*") return true
    if (pat.startsWith("re:", ignoreCase = true)) {
        val body = pat.substring(3)
        return runCatching { Regex(body, RegexOption.IGNORE_CASE).containsMatchIn(url) }.getOrDefault(false)
    }
    if (pat.contains('*')) {
        val escaped = pat.split('*').joinToString(".*") { Regex.escape(it) }
        return runCatching { Regex("^$escaped$", RegexOption.IGNORE_CASE).matches(url) }.getOrDefault(false)
    }
    return url.contains(pat, ignoreCase = true)
}

internal fun normalizeDialogPolicyAction(raw: String?): String =
    when (raw?.trim()?.lowercase(Locale.US)) {
        "dismiss", "cancel", "false", "no" -> "dismiss"
        else -> "accept"
    }

/**
 * Builds the `document_start` main-world runtime script from `assets/browser/page_runtime.js`.
 *  - When [eventChannel] is set (isolated `JavaScriptExecutionWorld` active), leaves ZERO
 *    `window.__pi*` globals on page `window`.
 *  - When [stealth] is false, strips the stealth patch block entirely (zero parse/exec overhead).
 *  - Every patched API uses `Function.prototype.toString` native masking (`[native code]`).
 */
internal fun buildBrowserRuntimeInitScript(
    bridgeName: String,
    secret: String,
    stealth: Boolean,
    desktop: Boolean = true,
    eventChannel: String? = null,
    binary: Boolean = false,
    guardKey: String? = null,
): String {
    val effectiveGuardKey = guardKey?.takeIf { it.isNotBlank() }
        ?: if (!eventChannel.isNullOrEmpty()) "__g_${UUID.randomUUID().toString().replace("-", "").take(16)}" else null
    val cfg = JSONObject().apply {
        put("bridgeName", bridgeName)
        put("secret", secret)
        put("stealth", stealth)
        put("desktop", desktop)
        if (!eventChannel.isNullOrEmpty()) put("eventChannel", eventChannel)
        if (!effectiveGuardKey.isNullOrEmpty()) put("guardKey", effectiveGuardKey)
        put("binary", binary)
    }
    var body = BrowserScriptLoader.pageRuntimeBody()
    if (!stealth) {
        val startMarker = "/*__PI_STEALTH_START__*/"
        val endMarker = "/*__PI_STEALTH_END__*/"
        val sIdx = body.indexOf(startMarker)
        val eIdx = body.indexOf(endMarker)
        if (sIdx >= 0 && eIdx > sIdx) {
            body = body.substring(0, sIdx) + body.substring(eIdx + endMarker.length)
        }
    }
    return "const __PI_CFG = $cfg;\n$body"
}

// ------------------------------------------------ Native Touch Drag Helper ----

internal fun HeadlessBrowserEngine.dispatchNativeWebViewDrag(
    session: BrowserSession,
    fromX: Double,
    fromY: Double,
    toX: Double,
    toY: Double,
    viewportWidth: Double,
    viewportHeight: Double,
    steps: Int = 12,
    durationMs: Long = 320L,
) {
    if (session.destroyed || session.renderProcessGone) return
    val clampedSteps = steps.coerceIn(4, 40)
    val stepDelayMs = (durationMs.coerceIn(80L, 2_000L) / clampedSteps).coerceAtLeast(8L)
    val viewDims = IntArray(2)
    val dimLatch = CountDownLatch(1)
    mainHandler.post {
        val wv = session.webView
        viewDims[0] = (if (session.isHeaded) wv.width.takeIf { it > 0 } else null) ?: session.width
        viewDims[1] = (if (session.isHeaded) wv.height.takeIf { it > 0 } else null) ?: session.height
        dimLatch.countDown()
    }
    dimLatch.await(1_000L, TimeUnit.MILLISECONDS)
    val vw = viewportWidth.coerceAtLeast(1.0)
    val vh = viewportHeight.coerceAtLeast(1.0)
    val maxX = (viewDims[0] - 1).coerceAtLeast(0).toFloat()
    val maxY = (viewDims[1] - 1).coerceAtLeast(0).toFloat()
    val sx = (fromX * viewDims[0] / vw).toFloat().coerceIn(0f, maxX)
    val sy = (fromY * viewDims[1] / vh).toFloat().coerceIn(0f, maxY)
    val ex = (toX * viewDims[0] / vw).toFloat().coerceIn(0f, maxX)
    val ey = (toY * viewDims[1] / vh).toFloat().coerceIn(0f, maxY)

    val downTime = SystemClock.uptimeMillis()
    fun sendEvent(action: Int, x: Float, y: Float) {
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                if (!session.destroyed && !session.renderProcessGone) {
                    val ev = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
                    session.syntheticTouchInFlight = true
                    try {
                        session.webView.dispatchTouchEvent(ev)
                    } finally {
                        session.syntheticTouchInFlight = false
                        ev.recycle()
                    }
                }
            } finally {
                latch.countDown()
            }
        }
        latch.await(1_000L, TimeUnit.MILLISECONDS)
    }

    sendEvent(MotionEvent.ACTION_DOWN, sx, sy)
    for (i in 1..clampedSteps) {
        if (!awaitSessionPause(session, stepDelayMs)) break
        val t = i.toFloat() / clampedSteps.toFloat()
        sendEvent(MotionEvent.ACTION_MOVE, sx + (ex - sx) * t, sy + (ey - sy) * t)
    }
    sendEvent(MotionEvent.ACTION_UP, ex, ey)
}

// ------------------------------------------------ Advanced Agent Actions ----

internal fun HeadlessBrowserEngine.dragImpl(spec: JSONObject): JSONObject {
    requireBackgroundThread("drag")
    val session = requireSession(spec.optString("sessionId"))
    val srcParsed = parseBrowserRef(spec.optString("ref"))
    val srcSel = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    val srcRole = spec.optString("role").trim().takeIf { it.isNotEmpty() }
    val srcName = spec.optString("name").trim().takeIf { it.isNotEmpty() }
    val dstParsed = parseBrowserRef(spec.optString("targetRef"))
    val dstSel = spec.optString("targetSelector").trim().takeIf { it.isNotEmpty() }
    val hasCoords = spec.has("fromX") && spec.has("fromY") && spec.has("toX") && spec.has("toY")
    if (srcParsed == null && srcSel == null && srcRole == null && srcName == null && !hasCoords) {
        throw DeviceActionException(
            DeviceDenial(DeviceDenial.BAD_REQUEST, "drag 需要提供 (ref/selector/role+name + targetRef/targetSelector) 或 (fromX, fromY, toX, toY)。"),
        )
    }
    val nativeTouch = spec.optBoolean("nativeTouch", false)
    val rawDragSteps = if (spec.has("dragSteps") && !spec.isNull("dragSteps")) {
        spec.optInt("dragSteps", 12)
    } else if (spec.has("steps") && spec.opt("steps") is Number) {
        spec.optInt("steps", 12)
    } else {
        12
    }
    val steps = rawDragSteps.coerceIn(4, 40)
    val waitMs = spec.optLong("waitMs", 0L).coerceIn(0L, 15_000L)
    val coordSpace = spec.optString("coordSpace").trim().takeIf { it.isNotEmpty() }
    val srcEpoch = parseSnapshotEpochParam(spec, srcParsed)
    val dstEpoch = dstParsed?.epoch

    return withSessionLock(session, actionLabel = "正在拖拽页面元素…") {
        val beforeUrl = session.currentUrl
        val beforeTitle = session.title
        val beforeDialogs = synchronized(session.dialogLog) { session.dialogLog.size }
        val beforeConsoleErr = countConsoleErrors(session)
        val beforeTabs = synchronized(session.openedChildSessionIds) { session.openedChildSessionIds.size }
        val beforeDownloads = synchronized(session.downloads) { session.downloads.size }

        val vpMeta = readPageMeta(session)
        val liveVw = vpMeta.optInt("vw", session.width).coerceAtLeast(1)
        val liveVh = vpMeta.optInt("vh", session.height).coerceAtLeast(1)

        var sx = 0.0
        var sy = 0.0
        var ex = 0.0
        var ey = 0.0
        if (hasCoords) {
            val (fx, fy) = mapBrowserClickCoords(
                spec.optDouble("fromX", 0.0), spec.optDouble("fromY", 0.0),
                coordSpace, session.lastScreenshotWidth, session.lastScreenshotHeight, liveVw, liveVh,
            )
            val (tx, ty) = mapBrowserClickCoords(
                spec.optDouble("toX", 0.0), spec.optDouble("toY", 0.0),
                coordSpace, session.lastScreenshotWidth, session.lastScreenshotHeight, liveVw, liveVh,
            )
            sx = fx; sy = fy; ex = tx; ey = ty
        }

        val res: JSONObject = if (nativeTouch && hasCoords && srcParsed == null && srcSel == null && srcRole == null && srcName == null) {
            emitAgentVisualEvent(
                session = session,
                kind = "drag",
                label = "Drag",
                vpX = ex,
                vpY = ey,
                vpW = liveVw.toDouble(),
                vpH = liveVh.toDouble(),
            )
            dispatchNativeWebViewDrag(session, sx, sy, ex, ey, liveVw.toDouble(), liveVh.toDouble(), steps)
            JSONObject().put("dragged", true).put("nativeTouch", true)
                .put("fromX", Math.round(sx)).put("fromY", Math.round(sy))
                .put("toX", Math.round(ex)).put("toY", Math.round(ey))
        } else {
            val args = JSONObject().apply {
                if (srcParsed != null) put("ref", srcParsed.ref)
                if (srcEpoch != null) put("expectedEpoch", srcEpoch)
                if (srcSel != null) put("selector", srcSel)
                if (srcRole != null) put("role", srcRole)
                if (srcName != null) put("name", srcName)
                if (dstParsed != null) put("targetRef", dstParsed.ref)
                if (dstEpoch != null) put("targetExpectedEpoch", dstEpoch)
                if (dstSel != null) put("targetSelector", dstSel)
                put("hasCoords", hasCoords)
                if (hasCoords) {
                    put("fromX", sx)
                    put("fromY", sy)
                    put("toX", ex)
                    put("toY", ey)
                }
                put("steps", steps)
                put("nativeTouch", nativeTouch)
            }
            val raw = callAgentOpAsync(session, "drag", args, timeoutMs = 8_000L)
            if (raw.optBoolean("needNativeDrag", false)) {
                val nsx = raw.optDouble("sx", sx)
                val nsy = raw.optDouble("sy", sy)
                val nex = raw.optDouble("ex", ex)
                val ney = raw.optDouble("ey", ey)
                val vw = raw.optDouble("vw", liveVw.toDouble()).coerceAtLeast(1.0)
                val vh = raw.optDouble("vh", liveVh.toDouble()).coerceAtLeast(1.0)
                emitAgentVisualEvent(
                    session = session,
                    kind = "drag",
                    label = "Drag",
                    vpX = nex,
                    vpY = ney,
                    vpW = vw,
                    vpH = vh,
                )
                dispatchNativeWebViewDrag(session, nsx, nsy, nex, ney, vw, vh, steps)
                JSONObject().put("dragged", true).put("nativeTouch", true)
                    .put("fromX", Math.round(nsx)).put("fromY", Math.round(nsy))
                    .put("toX", Math.round(nex)).put("toY", Math.round(ney))
            } else {
                if (raw.optBoolean("dragged", false)) {
                    emitAgentVisualEvent(
                        session = session,
                        kind = "drag",
                        label = "Drag",
                        vpX = raw.optDouble("toX", ex),
                        vpY = raw.optDouble("toY", ey),
                        vpW = liveVw.toDouble(),
                        vpH = liveVh.toDouble(),
                    )
                }
                raw
            }
        }
        if (waitMs > 0L) awaitSessionPause(session, waitMs)
        waitSmartSettle(session)
        attachPostActionFeedback(
            session = session,
            result = res,
            beforeUrl = beforeUrl,
            beforeTitle = beforeTitle,
            beforeDialogs = beforeDialogs,
            actionSucceeded = res.optBoolean("dragged", false),
            beforeConsoleErrors = beforeConsoleErr,
            beforeChildTabs = beforeTabs,
            beforeDownloads = beforeDownloads,
            spec = spec,
            actionName = "drag",
            actionDetail = srcParsed?.ref ?: srcSel ?: "coords",
        )
    }
}

/**
 * Single-IPC atomic batch form filling (`fill_form`): fills all textbox/select/checkbox/radio
 * fields in ONE resident `agent_world.js` call (zero per-field JS round trips).
 */
internal fun HeadlessBrowserEngine.fillFormImpl(spec: JSONObject): JSONObject {
    requireBackgroundThread("fillForm")
    val session = requireSession(spec.optString("sessionId"))
    val fields = spec.optJSONArray("fields")
    if (fields == null || fields.length() == 0) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "fill_form 需要提供非空的 fields 数组。"))
    }
    val submit = spec.optBoolean("submit", false)
    val waitMs = spec.optLong("waitMs", 0L).coerceIn(0L, 15_000L)
    val topEpoch = parseSnapshotEpochParam(spec, null)

    val normalizedFields = JSONArray()
    for (i in 0 until fields.length()) {
        val f = fields.optJSONObject(i) ?: continue
        val copy = JSONObject(f.toString())
        val parsed = parseBrowserRef(f.optString("ref"))
        if (parsed != null) {
            copy.put("ref", parsed.ref)
            val ep = parsed.epoch ?: topEpoch
            if (ep != null) copy.put("expectedEpoch", ep)
        } else {
            copy.remove("ref")
            if (topEpoch != null) copy.put("expectedEpoch", topEpoch)
        }
        normalizedFields.put(copy)
    }

    return withSessionLock(session, actionLabel = "正在批量填写表单…") {
        val beforeUrl = session.currentUrl
        val beforeTitle = session.title
        val beforeDialogs = synchronized(session.dialogLog) { session.dialogLog.size }
        val beforeConsoleErr = countConsoleErrors(session)
        val beforeTabs = synchronized(session.openedChildSessionIds) { session.openedChildSessionIds.size }
        val beforeDownloads = synchronized(session.downloads) { session.downloads.size }
        val beforePageNavSeq = session.pageNavSeq.get()

        val raw = callAgentOp(
            session = session,
            op = "fillForm",
            args = JSONObject()
                .put("fields", normalizedFields)
                .put("submit", submit),
            timeoutMs = 8_000L,
        )
        emitVisualFromAgentResult(session, "type", "Fill ${raw.optInt("filledCount", 0)}", raw)
        if (submit && raw.optInt("filledCount", 0) > 0) {
            awaitPostActionNavigationIfStarted(session, beforePageNavSeq, initialWaitMs = waitMs.coerceAtLeast(120L))
        } else if (waitMs > 0L) {
            awaitSessionPause(session, waitMs)
        }
        waitSmartSettle(session)

        val out = JSONObject().apply {
            put("sessionId", session.id)
            put("ok", raw.optBoolean("ok", false))
            put("filledCount", raw.optInt("filledCount", 0))
            put("failedCount", raw.optInt("failedCount", 0))
            put("results", raw.optJSONArray("results") ?: JSONArray())
        }
        attachPostActionFeedback(
            session = session,
            result = out,
            beforeUrl = beforeUrl,
            beforeTitle = beforeTitle,
            beforeDialogs = beforeDialogs,
            actionSucceeded = raw.optBoolean("ok", false),
            beforeConsoleErrors = beforeConsoleErr,
            beforeChildTabs = beforeTabs,
            beforeDownloads = beforeDownloads,
            spec = spec,
            actionName = "fill_form",
            actionDetail = "${raw.optInt("filledCount", 0)}/${normalizedFields.length()} fields",
        )
    }
}

internal fun HeadlessBrowserEngine.handleDialogImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val rawAction = spec.optString("dialogAction").trim()
        .ifEmpty { if (spec.has("accept") && !spec.optBoolean("accept", true)) "dismiss" else "accept" }
    val action = normalizeDialogPolicyAction(rawAction)
    val promptText = if (spec.has("promptText") && !spec.isNull("promptText")) spec.optString("promptText") else null
    val persistent = spec.optBoolean("persistent", false)
    val clear = spec.optBoolean("clear", false)

    if (clear) {
        session.dialogPolicy.set(null)
        synchronized(session.dialogLog) { session.dialogLog.clear() }
    } else {
        session.dialogPolicy.set(BrowserDialogPolicy(action = action, promptText = promptText, persistent = persistent))
    }
    session.touch()
    val policy = session.dialogPolicy.get()
    return JSONObject().apply {
        put("sessionId", session.id)
        put("dialogPolicy", policy?.toJson() ?: JSONObject.NULL)
        put("dialogs", synchronized(session.dialogLog) { JSONArray(session.dialogLog.toList()) })
    }
}

internal fun HeadlessBrowserEngine.storageImpl(spec: JSONObject): JSONObject {
    requireBackgroundThread("storage")
    val session = requireSession(spec.optString("sessionId"))
    val storageType = if (spec.optString("storageType").trim().equals("session", ignoreCase = true)) {
        "session"
    } else {
        "local"
    }
    val op = spec.optString("storageAction").trim().lowercase(Locale.US).ifEmpty {
        when {
            spec.optBoolean("clear", false) -> "clear"
            spec.has("entries") || (spec.has("key") && spec.has("value")) -> "set"
            else -> "get"
        }
    }
    val key = spec.optString("key").trim().takeIf { it.isNotEmpty() }
    val value = if (spec.has("value") && !spec.isNull("value")) spec.optString("value") else null
    val entries = spec.optJSONObject("entries")

    val args = JSONObject().apply {
        put("storageType", storageType)
        put("op", op)
        if (key != null) put("key", key)
        if (value != null) put("value", value)
        if (entries != null) put("entries", entries)
    }
    return withSessionLock(session, actionLabel = "正在读写站点存储…") {
        val res = callAgentOp(session, "storage", args, timeoutMs = 5_000L)
        res.put("sessionId", session.id)
    }
}

/**
 * Multi-origin Playwright-style auth state export/import (`state`): persists or restores cookies
 * across all visited origins in this session (plus optional explicit `origins` list) alongside
 * `localStorage` + `sessionStorage` for the current origin.
 */
internal fun HeadlessBrowserEngine.stateImpl(context: Context, spec: JSONObject): JSONObject {
    requireBackgroundThread("state")
    val session = requireSession(spec.optString("sessionId"))
    val stateAction = spec.optString("stateAction").trim().lowercase(Locale.US).ifEmpty {
        if (spec.has("state") || (spec.optString("statePath").isNotBlank() && spec.optBoolean("import", false))) "import" else "export"
    }
    val statePath = spec.optString("statePath").trim()
        .ifEmpty { spec.optString("outputPath").trim() }
        .takeIf { it.isNotEmpty() }

    if (stateAction == "import" || stateAction == "load") {
        val payload: JSONObject = spec.optJSONObject("state") ?: run {
            if (statePath == null) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "state(import) 需要提供 state 对象或 statePath 文件路径。"))
            }
            val file = MediaPathResolver.resolveExistingFile(context, statePath)
            runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrElse { err ->
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "无法解析状态文件：${err.message}"))
            }
        }
        val originUrl = payload.optString("url").ifEmpty { session.currentUrl }
        val cookiesArr = payload.optJSONArray("cookies")
        val cm = session.cookieManager()
        var importedCookies = 0
        if (cookiesArr != null && cookiesArr.length() > 0) {
            val cookieSpec = JSONObject().put("set", cookiesArr)
            applyCookies(cm, cookieSpec, originUrl, deadlineMs = null)
            importedCookies = cookiesArr.length()
            for (i in 0 until cookiesArr.length()) {
                val u = cookiesArr.optJSONObject(i)?.optString("url").orEmpty()
                if (u.isNotEmpty()) session.recordVisitedOrigin(u)
            }
        } else {
            val cookieHeader = payload.optString("cookieHeader").trim()
            if (cookieHeader.isNotEmpty() && originUrl.isNotEmpty()) {
                val arr = JSONArray()
                cookieHeader.split(';').map { it.trim() }.filter { it.isNotEmpty() }.forEach { kv ->
                    arr.put(JSONObject().put("url", originUrl).put("cookie", kv))
                }
                applyCookies(cm, JSONObject().put("set", arr), originUrl, deadlineMs = null)
                importedCookies = arr.length()
            }
        }
        val args = JSONObject().apply {
            payload.optJSONObject("localStorage")?.let { put("localStorage", it) }
            payload.optJSONObject("sessionStorage")?.let { put("sessionStorage", it) }
        }
        return withSessionLock(session, actionLabel = "正在恢复登录态…") {
            val res = callAgentOp(session, "stateImport", args, timeoutMs = 5_000L)
            res.put("sessionId", session.id)
                .put("url", session.currentUrl)
                .put("cookiesImported", importedCookies)
        }
    }

    val extraOrigins = LinkedHashSet<String>()
    spec.optJSONArray("origins")?.let { arr ->
        for (i in 0 until arr.length()) {
            val o = arr.optString(i).trim()
            if (o.startsWith("http://", true) || o.startsWith("https://", true)) extraOrigins.add(o)
        }
    }

    val stateObj = withSessionLock(session, actionLabel = "正在导出登录态…") {
        val dumped = callAgentOp(session, "stateExport", timeoutMs = 5_000L)
        val targetUrl = dumped.optString("url").ifEmpty { session.currentUrl }
        session.recordVisitedOrigin(targetUrl)

        val allOrigins = LinkedHashSet<String>()
        synchronized(session.visitedOrigins) {
            allOrigins.addAll(session.visitedOrigins)
        }
        allOrigins.addAll(extraOrigins)
        if (targetUrl.startsWith("http://", true) || targetUrl.startsWith("https://", true)) {
            val origin = dumped.optString("origin").takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
            allOrigins.add(origin ?: targetUrl)
        }

        val cm = session.cookieManager()
        cm.flush()
        val rawCurrentCookies = if (targetUrl.isNotEmpty()) cm.getCookie(targetUrl).orEmpty() else ""
        val cookieEntries = JSONArray()
        val dedupe = HashSet<String>()
        val originsArr = JSONArray()

        for (orig in allOrigins) {
            originsArr.put(orig)
            val raw = cm.getCookie(orig).orEmpty()
            if (raw.isNotEmpty()) {
                raw.split(';').map { it.trim() }.filter { it.isNotEmpty() }.forEach { pair ->
                    val key = "$orig|$pair"
                    if (dedupe.add(key)) {
                        cookieEntries.put(JSONObject().put("url", orig).put("cookie", pair))
                    }
                }
            }
        }
        if (rawCurrentCookies.isNotEmpty() && targetUrl.isNotEmpty()) {
            rawCurrentCookies.split(';').map { it.trim() }.filter { it.isNotEmpty() }.forEach { pair ->
                val baseOrigin = dumped.optString("origin").ifEmpty { targetUrl }
                val key = "$baseOrigin|$pair"
                if (dedupe.add(key)) {
                    cookieEntries.put(JSONObject().put("url", targetUrl).put("cookie", pair))
                }
            }
        }
        dumped.apply {
            put("origins", originsArr)
            put("cookieHeader", rawCurrentCookies)
            put("cookies", cookieEntries)
            put("exportedAtMs", System.currentTimeMillis())
        }
    }
    var savedGuestPath: String? = null
    var savedHostPath: String? = null
    if (statePath != null) {
        val outFile = MediaPathResolver.resolveOutputFile(context, statePath, "browser_state_${session.id}.json")
        outFile.writeText(stateObj.toString(2), Charsets.UTF_8)
        savedGuestPath = MediaPathResolver.toGuestPath(context, outFile)
        savedHostPath = outFile.absolutePath
    }
    return JSONObject().apply {
        put("sessionId", session.id)
        put("exported", true)
        put("originCount", stateObj.optJSONArray("origins")?.length() ?: 0)
        put("cookieCount", stateObj.optJSONArray("cookies")?.length() ?: 0)
        savedGuestPath?.let { put("path", it) }
        savedHostPath?.let { put("hostPath", it) }
        put("state", stateObj)
    }
}

internal fun HeadlessBrowserEngine.routeImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val routeAction = spec.optString("routeAction").trim().lowercase(Locale.US).ifEmpty {
        when {
            spec.optBoolean("clear", false) -> "clear"
            spec.optString("pattern").isNotBlank() -> "add"
            else -> "list"
        }
    }
    val pattern = spec.optString("pattern").trim()
    synchronized(session.routeRules) {
        when (routeAction) {
            "clear" -> session.routeRules.clear()
            "remove", "unroute" -> {
                val id = spec.optString("routeId").trim()
                session.routeRules.removeAll { (id.isNotEmpty() && it.id == id) || (pattern.isNotEmpty() && it.pattern == pattern) }
            }
            "add", "mock", "set" -> {
                if (pattern.isEmpty()) {
                    throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "route(add) 需要提供 pattern 参数（URL 子串、通配符 * 或 re:正则）。"))
                }
                val rule = BrowserRouteRule(
                    id = "rt_${UUID.randomUUID().toString().replace("-", "").take(6)}",
                    pattern = pattern,
                    method = spec.optString("method").trim().takeIf { it.isNotEmpty() },
                    status = spec.optInt("status", 200).coerceIn(100, 599),
                    contentType = spec.optString("contentType").trim().ifEmpty { "application/json" },
                    body = if (spec.has("body") && !spec.isNull("body")) spec.optString("body") else "",
                    headers = parseHeaders(spec.optJSONObject("headers")),
                    abort = spec.optBoolean("abort", false),
                )
                session.routeRules.removeAll { it.pattern == rule.pattern && it.method.equals(rule.method, ignoreCase = true) }
                session.routeRules.add(rule)
            }
        }
        session.hasRouteRules = session.routeRules.isNotEmpty()
        val arr = JSONArray()
        for (r in session.routeRules) arr.put(r.toJson())
        session.touch()
        return JSONObject().apply {
            put("sessionId", session.id)
            put("count", arr.length())
            put("routes", arr)
        }
    }
}

internal fun HeadlessBrowserEngine.consoleImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val level = spec.optString("level").trim().lowercase(Locale.US)
    val filter = spec.optString("filter").trim().lowercase(Locale.US)
    val clear = spec.optBoolean("clear", false)
    val limit = spec.optInt("limit", 100).coerceIn(1, MAX_CONSOLE_LOG)
    val items = synchronized(session.consoleLog) {
        val snap = session.consoleLog.toList()
        if (clear) session.consoleLog.clear()
        snap.filter { entry ->
            val lOk = level.isEmpty() || level == "all" || entry.optString("level").equals(level, ignoreCase = true)
            val fOk = filter.isEmpty() || entry.optString("message").lowercase(Locale.US).contains(filter)
            lOk && fOk
        }.takeLast(limit)
    }
    session.touch()
    return JSONObject().apply {
        put("sessionId", session.id)
        put("count", items.size)
        put("console", JSONArray(items))
    }
}

internal fun HeadlessBrowserEngine.offlineImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val offline = spec.optBoolean("offline", true)
    session.offline = offline
    val latch = CountDownLatch(1)
    mainHandler.post {
        try {
            if (!session.destroyed && !session.renderProcessGone) {
                session.webView.setNetworkAvailable(!offline)
                session.webView.settings.cacheMode = if (offline) {
                    WebSettings.LOAD_CACHE_ONLY
                } else {
                    WebSettings.LOAD_DEFAULT
                }
            }
        } finally {
            latch.countDown()
        }
    }
    latch.await(1_500L, TimeUnit.MILLISECONDS)
    session.touch()
    return JSONObject().apply {
        put("sessionId", session.id)
        put("offline", offline)
    }
}

/**
 * Multi-step sequential batch execution (`batch`): executes up to 20 browser sub-actions in a
 * single LLM tool call, propagating `sessionId` across steps, suppressing intermediate auto-diffs
 * for maximum speed, and stopping early on error when `bail=true`.
 */
internal fun HeadlessBrowserEngine.batchImpl(context: Context, spec: JSONObject): JSONObject {
    requireBackgroundThread("batch")
    val stepsArr = spec.optJSONArray("steps")
    if (stepsArr == null || stepsArr.length() == 0) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "batch 需要提供非空的 steps 数组（每项包含 action 和参数）。"))
    }
    if (stepsArr.length() > 20) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "batch 单次最多支持 20 步操作。"))
    }
    val bail = spec.optBoolean("bail", true)
    var currentSessionId = spec.optString("sessionId").trim()
    val results = JSONArray()
    var succeeded = 0
    var failed = 0
    var bailedAt = -1
    val lastIdx = stepsArr.length() - 1

    for (i in 0 until stepsArr.length()) {
        val rawStep = stepsArr.optJSONObject(i) ?: continue
        val stepAction = rawStep.optString("action").trim().lowercase(Locale.US)
        if (stepAction.isEmpty() || stepAction == "batch" || stepAction == "request_user") {
            failed++
            results.put(
                JSONObject()
                    .put("index", i)
                    .put("action", stepAction)
                    .put("ok", false)
                    .put("error", if (stepAction.isEmpty()) "missing action" else "unsupported nested batch action: $stepAction"),
            )
            if (bail) {
                bailedAt = i
                break
            }
            continue
        }
        val stepSpec = JSONObject(rawStep.toString())
        if (stepSpec.optString("sessionId").isBlank() && currentSessionId.isNotEmpty() && stepAction != "open") {
            stepSpec.put("sessionId", currentSessionId)
        }
        // Suppress expensive intermediate snapshot diffs unless explicitly requested on that step.
        if (i < lastIdx && !stepSpec.has("includeDiff")) {
            stepSpec.put("_suppressAutoDiff", true)
        }
        val stepOutcome = runCatching {
            when (stepAction) {
                "open" -> openImpl(context, stepSpec)
                "snapshot" -> snapshotImpl(stepSpec)
                "click" -> clickImpl(stepSpec)
                "hover" -> hoverImpl(stepSpec)
                "check" -> checkUncheckImpl(stepSpec, wantChecked = true)
                "uncheck" -> checkUncheckImpl(stepSpec, wantChecked = false)
                "type" -> typeImpl(stepSpec)
                "fill_form" -> fillFormImpl(stepSpec)
                "select" -> selectImpl(stepSpec)
                "press_key" -> pressKeyImpl(stepSpec)
                "drag" -> dragImpl(stepSpec)
                "scroll" -> scrollImpl(stepSpec)
                "wait" -> waitImpl(stepSpec)
                "back" -> navigateHistoryImpl(stepSpec, "back")
                "forward" -> navigateHistoryImpl(stepSpec, "forward")
                "reload" -> navigateHistoryImpl(stepSpec, "reload")
                "eval" -> evalImpl(stepSpec)
                "extract" -> extractImpl(stepSpec)
                "screenshot" -> screenshotImpl(context, stepSpec)
                "pdf" -> pdfImpl(context, stepSpec)
                "download" -> downloadImpl(context, stepSpec)
                "downloads" -> downloadsImpl(context, stepSpec)
                "upload" -> uploadImpl(context, stepSpec)
                "handle_dialog" -> handleDialogImpl(stepSpec)
                "network" -> networkImpl(stepSpec)
                "console" -> consoleImpl(stepSpec)
                "cookies" -> cookiesImpl(stepSpec)
                "storage" -> storageImpl(stepSpec)
                "state" -> stateImpl(context, stepSpec)
                "route" -> routeImpl(stepSpec)
                "offline" -> offlineImpl(stepSpec)
                "tab" -> tabImpl(context, stepSpec)
                "sessions" -> listSessions()
                "close" -> close(stepSpec)
                else -> throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "未知 batch 子动作：$stepAction"))
            }
        }
        if (stepOutcome.isSuccess) {
            val resObj = stepOutcome.getOrThrow()
            val sid = resObj.optString("sessionId").trim()
            if (sid.isNotEmpty()) currentSessionId = sid
            val softFail = (resObj.has("clicked") && !resObj.optBoolean("clicked", true)) ||
                (resObj.has("typed") && !resObj.optBoolean("typed", true)) ||
                (resObj.has("selected") && !resObj.optBoolean("selected", true)) ||
                (resObj.has("dragged") && !resObj.optBoolean("dragged", true)) ||
                (resObj.has("matched") && !resObj.optBoolean("matched", true)) ||
                (resObj.has("ok") && !resObj.optBoolean("ok", true))
            if (softFail) {
                failed++
                results.put(
                    JSONObject()
                        .put("index", i)
                        .put("action", stepAction)
                        .put("ok", false)
                        .put("result", resObj),
                )
                if (bail) {
                    bailedAt = i
                    break
                }
            } else {
                succeeded++
                results.put(
                    JSONObject()
                        .put("index", i)
                        .put("action", stepAction)
                        .put("ok", true)
                        .put("result", resObj),
                )
            }
        } else {
            failed++
            val err = stepOutcome.exceptionOrNull()
            results.put(
                JSONObject()
                    .put("index", i)
                    .put("action", stepAction)
                    .put("ok", false)
                    .put("error", err?.message ?: err?.javaClass?.simpleName ?: "step failed"),
            )
            if (bail) {
                bailedAt = i
                break
            }
        }
    }

    return JSONObject().apply {
        if (currentSessionId.isNotEmpty()) put("sessionId", currentSessionId)
        put("ok", failed == 0)
        put("completedSteps", succeeded)
        put("failedSteps", failed)
        put("totalSteps", stepsArr.length())
        if (bailedAt >= 0) put("bailedAt", bailedAt)
        put("results", results)
    }
}

/**
 * First-class multi-tab controller (`tab`): `list` / `new` / `switch` / `close`.
 */
internal fun HeadlessBrowserEngine.tabImpl(context: Context, spec: JSONObject): JSONObject {
    requireBackgroundThread("tab")
    val tabAction = spec.optString("tabAction").trim().lowercase(Locale.US).ifEmpty {
        when {
            spec.optString("url").isNotBlank() -> "new"
            spec.optString("targetSessionId").isNotBlank() || spec.has("tabIndex") -> "switch"
            else -> "list"
        }
    }
    pruneIdleSessions()
    val ordered = sessions.values
        .filter { !it.destroyed && !it.renderProcessGone }
        .sortedBy { it.createdAtMs }

    fun resolveTargetTab(): BrowserSession? {
        val explicitId = spec.optString("targetSessionId").trim()
            .ifEmpty { spec.optString("sessionId").trim() }
        if (explicitId.isNotEmpty()) {
            return sessions[explicitId]?.takeUnless { it.destroyed || it.renderProcessGone }
        }
        if (spec.has("tabIndex") && !spec.isNull("tabIndex")) {
            val idx = spec.optInt("tabIndex", -1)
            if (idx in ordered.indices) return ordered[idx]
        }
        return null
    }

    return when (tabAction) {
        "new", "open", "create" -> {
            val openSpec = JSONObject(spec.toString()).apply {
                remove("sessionId")
                remove("tabAction")
                if (optString("url").isBlank() && optString("html").isBlank() && optString("htmlPath").isBlank()) {
                    put("url", "about:blank")
                }
            }
            val opened = openImpl(context, openSpec)
            opened.put("tabAction", "new")
        }
        "switch", "select", "activate" -> {
            val target = resolveTargetTab()
                ?: throw DeviceActionException(DeviceDenial(DeviceDenial.NOT_FOUND, "找不到要切换的标签页（请提供 targetSessionId 或有效的 tabIndex）。"))
            lastActiveSessionId = target.id
            activeOverlaySessionId = target.id
            blankTabActive = false
            target.touch()
            publishUiState()
            JSONObject().apply {
                put("tabAction", "switch")
                put("sessionId", target.id)
                put("url", target.currentUrl)
                put("title", target.title)
                put("activeSessionId", target.id)
                put("tabCount", ordered.size)
            }
        }
        "close", "remove" -> {
            val target = resolveTargetTab() ?: resolveActiveSessionOrNull()
                ?: throw DeviceActionException(DeviceDenial(DeviceDenial.NOT_FOUND, "当前没有可关闭的标签页。"))
            val closed = destroySession(target.id)
            JSONObject().apply {
                put("tabAction", "close")
                put("closedSessionId", target.id)
                put("closed", closed)
                lastActiveSessionId?.let { put("activeSessionId", it) }
                put("remainingTabs", sessions.values.count { !it.destroyed && !it.renderProcessGone })
            }
        }
        else -> {
            val res = listSessions()
            res.put("tabAction", "list")
            lastActiveSessionId?.let { res.put("activeSessionId", it) }
            res
        }
    }
}
