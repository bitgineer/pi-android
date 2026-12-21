package app.pi.bridge

import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.webkit.WebSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Advanced Agent & Headless browser operations for [HeadlessBrowserEngine]:
 *  - Built-in `document_start` runtime script: lightweight stealth patches, `fetch`/`XHR`
 *    response capture (status, headers, body preview), and `blob:` download bridge.
 *  - Modifier key combo parser (`Control+a`, `Meta+k`, `Shift+Enter`, `Alt+ArrowLeft`, etc.).
 *  - Local/LAN self-signed SSL host classifier.
 *  - `drag` (HTML5 DnD + Pointer/Mouse interpolated drag + native Android `MotionEvent` drag).
 *  - `fill_form` (single-turn batch form filling).
 *  - `handle_dialog` (configurable alert/confirm/prompt/beforeunload policy).
 *  - `storage` (`localStorage` / `sessionStorage` get/set/remove/clear).
 *  - `state` (Playwright-style cookies + storage auth state export/import).
 *  - `route` (network request mock/abort interception rules).
 *  - `console` (dedicated console inspection & clearing).
 *  - `offline` (offline network simulation toggle).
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
    var mainToken = parts.last()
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
 * Builds the lightweight `document_start` runtime script installed on every browser session:
 *  1. Optional stealth patches (`navigator.webdriver = undefined`, `window.chrome` shape).
 *  2. Non-invasive `fetch` + `XMLHttpRequest` response capture (status, content-type, duration,
 *     redacted response headers, and bounded text/JSON body preview) sent via `WebMessageListener`.
 *  3. `window.__piFetchBlobDownload(blobUrl, filename, mimeType, fromUser)` for extracting
 *     WebView-internal `blob:` download payloads safely into Kotlin.
 */
internal fun buildBrowserRuntimeInitScript(
    bridgeName: String,
    secret: String,
    stealth: Boolean,
): String {
    val secretQ = JSONObject.quote(secret)
    val stealthJs = if (stealth) {
        """
        try {
          Object.defineProperty(navigator, 'webdriver', { get: () => undefined, configurable: true });
        } catch (_) {}
        try {
          if (!window.chrome) {
            Object.defineProperty(window, 'chrome', {
              value: { runtime: {}, loadTimes: () => ({}), csi: () => ({}) },
              configurable: true,
              writable: true,
            });
          }
        } catch (_) {}
        try {
          if (!navigator.languages || navigator.languages.length === 0) {
            Object.defineProperty(navigator, 'languages', { get: () => ['zh-CN', 'zh', 'en-US', 'en'], configurable: true });
          }
        } catch (_) {}
        """.trimIndent()
    } else {
        ""
    }
    return """
        (() => {
          if (window.__piRuntimeInstalled) return;
          window.__piRuntimeInstalled = true;
          const __SECRET = $secretQ;
          const __post = (obj) => {
            try {
              const b = window.$bridgeName;
              if (b && typeof b.postMessage === 'function') {
                b.postMessage(JSON.stringify(Object.assign({ secret: __SECRET }, obj)));
              }
            } catch (_) {}
          };
          $stealthJs

          const __isTextLike = (ct) => {
            const c = String(ct || '').toLowerCase();
            return c.includes('json') || c.includes('text/') || c.includes('xml') || c.includes('javascript') || c.includes('x-www-form-urlencoded');
          };
          const __redactHeaders = (pairs) => {
            const out = {};
            let n = 0;
            for (const [k, v] of pairs) {
              if (n >= 20) break;
              const lk = String(k || '').toLowerCase();
              if (!lk) continue;
              out[k] = (lk === 'set-cookie' || lk === 'authorization' || lk === 'cookie' || lk === 'proxy-authorization' || lk === 'x-api-key')
                ? '<redacted>'
                : String(v || '').slice(0, 200);
              n++;
            }
            return out;
          };

          // Lightweight fetch response observer
          try {
            const origFetch = window.fetch;
            if (typeof origFetch === 'function') {
              window.fetch = function(input, init) {
                const start = Date.now();
                const reqUrl = typeof input === 'string' ? input : (input && input.url ? input.url : String(input || ''));
                const method = String((init && init.method) || (input && input.method) || 'GET').toUpperCase();
                return origFetch.apply(this, arguments).then((resp) => {
                  try {
                    const ct = resp.headers ? (resp.headers.get('content-type') || '') : '';
                    const hdrs = resp.headers ? __redactHeaders(resp.headers.entries()) : {};
                    const emit = (preview) => __post({
                      kind: 'net_resp',
                      transport: 'fetch',
                      url: resp.url || reqUrl,
                      method,
                      status: resp.status,
                      statusText: resp.statusText || '',
                      contentType: ct.slice(0, 120),
                      durationMs: Math.max(0, Date.now() - start),
                      responseHeaders: hdrs,
                      bodyPreview: preview || ''
                    });
                    if (__isTextLike(ct) && resp.clone) {
                      resp.clone().text().then((t) => emit(String(t || '').slice(0, 4096))).catch(() => emit(''));
                    } else {
                      emit('');
                    }
                  } catch (_) {}
                  return resp;
                }, (err) => {
                  try {
                    __post({
                      kind: 'net_resp',
                      transport: 'fetch',
                      url: reqUrl,
                      method,
                      status: 0,
                      error: String(err && err.message ? err.message : err).slice(0, 200),
                      durationMs: Math.max(0, Date.now() - start)
                    });
                  } catch (_) {}
                  throw err;
                });
              };
            }
          } catch (_) {}

          // Lightweight XHR response observer
          try {
            const origOpen = XMLHttpRequest.prototype.open;
            const origSend = XMLHttpRequest.prototype.send;
            XMLHttpRequest.prototype.open = function(method, url) {
              this.__piMethod = String(method || 'GET').toUpperCase();
              this.__piUrl = String(url || '');
              return origOpen.apply(this, arguments);
            };
            XMLHttpRequest.prototype.send = function() {
              const start = Date.now();
              this.addEventListener('loadend', () => {
                try {
                  const ct = this.getResponseHeader ? (this.getResponseHeader('content-type') || '') : '';
                  let preview = '';
                  if (__isTextLike(ct) && (this.responseType === '' || this.responseType === 'text')) {
                    preview = String(this.responseText || '').slice(0, 4096);
                  }
                  __post({
                    kind: 'net_resp',
                    transport: 'xhr',
                    url: this.responseURL || this.__piUrl || '',
                    method: this.__piMethod || 'GET',
                    status: this.status || 0,
                    statusText: this.statusText || '',
                    contentType: ct.slice(0, 120),
                    durationMs: Math.max(0, Date.now() - start),
                    bodyPreview: preview
                  });
                } catch (_) {}
              }, { once: true });
              return origSend.apply(this, arguments);
            };
          } catch (_) {}

          // WebView-internal blob: download extractor
          window.__piFetchBlobDownload = async (blobUrl, filename, mimeType, fromUser) => {
            try {
              const resp = await fetch(blobUrl);
              const blob = await resp.blob();
              if (blob.size > $MAX_INLINE_DOWNLOAD_BYTES) {
                __post({ kind: 'blob_download', url: blobUrl, filename: filename || '', mimeType: mimeType || blob.type || '', fromUser: Boolean(fromUser), error: 'Blob size exceeds 32MB limit.' });
                return;
              }
              const buf = await blob.arrayBuffer();
              const bytes = new Uint8Array(buf);
              let bin = '';
              const chunk = 0x8000;
              for (let i = 0; i < bytes.length; i += chunk) {
                bin += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
              }
              __post({
                kind: 'blob_download',
                url: blobUrl,
                filename: filename || '',
                mimeType: mimeType || blob.type || 'application/octet-stream',
                fromUser: Boolean(fromUser),
                base64: btoa(bin)
              });
            } catch (e) {
              __post({ kind: 'blob_download', url: blobUrl, filename: filename || '', mimeType: mimeType || '', fromUser: Boolean(fromUser), error: String(e && e.message ? e.message : e) });
            }
          };

          // Catch <a download href="blob:..."> clicks before WebView drops blob download attributes
          document.addEventListener('click', (ev) => {
            try {
              const a = ev.target && ev.target.closest ? ev.target.closest('a[download]') : null;
              if (!a) return;
              const href = a.getAttribute('href') || '';
              if (href.startsWith('blob:')) {
                ev.preventDefault();
                window.__piFetchBlobDownload(href, a.getAttribute('download') || '', '', false);
              }
            } catch (_) {}
          }, true);
        })();
    """.trimIndent()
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
                    try {
                        session.webView.dispatchTouchEvent(ev)
                    } finally {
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

// ------------------------------------------------ New Agent Actions ----

internal fun HeadlessBrowserEngine.dragImpl(spec: JSONObject): JSONObject {
    requireBackgroundThread("drag")
    val session = requireSession(spec.optString("sessionId"))
    val srcRef = normalizeBrowserRef(spec.optString("ref").ifEmpty { spec.optString("sourceRef") })
    val srcSel = spec.optString("selector").trim().ifEmpty { spec.optString("sourceSelector").trim() }.takeIf { it.isNotEmpty() }
    val dstRef = normalizeBrowserRef(spec.optString("targetRef"))
    val dstSel = spec.optString("targetSelector").trim().takeIf { it.isNotEmpty() }
    val hasCoords = spec.has("fromX") && spec.has("fromY") && spec.has("toX") && spec.has("toY")
    if (srcRef == null && srcSel == null && !hasCoords) {
        throw DeviceActionException(
            DeviceDenial(DeviceDenial.BAD_REQUEST, "drag 需要提供 (ref/selector + targetRef/targetSelector) 或 (fromX, fromY, toX, toY)。"),
        )
    }
    val nativeTouch = spec.optBoolean("nativeTouch", false)
    val steps = spec.optInt("steps", 12).coerceIn(4, 40)
    val waitMs = spec.optLong("waitMs", 220L).coerceIn(0L, 15_000L)
    val coordSpace = spec.optString("coordSpace").trim().takeIf { it.isNotEmpty() }

    return withSessionLock(session, actionLabel = "正在拖拽页面元素…") {
        val beforeUrl = session.currentUrl
        val beforeTitle = session.title
        val beforeDialogs = synchronized(session.dialogLog) { session.dialogLog.size }
        val vpMeta = parseJson(
            evalJsSync(
                session,
                "JSON.stringify({ vw: window.innerWidth || document.documentElement.clientWidth || ${session.width}, vh: window.innerHeight || document.documentElement.clientHeight || ${session.height} })",
                2_000L,
            ),
        )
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

        val res: JSONObject = if (nativeTouch && hasCoords) {
            dispatchNativeWebViewDrag(session, sx, sy, ex, ey, liveVw.toDouble(), liveVh.toDouble(), steps)
            JSONObject().put("dragged", true).put("nativeTouch", true)
                .put("fromX", Math.round(sx)).put("fromY", Math.round(sy))
                .put("toX", Math.round(ex)).put("toY", Math.round(ey))
        } else {
            val resolveSrc = if (srcRef != null || srcSel != null) buildTargetResolveJs(srcRef, srcSel) else "let el = document.elementFromPoint($sx, $sy); let __ox = 0, __oy = 0, __resolveReason = 'no_source', __resolveHint = '';"
            val resolveDst = if (dstRef != null || dstSel != null) {
                buildTargetResolveJs(dstRef, dstSel)
                    .replace("let el ", "let dstEl ")
                    .replace("el =", "dstEl =")
                    .replace("let __ox", "let __dox")
                    .replace("__ox =", "__dox =")
                    .replace("let __oy", "let __doy")
                    .replace("__oy =", "__doy =")
                    .replace("let __frame", "let __dframe")
                    .replace("__frame =", "__dframe =")
                    .replace("let __rebound", "let __drebound")
                    .replace("__rebound =", "__drebound =")
                    .replace("let __resolveReason", "let __dReason")
                    .replace("__resolveReason =", "__dReason =")
                    .replace("let __resolveHint", "let __dHint")
                    .replace("__resolveHint =", "__dHint =")
            } else {
                "let dstEl = document.elementFromPoint($ex, $ey); let __dox = 0, __doy = 0, __dReason = 'no_target', __dHint = '';"
            }
            val dragScript = """
                (() => {
                  $resolveSrc
                  if (!el) return JSON.stringify({ dragged: false, reason: __resolveReason, hint: __resolveHint });
                  if (typeof el.scrollIntoView === 'function') el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
                  const sr = el.getBoundingClientRect();
                  const sx = ${if (hasCoords && srcRef == null && srcSel == null) sx else "sr.left + sr.width * 0.5"};
                  const sy = ${if (hasCoords && srcRef == null && srcSel == null) sy else "sr.top + sr.height * 0.5"};
                  $resolveDst
                  if (dstEl && typeof dstEl.scrollIntoView === 'function') dstEl.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
                  const dr = dstEl ? dstEl.getBoundingClientRect() : null;
                  const ex = ${if (dstRef != null || dstSel != null) "dr ? (dr.left + dr.width * 0.5) : $ex" else "$ex"};
                  const ey = ${if (dstRef != null || dstSel != null) "dr ? (dr.top + dr.height * 0.5) : $ey" else "$ey"};
                  if (${if (nativeTouch) "true" else "false"}) {
                    return JSON.stringify({ needNativeDrag: true, sx: __ox + sx, sy: __oy + sy, ex: __dox + ex, ey: __doy + ey });
                  }
                  const win = (el.ownerDocument && el.ownerDocument.defaultView) || window;
                  const PtrEvt = win.PointerEvent || win.MouseEvent || MouseEvent;
                  const MouseEvt = win.MouseEvent || MouseEvent;
                  const dt = typeof DataTransfer !== 'undefined' ? new DataTransfer() : null;
                  const mkDrag = (type, x, y) => {
                    try {
                      return new DragEvent(type, { bubbles: true, cancelable: true, composed: true, clientX: x, clientY: y, dataTransfer: dt });
                    } catch (_) {
                      const e = new MouseEvt(type, { bubbles: true, cancelable: true, composed: true, clientX: x, clientY: y });
                      if (dt) try { Object.defineProperty(e, 'dataTransfer', { value: dt }); } catch (_) {}
                      return e;
                    }
                  };
                  el.dispatchEvent(new PtrEvt('pointerdown', { bubbles: true, cancelable: true, composed: true, clientX: sx, clientY: sy, button: 0, buttons: 1, pointerId: 1, pointerType: 'mouse' }));
                  el.dispatchEvent(new MouseEvt('mousedown', { bubbles: true, cancelable: true, composed: true, clientX: sx, clientY: sy, button: 0, buttons: 1 }));
                  el.dispatchEvent(mkDrag('dragstart', sx, sy));
                  const steps = $steps;
                  for (let i = 1; i <= steps; i++) {
                    const t = i / steps;
                    const cx = sx + (ex - sx) * t;
                    const cy = sy + (ey - sy) * t;
                    const over = document.elementFromPoint ? (document.elementFromPoint(cx, cy) || dstEl || el) : (dstEl || el);
                    over.dispatchEvent(new PtrEvt('pointermove', { bubbles: true, cancelable: true, composed: true, clientX: cx, clientY: cy, button: 0, buttons: 1, pointerId: 1, pointerType: 'mouse' }));
                    over.dispatchEvent(new MouseEvt('mousemove', { bubbles: true, cancelable: true, composed: true, clientX: cx, clientY: cy, button: 0, buttons: 1 }));
                    if (i === steps) {
                      over.dispatchEvent(mkDrag('dragenter', cx, cy));
                      over.dispatchEvent(mkDrag('dragover', cx, cy));
                    }
                  }
                  const dropTarget = dstEl || (document.elementFromPoint ? document.elementFromPoint(ex, ey) : null) || el;
                  dropTarget.dispatchEvent(mkDrag('drop', ex, ey));
                  el.dispatchEvent(mkDrag('dragend', ex, ey));
                  dropTarget.dispatchEvent(new PtrEvt('pointerup', { bubbles: true, cancelable: true, composed: true, clientX: ex, clientY: ey, button: 0, buttons: 0, pointerId: 1, pointerType: 'mouse' }));
                  dropTarget.dispatchEvent(new MouseEvt('mouseup', { bubbles: true, cancelable: true, composed: true, clientX: ex, clientY: ey, button: 0, buttons: 0 }));
                  return JSON.stringify({ dragged: true, fromX: Math.round(sx), fromY: Math.round(sy), toX: Math.round(ex), toY: Math.round(ey) });
                })()
            """.trimIndent()
            val raw = parseJson(evalJsSync(session, dragScript, 6_000L))
            if (raw.optBoolean("needNativeDrag", false)) {
                val nsx = raw.optDouble("sx", sx)
                val nsy = raw.optDouble("sy", sy)
                val nex = raw.optDouble("ex", ex)
                val ney = raw.optDouble("ey", ey)
                dispatchNativeWebViewDrag(session, nsx, nsy, nex, ney, liveVw.toDouble(), liveVh.toDouble(), steps)
                JSONObject().put("dragged", true).put("nativeTouch", true)
                    .put("fromX", Math.round(nsx)).put("fromY", Math.round(nsy))
                    .put("toX", Math.round(nex)).put("toY", Math.round(ney))
            } else {
                raw
            }
        }
        if (waitMs > 0L) awaitSessionPause(session, waitMs)
        waitRafSettle(session)
        attachPostActionFeedback(session, res, beforeUrl, beforeTitle, beforeDialogs, res.optBoolean("dragged", false))
    }
}

/**
 * Batch form filling (`fill_form`): fills multiple textbox/select/checkbox/radio fields in a
 * single tool call, saving multiple LLM round-trips.
 */
internal fun HeadlessBrowserEngine.fillFormImpl(spec: JSONObject): JSONObject {
    requireBackgroundThread("fillForm")
    val session = requireSession(spec.optString("sessionId"))
    val fields = spec.optJSONArray("fields")
    if (fields == null || fields.length() == 0) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "fill_form 需要提供非空的 fields 数组。"))
    }
    val submit = spec.optBoolean("submit", false)
    val results = JSONArray()
    var succeeded = 0
    var failed = 0
    for (i in 0 until fields.length()) {
        val f = fields.optJSONObject(i) ?: continue
        val fRef = f.optString("ref").trim()
        val fSel = f.optString("selector").trim()
        val fType = f.optString("type").trim().lowercase(Locale.US)
        val itemSpec = JSONObject().apply {
            put("sessionId", session.id)
            if (fRef.isNotEmpty()) put("ref", fRef)
            if (fSel.isNotEmpty()) put("selector", fSel)
            put("waitMs", 40L)
        }
        val itemResult = runCatching {
            when {
                fType == "checkbox" || fType == "radio" || fType == "switch" || f.has("checked") -> {
                    val want = f.optBoolean("checked", true)
                    checkUncheckImpl(itemSpec, wantChecked = want)
                }
                fType == "select" || fType == "combobox" || f.has("label") -> {
                    if (f.has("value") && !f.isNull("value")) itemSpec.put("value", f.optString("value"))
                    if (f.has("label") && !f.isNull("label")) itemSpec.put("label", f.optString("label"))
                    if (f.has("text") && !f.isNull("text")) itemSpec.put("text", f.optString("text"))
                    selectImpl(itemSpec)
                }
                else -> {
                    val v = when {
                        f.has("value") && !f.isNull("value") -> f.optString("value")
                        f.has("text") && !f.isNull("text") -> f.optString("text")
                        else -> ""
                    }
                    itemSpec.put("text", v)
                    itemSpec.put("clear", f.optBoolean("clear", true))
                    if (submit && i == fields.length() - 1) itemSpec.put("submit", true)
                    typeImpl(itemSpec)
                }
            }
        }.getOrElse { err ->
            JSONObject().put("ok", false).put("error", err.message ?: err::class.java.simpleName)
        }
        val ok = itemResult.optBoolean("typed", false) ||
            itemResult.optBoolean("selected", false) ||
            itemResult.optBoolean("ok", false)
        if (ok) succeeded++ else failed++
        results.put(
            JSONObject().apply {
                put("index", i)
                if (fRef.isNotEmpty()) put("ref", fRef)
                if (fSel.isNotEmpty()) put("selector", fSel)
                put("ok", ok)
                itemResult.optString("reason").takeIf { it.isNotEmpty() }?.let { put("reason", it) }
                itemResult.optString("error").takeIf { it.isNotEmpty() }?.let { put("error", it) }
            },
        )
    }
    return JSONObject().apply {
        put("sessionId", session.id)
        put("ok", failed == 0)
        put("filledCount", succeeded)
        put("failedCount", failed)
        put("results", results)
        put("url", session.currentUrl)
        put("title", session.title)
    }
}

internal fun HeadlessBrowserEngine.handleDialogImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val rawAction = spec.optString("dialogAction").trim()
        .ifEmpty { spec.optString("accept").trim().takeIf { it.isNotEmpty() }?.let { if (it == "false") "dismiss" else "accept" } ?: "" }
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
        "sessionStorage"
    } else {
        "localStorage"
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
    val qKey = if (key != null) JSONObject.quote(key) else "null"
    val qVal = if (value != null) JSONObject.quote(value) else "null"
    val entriesJson = entries?.toString() ?: "null"

    val script = """
        (() => {
          const st = window.$storageType;
          const op = ${JSONObject.quote(op)};
          const k = $qKey;
          const v = $qVal;
          const batch = $entriesJson;
          if (!st) return JSON.stringify({ ok: false, error: '$storageType unavailable on current origin' });
          if (op === 'clear') {
            st.clear();
          } else if (op === 'remove') {
            if (k !== null) st.removeItem(k);
          } else if (op === 'set') {
            if (batch && typeof batch === 'object') {
              for (const [bk, bv] of Object.entries(batch)) {
                st.setItem(bk, String(bv));
              }
            }
            if (k !== null && v !== null) st.setItem(k, v);
          }
          if (op === 'get' && k !== null) {
            return JSON.stringify({ ok: true, origin: location.origin, storageType: '$storageType', key: k, value: st.getItem(k) });
          }
          const dump = {};
          for (let i = 0; i < st.length; i++) {
            const sk = st.key(i);
            if (sk !== null) dump[sk] = st.getItem(sk);
          }
          return JSON.stringify({ ok: true, origin: location.origin, storageType: '$storageType', count: Object.keys(dump).length, entries: dump });
        })()
    """.trimIndent()
    return withSessionLock(session, actionLabel = "正在读写站点存储…") {
        val res = parseJson(evalJsSync(session, script, 5_000L))
        res.put("sessionId", session.id)
    }
}

/**
 * Playwright-style auth state export/import (`state`): persists or restores cookies +
 * `localStorage` + `sessionStorage` for the current origin (inline JSON or workspace file).
 */
internal fun HeadlessBrowserEngine.stateImpl(context: Context, spec: JSONObject): JSONObject {
    requireBackgroundThread("state")
    val session = requireSession(spec.optString("sessionId"))
    val stateAction = spec.optString("stateAction").trim().lowercase(Locale.US).ifEmpty {
        if (spec.has("state") || spec.optString("statePath").isNotBlank() && spec.optBoolean("import", false)) "import" else "export"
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
        if (cookiesArr != null && cookiesArr.length() > 0) {
            val cookieSpec = JSONObject().put("set", cookiesArr)
            applyCookies(cm, cookieSpec, originUrl, deadlineMs = null)
        } else {
            val cookieHeader = payload.optString("cookieHeader").trim()
            if (cookieHeader.isNotEmpty() && originUrl.isNotEmpty()) {
                val arr = JSONArray()
                cookieHeader.split(';').map { it.trim() }.filter { it.isNotEmpty() }.forEach { kv ->
                    arr.put(JSONObject().put("url", originUrl).put("cookie", kv))
                }
                applyCookies(cm, JSONObject().put("set", arr), originUrl, deadlineMs = null)
            }
        }
        val localObj = payload.optJSONObject("localStorage")
        val sessObj = payload.optJSONObject("sessionStorage")
        val importJs = """
            (() => {
              const ls = ${localObj?.toString() ?: "null"};
              const ss = ${sessObj?.toString() ?: "null"};
              let lsCount = 0, ssCount = 0;
              if (ls && window.localStorage) {
                for (const [k, v] of Object.entries(ls)) { localStorage.setItem(k, String(v)); lsCount++; }
              }
              if (ss && window.sessionStorage) {
                for (const [k, v] of Object.entries(ss)) { sessionStorage.setItem(k, String(v)); ssCount++; }
              }
              return JSON.stringify({ imported: true, localStorageCount: lsCount, sessionStorageCount: ssCount });
            })()
        """.trimIndent()
        return withSessionLock(session, actionLabel = "正在恢复登录态…") {
            val res = parseJson(evalJsSync(session, importJs, 5_000L))
            res.put("sessionId", session.id).put("url", session.currentUrl)
        }
    }

    // Export current origin cookies + localStorage + sessionStorage
    val exportJs = """
        (() => {
          const read = (st) => {
            const out = {};
            if (!st) return out;
            for (let i = 0; i < st.length; i++) {
              const k = st.key(i);
              if (k !== null) out[k] = st.getItem(k);
            }
            return out;
          };
          return JSON.stringify({
            url: location.href,
            origin: location.origin,
            localStorage: read(window.localStorage),
            sessionStorage: read(window.sessionStorage)
          });
        })()
    """.trimIndent()
    val stateObj = withSessionLock(session, actionLabel = "正在导出登录态…") {
        val dumped = parseJson(evalJsSync(session, exportJs, 5_000L))
        val targetUrl = dumped.optString("url").ifEmpty { session.currentUrl }
        val cm = session.cookieManager()
        cm.flush()
        val rawCookies = if (targetUrl.isNotEmpty()) cm.getCookie(targetUrl).orEmpty() else ""
        val cookieEntries = JSONArray()
        if (rawCookies.isNotEmpty()) {
            rawCookies.split(';').map { it.trim() }.filter { it.isNotEmpty() }.forEach { pair ->
                cookieEntries.put(JSONObject().put("url", targetUrl).put("cookie", pair))
            }
        }
        dumped.apply {
            put("cookieHeader", rawCookies)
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
