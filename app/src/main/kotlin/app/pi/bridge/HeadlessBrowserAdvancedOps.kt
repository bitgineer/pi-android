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
 * Builds the hardened `document_start` runtime script installed on every browser session:
 *  1. Optional stealth patches (`navigator.webdriver`, `window.chrome`, `platform`, `maxTouchPoints`,
 *     `languages`, `hardwareConcurrency`, `deviceMemory`, `plugins`, `outerWidth/Height`, `permissions`).
 *  2. Non-invasive `fetch` + `XMLHttpRequest` 2-stage observer (requestBody preview up to 4 KB,
 *     redacted response headers for both fetch and XHR, and up to 64 KB response body capture).
 *  3. CSP-proof Download Engine hooks:
 *     - `URL.createObjectURL` retention map (32 entries) + 15s delayed `URL.revokeObjectURL`.
 *     - 512 KB chunked `WebMessage` streaming (`blob_start` -> `blob_chunk` -> `blob_end`/`blob_error`)
 *       via `window.__piFetchBlobDownload` & `window.__piStreamFetchDownload` (401/403/405 fallback).
 *     - Dual interception (`HTMLAnchorElement.prototype.click` + capture `click` listener) for
 *       `<a download>` links covering `blob:`, `data:`, and `http(s):`.
 */
internal fun buildBrowserRuntimeInitScript(
    bridgeName: String,
    secret: String,
    stealth: Boolean,
    desktop: Boolean = true,
): String {
    val secretQ = JSONObject.quote(secret)
    val platformStr = if (desktop) "Linux x86_64" else "Linux armv8l"
    val maxTouch = if (desktop) 0 else 5
    val stealthJs = if (stealth) {
        """
        try {
          Object.defineProperty(navigator, 'webdriver', { get: () => undefined, configurable: true });
        } catch (_) {}
        try {
          if (!window.chrome) {
            Object.defineProperty(window, 'chrome', {
              value: { runtime: {}, app: { isInstalled: false }, loadTimes: () => ({}), csi: () => ({}) },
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
        try {
          Object.defineProperty(navigator, 'platform', { get: () => '$platformStr', configurable: true });
        } catch (_) {}
        try {
          Object.defineProperty(navigator, 'maxTouchPoints', { get: () => $maxTouch, configurable: true });
        } catch (_) {}
        try {
          if (!navigator.hardwareConcurrency || navigator.hardwareConcurrency < 2) {
            Object.defineProperty(navigator, 'hardwareConcurrency', { get: () => 8, configurable: true });
          }
        } catch (_) {}
        try {
          if (!('deviceMemory' in navigator) || !navigator.deviceMemory) {
            Object.defineProperty(navigator, 'deviceMemory', { get: () => 8, configurable: true });
          }
        } catch (_) {}
        try {
          if (${if (desktop) "true" else "false"} && (!navigator.plugins || navigator.plugins.length === 0)) {
            const __p = [
              { name: 'PDF Viewer', filename: 'internal-pdf-viewer', description: 'Portable Document Format' },
              { name: 'Chrome PDF Viewer', filename: 'internal-pdf-viewer', description: 'Portable Document Format' },
              { name: 'Chromium PDF Viewer', filename: 'internal-pdf-viewer', description: 'Portable Document Format' }
            ];
            Object.defineProperty(navigator, 'plugins', { get: () => __p, configurable: true });
          }
        } catch (_) {}
        try {
          if (!window.outerWidth && window.innerWidth) {
            Object.defineProperty(window, 'outerWidth', { get: () => window.innerWidth, configurable: true });
          }
          if (!window.outerHeight && window.innerHeight) {
            Object.defineProperty(window, 'outerHeight', { get: () => window.innerHeight, configurable: true });
          }
        } catch (_) {}
        try {
          if (navigator.permissions && typeof navigator.permissions.query === 'function') {
            const __origPerm = navigator.permissions.query.bind(navigator.permissions);
            navigator.permissions.query = (params) => {
              if (params && params.name === 'notifications') {
                const st = (typeof Notification !== 'undefined' && Notification.permission) ? Notification.permission : 'default';
                return Promise.resolve({ state: st === 'default' ? 'prompt' : st });
              }
              return __origPerm(params);
            };
          }
        } catch (_) {}
        """.trimIndent()
    } else {
        ""
    }
    return """
        (() => {
          if (window.__piRuntimeInstalled) return;
          try {
            Object.defineProperty(window, '__piRuntimeInstalled', { value: true, configurable: true, enumerable: false });
          } catch (_) {
            window.__piRuntimeInstalled = true;
          }
          const __SECRET = $secretQ;
          const __post = (obj) => {
            try {
              const b = window.$bridgeName;
              if (b && typeof b.postMessage === 'function') {
                b.postMessage(JSON.stringify(Object.assign({ secret: __SECRET }, obj)));
              }
            } catch (_) {}
          };
          const __defHidden = (name, val) => {
            try {
              Object.defineProperty(window, name, { value: val, configurable: true, writable: true, enumerable: false });
            } catch (_) {
              window[name] = val;
            }
          };
          $stealthJs

          const __MAX_CAPTURE_BODY = 65536;
          const __MAX_REQ_BODY = 4096;
          const __STREAM_CHUNK = 512 * 1024;
          const __origFetch = typeof window.fetch === 'function' ? window.fetch.bind(window) : null;

          const __isTextLike = (ct) => {
            const c = String(ct || '').toLowerCase();
            return c.includes('json') || c.includes('text/') || c.includes('xml') || c.includes('javascript') || c.includes('x-www-form-urlencoded') || c.includes('graphql');
          };
          const __redactHeaders = (pairs) => {
            const out = {};
            let n = 0;
            for (const [k, v] of pairs) {
              if (n >= 24) break;
              const lk = String(k || '').toLowerCase();
              if (!lk) continue;
              out[k] = (lk === 'set-cookie' || lk === 'authorization' || lk === 'cookie' || lk === 'proxy-authorization' || lk === 'x-api-key')
                ? '<redacted>'
                : String(v || '').slice(0, 240);
              n++;
            }
            return out;
          };
          const __parseRawHeaders = (raw) => {
            const pairs = [];
            if (!raw) return pairs;
            const lines = String(raw).split(/\r?\n/);
            for (const line of lines) {
              const idx = line.indexOf(':');
              if (idx > 0) pairs.push([line.slice(0, idx).trim(), line.slice(idx + 1).trim()]);
            }
            return pairs;
          };
          const __previewReqBody = (body) => {
            try {
              if (body == null) return '';
              if (typeof body === 'string') return body.slice(0, __MAX_REQ_BODY);
              if (typeof URLSearchParams !== 'undefined' && body instanceof URLSearchParams) return body.toString().slice(0, __MAX_REQ_BODY);
              if (typeof FormData !== 'undefined' && body instanceof FormData) {
                const parts = [];
                for (const [k, v] of body.entries()) {
                  parts.push(k + '=' + (typeof v === 'string' ? v.slice(0, 120) : ('<file:' + (v && v.name ? v.name : 'blob') + '>')));
                  if (parts.length >= 24) break;
                }
                return parts.join('&').slice(0, __MAX_REQ_BODY);
              }
              if (typeof Blob !== 'undefined' && body instanceof Blob) return '<Blob ' + body.size + ' bytes>';
              if (body instanceof ArrayBuffer || ArrayBuffer.isView(body)) return '<Binary ' + body.byteLength + ' bytes>';
              return String(body).slice(0, __MAX_REQ_BODY);
            } catch (_) { return ''; }
          };

          // 2-stage fetch observer (headers + requestBody + up to 64KB response body)
          try {
            const origFetch = window.fetch;
            if (typeof origFetch === 'function') {
              window.fetch = function(input, init) {
                const start = Date.now();
                const reqUrl = typeof input === 'string' ? input : (input && input.url ? input.url : String(input || ''));
                const method = String((init && init.method) || (input && input.method) || 'GET').toUpperCase();
                const reqBody = __previewReqBody(init && init.body);
                return origFetch.apply(this, arguments).then((resp) => {
                  try {
                    const ct = resp.headers ? (resp.headers.get('content-type') || '') : '';
                    const hdrs = resp.headers ? __redactHeaders(resp.headers.entries()) : {};
                    const emit = (fullBody, trunc) => __post({
                      kind: 'net_resp',
                      transport: 'fetch',
                      url: resp.url || reqUrl,
                      method,
                      status: resp.status,
                      statusText: resp.statusText || '',
                      contentType: ct.slice(0, 120),
                      durationMs: Math.max(0, Date.now() - start),
                      responseHeaders: hdrs,
                      requestBody: reqBody,
                      body: fullBody || '',
                      bodyTruncated: Boolean(trunc),
                      bodyPreview: (fullBody || '').slice(0, 4096)
                    });
                    if (__isTextLike(ct) && resp.clone) {
                      resp.clone().text().then((t) => {
                        const s = String(t || '');
                        emit(s.slice(0, __MAX_CAPTURE_BODY), s.length > __MAX_CAPTURE_BODY);
                      }).catch(() => emit('', false));
                    } else {
                      emit('', false);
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
                      requestBody: reqBody,
                      error: String(err && err.message ? err.message : err).slice(0, 200),
                      durationMs: Math.max(0, Date.now() - start)
                    });
                  } catch (_) {}
                  throw err;
                });
              };
            }
          } catch (_) {}

          // 2-stage XHR observer (headers + requestBody + up to 64KB response body)
          try {
            const origOpen = XMLHttpRequest.prototype.open;
            const origSend = XMLHttpRequest.prototype.send;
            XMLHttpRequest.prototype.open = function(method, url) {
              this.__piMethod = String(method || 'GET').toUpperCase();
              this.__piUrl = String(url || '');
              return origOpen.apply(this, arguments);
            };
            XMLHttpRequest.prototype.send = function(body) {
              const start = Date.now();
              const reqBody = __previewReqBody(body);
              this.addEventListener('loadend', () => {
                try {
                  const ct = this.getResponseHeader ? (this.getResponseHeader('content-type') || '') : '';
                  const hdrs = this.getAllResponseHeaders ? __redactHeaders(__parseRawHeaders(this.getAllResponseHeaders())) : {};
                  let fullBody = '';
                  let trunc = false;
                  if (__isTextLike(ct) && (this.responseType === '' || this.responseType === 'text')) {
                    const rawText = String(this.responseText || '');
                    trunc = rawText.length > __MAX_CAPTURE_BODY;
                    fullBody = rawText.slice(0, __MAX_CAPTURE_BODY);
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
                    responseHeaders: hdrs,
                    requestBody: reqBody,
                    body: fullBody,
                    bodyTruncated: trunc,
                    bodyPreview: fullBody.slice(0, 4096)
                  });
                } catch (_) {}
              }, { once: true });
              return origSend.apply(this, arguments);
            };
          } catch (_) {}

          // Blob retention map + delayed revoke so transient blob: downloads never 404
          const __blobCache = new Map();
          const __cancelledTransfers = new Set();
          try {
            const origCreate = URL.createObjectURL;
            const origRevoke = URL.revokeObjectURL;
            if (typeof origCreate === 'function') {
              URL.createObjectURL = function(obj) {
                const u = origCreate.apply(this, arguments);
                try {
                  if (u && obj && typeof Blob !== 'undefined' && obj instanceof Blob) {
                    if (__blobCache.size >= 32) {
                      const oldest = __blobCache.keys().next().value;
                      if (oldest) __blobCache.delete(oldest);
                    }
                    __blobCache.set(u, obj);
                  }
                } catch (_) {}
                return u;
              };
            }
            if (typeof origRevoke === 'function') {
              URL.revokeObjectURL = function(u) {
                try {
                  if (__blobCache.has(u)) {
                    setTimeout(() => {
                      __blobCache.delete(u);
                      try { origRevoke.call(URL, u); } catch (_) {}
                    }, 15000);
                    return;
                  }
                } catch (_) {}
                return origRevoke.apply(this, arguments);
              };
            }
          } catch (_) {}

          const __bytesToBase64 = (bytes) => {
            let bin = '';
            const step = 0x8000;
            for (let i = 0; i < bytes.length; i += step) {
              bin += String.fromCharCode.apply(null, bytes.subarray(i, i + step));
            }
            return btoa(bin);
          };
          const __yieldTick = () => new Promise((r) => setTimeout(r, 0));

          const __streamBlobChunks = async (blob, meta) => {
            const transferId = meta.transferId || ('tr_' + Date.now().toString(36) + '_' + Math.random().toString(36).slice(2, 7));
            __post({
              kind: 'blob_start',
              transferId,
              recordId: meta.recordId || '',
              url: meta.url || 'blob:',
              filename: meta.filename || '',
              mimeType: meta.mimeType || blob.type || 'application/octet-stream',
              totalBytes: typeof blob.size === 'number' ? blob.size : -1
            });
            let offset = 0;
            let seq = 0;
            while (offset < blob.size) {
              if (__cancelledTransfers.has(transferId)) {
                __cancelledTransfers.delete(transferId);
                return;
              }
              const slice = blob.slice(offset, offset + __STREAM_CHUNK);
              const buf = await slice.arrayBuffer();
              if (__cancelledTransfers.has(transferId)) {
                __cancelledTransfers.delete(transferId);
                return;
              }
              __post({
                kind: 'blob_chunk',
                transferId,
                seq,
                base64: __bytesToBase64(new Uint8Array(buf))
              });
              offset += slice.size || __STREAM_CHUNK;
              seq++;
              if (seq % 4 === 0) await __yieldTick();
            }
            __post({ kind: 'blob_end', transferId });
          };

          __defHidden('__piCancelBlobTransfer', (transferId) => {
            if (transferId) __cancelledTransfers.add(String(transferId));
          });

          // CSP-proof chunked WebMessage blob: downloader
          __defHidden('__piFetchBlobDownload', async (blobUrl, filename, mimeType) => {
            const transferId = 'tr_' + Date.now().toString(36) + '_' + Math.random().toString(36).slice(2, 7);
            try {
              let blob = __blobCache.get(blobUrl) || null;
              if (!blob) {
                const fn = __origFetch || window.fetch;
                const resp = await fn(blobUrl);
                if (!resp.ok) throw new Error('HTTP ' + resp.status);
                blob = await resp.blob();
              }
              await __streamBlobChunks(blob, { transferId, url: blobUrl, filename: filename || '', mimeType: mimeType || blob.type || '' });
            } catch (e) {
              __post({
                kind: 'blob_error',
                transferId,
                url: blobUrl,
                filename: filename || '',
                error: String(e && e.message ? e.message : e)
              });
            }
          });

          // Authenticated in-page streaming fetch fallback (for HTTP 401/403/405 downloads)
          __defHidden('__piStreamFetchDownload', async (url, filename, transferId, recordId) => {
            const tid = transferId || ('tr_' + Date.now().toString(36) + '_' + Math.random().toString(36).slice(2, 7));
            try {
              const fn = __origFetch || window.fetch;
              const resp = await fn(url, { credentials: 'include' });
              if (!resp.ok) throw new Error('HTTP ' + resp.status + ' ' + (resp.statusText || ''));
              const ct = resp.headers ? (resp.headers.get('content-type') || 'application/octet-stream') : 'application/octet-stream';
              const clRaw = resp.headers ? resp.headers.get('content-length') : null;
              const totalBytes = clRaw ? parseInt(clRaw, 10) : -1;
              let resolvedName = filename || '';
              if (!resolvedName && resp.headers) {
                const cd = resp.headers.get('content-disposition') || '';
                const m = cd.match(/filename\*?=(?:UTF-8'')?["']?([^"';\r\n]+)["']?/i);
                if (m && m[1]) {
                  try { resolvedName = decodeURIComponent(m[1]); } catch (_) { resolvedName = m[1]; }
                }
              }
              if (resp.body && typeof resp.body.getReader === 'function') {
                __post({
                  kind: 'blob_start',
                  transferId: tid,
                  recordId: recordId || '',
                  url,
                  filename: resolvedName,
                  mimeType: ct,
                  totalBytes: Number.isFinite(totalBytes) ? totalBytes : -1
                });
                const reader = resp.body.getReader();
                let pending = [];
                let pendingLen = 0;
                let seq = 0;
                const flushPending = () => {
                  if (pendingLen <= 0) return;
                  const merged = new Uint8Array(pendingLen);
                  let off = 0;
                  for (const arr of pending) { merged.set(arr, off); off += arr.length; }
                  pending = [];
                  pendingLen = 0;
                  __post({ kind: 'blob_chunk', transferId: tid, seq: seq++, base64: __bytesToBase64(merged) });
                };
                while (true) {
                  if (__cancelledTransfers.has(tid)) {
                    __cancelledTransfers.delete(tid);
                    try { await reader.cancel(); } catch (_) {}
                    return;
                  }
                  const { done, value } = await reader.read();
                  if (done) break;
                  if (value && value.length > 0) {
                    pending.push(value);
                    pendingLen += value.length;
                    if (pendingLen >= __STREAM_CHUNK) {
                      flushPending();
                      if (seq % 4 === 0) await __yieldTick();
                    }
                  }
                }
                flushPending();
                __post({ kind: 'blob_end', transferId: tid });
              } else {
                const blob = await resp.blob();
                await __streamBlobChunks(blob, { transferId: tid, recordId: recordId || '', url, filename: resolvedName, mimeType: ct });
              }
            } catch (e) {
              __post({
                kind: 'blob_error',
                transferId: tid,
                recordId: recordId || '',
                url,
                filename: filename || '',
                error: String(e && e.message ? e.message : e)
              });
            }
          });

          // Dual <a download> interception: both programmatic a.click() and user/DOM click events
          let __lastAnchorKey = '';
          let __lastAnchorTs = 0;
          const __interceptAnchorDownload = (a, ev) => {
            if (!a || a.tagName !== 'A') return false;
            const rawHref = (a.getAttribute('href') || '').trim();
            if (!rawHref) return false;
            const hasDownload = a.hasAttribute('download');
            const dlName = (a.getAttribute('download') || '').trim();
            const isBlob = rawHref.startsWith('blob:');
            const isData = rawHref.startsWith('data:');
            const resolvedHref = a.href || rawHref;
            const isHttp = /^https?:\/\//i.test(resolvedHref);
            if (!isBlob && !(hasDownload && (isData || (isHttp && dlName.length > 0)))) return false;
            const key = resolvedHref + '|' + dlName;
            const now = Date.now();
            if (key === __lastAnchorKey && now - __lastAnchorTs < 400) {
              if (ev) ev.preventDefault();
              return true;
            }
            __lastAnchorKey = key;
            __lastAnchorTs = now;
            if (ev) ev.preventDefault();
            if (isBlob) {
              window.__piFetchBlobDownload(rawHref, dlName, '');
            } else if (isData) {
              __post({ kind: 'data_download', url: rawHref, filename: dlName });
            } else if (isHttp) {
              __post({ kind: 'http_download_intent', url: resolvedHref, filename: dlName });
            }
            return true;
          };

          try {
            const origAnchorClick = HTMLAnchorElement.prototype.click;
            if (typeof origAnchorClick === 'function') {
              HTMLAnchorElement.prototype.click = function() {
                try {
                  if (__interceptAnchorDownload(this, null)) return;
                } catch (_) {}
                return origAnchorClick.apply(this, arguments);
              };
            }
          } catch (_) {}

          document.addEventListener('click', (ev) => {
            try {
              const a = ev.target && ev.target.closest ? ev.target.closest('a[download], a[href^="blob:"]') : null;
              if (a) __interceptAnchorDownload(a, ev);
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
            val resolveSrc = if (srcRef != null || srcSel != null) {
                buildTargetResolveJs(srcRef, srcSel)
            } else {
                "let el = document.elementFromPoint($sx, $sy); let __ox = 0, __oy = 0, __resolveReason = 'no_source', __resolveHint = '';"
            }
            val resolveDst = if (dstRef != null || dstSel != null) {
                buildTargetResolveJs(dstRef, dstSel, varPrefix = "dst")
            } else {
                "let dstEl = document.elementFromPoint($ex, $ey); let __dst_ox = 0, __dst_oy = 0, __dst_resolveReason = 'no_target', __dst_resolveHint = '';"
            }
            val dragScript = """
                return (async () => {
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
                    return JSON.stringify({ needNativeDrag: true, sx: __ox + sx, sy: __oy + sy, ex: __dst_ox + ex, ey: __dst_oy + ey });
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
                  const nextFrame = () => new Promise((r) => (win.requestAnimationFrame || setTimeout)(r, 16));
                  el.dispatchEvent(new PtrEvt('pointerdown', { bubbles: true, cancelable: true, composed: true, clientX: sx, clientY: sy, button: 0, buttons: 1, pointerId: 1, pointerType: 'mouse' }));
                  el.dispatchEvent(new MouseEvt('mousedown', { bubbles: true, cancelable: true, composed: true, clientX: sx, clientY: sy, button: 0, buttons: 1 }));
                  el.dispatchEvent(mkDrag('dragstart', sx, sy));
                  const steps = $steps;
                  for (let i = 1; i <= steps; i++) {
                    await nextFrame();
                    const t = i / steps;
                    const cx = sx + (ex - sx) * t;
                    const cy = sy + (ey - sy) * t;
                    const over = (el.ownerDocument && el.ownerDocument.elementFromPoint ? el.ownerDocument.elementFromPoint(cx, cy) : null) || dstEl || el;
                    over.dispatchEvent(new PtrEvt('pointermove', { bubbles: true, cancelable: true, composed: true, clientX: cx, clientY: cy, button: 0, buttons: 1, pointerId: 1, pointerType: 'mouse' }));
                    over.dispatchEvent(new MouseEvt('mousemove', { bubbles: true, cancelable: true, composed: true, clientX: cx, clientY: cy, button: 0, buttons: 1 }));
                    if (i === steps) {
                      over.dispatchEvent(mkDrag('dragenter', cx, cy));
                      over.dispatchEvent(mkDrag('dragover', cx, cy));
                    }
                  }
                  const dropTarget = dstEl || (el.ownerDocument && el.ownerDocument.elementFromPoint ? el.ownerDocument.elementFromPoint(ex, ey) : null) || el;
                  dropTarget.dispatchEvent(mkDrag('drop', ex, ey));
                  el.dispatchEvent(mkDrag('dragend', ex, ey));
                  dropTarget.dispatchEvent(new PtrEvt('pointerup', { bubbles: true, cancelable: true, composed: true, clientX: ex, clientY: ey, button: 0, buttons: 0, pointerId: 1, pointerType: 'mouse' }));
                  dropTarget.dispatchEvent(new MouseEvt('mouseup', { bubbles: true, cancelable: true, composed: true, clientX: ex, clientY: ey, button: 0, buttons: 0 }));
                  return JSON.stringify({ dragged: true, fromX: Math.round(sx), fromY: Math.round(sy), toX: Math.round(ex), toY: Math.round(ey) });
                })();
            """.trimIndent()
            val raw = parseJson(evalJsAsyncAware(session, dragScript, 8_000L))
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
 * Single-lock atomic batch form filling (`fill_form`): fills multiple textbox/select/checkbox/radio
 * fields in one session lock + one rAF settle, fixing `<select>` vs text routing when `label` is present.
 */
internal fun HeadlessBrowserEngine.fillFormImpl(spec: JSONObject): JSONObject {
    requireBackgroundThread("fillForm")
    val session = requireSession(spec.optString("sessionId"))
    val fields = spec.optJSONArray("fields")
    if (fields == null || fields.length() == 0) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "fill_form 需要提供非空的 fields 数组。"))
    }
    val submit = spec.optBoolean("submit", false)
    val waitMs = spec.optLong("waitMs", 120L).coerceIn(0L, 15_000L)

    return withSessionLock(session, actionLabel = "正在批量填写表单…") {
        val beforeUrl = session.currentUrl
        val beforeTitle = session.title
        val beforeDialogs = synchronized(session.dialogLog) { session.dialogLog.size }
        val beforeNavGen = session.navGeneration.get()

        val results = JSONArray()
        var succeeded = 0
        var failed = 0
        var lastFilledScriptTarget: Pair<String?, String?>? = null

        for (i in 0 until fields.length()) {
            val f = fields.optJSONObject(i) ?: continue
            val fRef = normalizeBrowserRef(f.optString("ref"))
            val fSel = f.optString("selector").trim().takeIf { it.isNotEmpty() }
            if (fRef == null && fSel == null) {
                failed++
                results.put(JSONObject().put("index", i).put("ok", false).put("reason", "missing_target"))
                continue
            }
            val fType = f.optString("type").trim().lowercase(Locale.US)
            val hasChecked = f.has("checked") && !f.isNull("checked")
            val wantChecked = f.optBoolean("checked", true)
            val rawValue = if (f.has("value") && !f.isNull("value")) f.optString("value") else null
            val rawLabel = if (f.has("label") && !f.isNull("label")) f.optString("label") else null
            val rawText = if (f.has("text") && !f.isNull("text")) f.optString("text") else null
            val clear = f.optBoolean("clear", true)
            val explicitSelect = fType == "select" || fType == "combobox"
            val explicitCheck = fType == "checkbox" || fType == "radio" || fType == "switch" || hasChecked
            val qVal = JSONObject.quote(rawValue ?: rawText ?: "")
            val qLabel = JSONObject.quote(rawLabel ?: rawText ?: "")
            val qRawVal = if (rawValue != null) JSONObject.quote(rawValue) else "null"

            val fieldJs = """
                (() => {
                  ${buildTargetResolveJs(fRef, fSel)}
                  if (!el) return JSON.stringify({ ok: false, reason: __resolveReason, hint: __resolveHint });
                  if (typeof el.scrollIntoView === 'function') el.scrollIntoView({ behavior: 'instant', block: 'center' });
                  const win = (el.ownerDocument && el.ownerDocument.defaultView) || window;
                  const tag = (el.tagName || '').toLowerCase();
                  const inpType = (el.type || '').toLowerCase();
                  const role = (el.getAttribute && el.getAttribute('role') || '').toLowerCase();
                  const isCheck = ${if (explicitCheck) "true" else "false"} || (tag === 'input' && (inpType === 'checkbox' || inpType === 'radio')) || role === 'checkbox' || role === 'switch' || role === 'radio';
                  const isSelect = ${if (explicitSelect) "true" else "false"} || tag === 'select';
                  if (isCheck) {
                    const want = ${if (wantChecked) "true" else "false"};
                    const isNative = tag === 'input' && (inpType === 'checkbox' || inpType === 'radio');
                    const cur = isNative ? Boolean(el.checked) : (el.getAttribute('aria-checked') === 'true');
                    if (cur !== want) {
                      if (typeof el.click === 'function') el.click();
                      else if (isNative) {
                        el.checked = want;
                        el.dispatchEvent(new Event('input', { bubbles: true, composed: true }));
                        el.dispatchEvent(new Event('change', { bubbles: true, composed: true }));
                      }
                    }
                    const after = isNative ? Boolean(el.checked) : (el.getAttribute('aria-checked') === 'true');
                    return JSON.stringify({ ok: after === want || !isNative, checked: after });
                  }
                  if (isSelect) {
                    if (tag !== 'select') return JSON.stringify({ ok: false, reason: 'not_a_select', tag });
                    const wantVal = $qRawVal;
                    const wantLabel = $qLabel.toLowerCase();
                    let matched = null;
                    for (const opt of Array.from(el.options || [])) {
                      if (wantVal !== null && opt.value === wantVal) { matched = opt; break; }
                      if (wantLabel && (opt.text || '').trim().toLowerCase() === wantLabel) { matched = opt; break; }
                    }
                    if (!matched && wantLabel) {
                      for (const opt of Array.from(el.options || [])) {
                        if ((opt.text || '').trim().toLowerCase().includes(wantLabel)) { matched = opt; break; }
                      }
                    }
                    if (!matched) return JSON.stringify({ ok: false, reason: 'option_not_found' });
                    el.value = matched.value;
                    el.dispatchEvent(new Event('input', { bubbles: true, composed: true }));
                    el.dispatchEvent(new Event('change', { bubbles: true, composed: true }));
                    return JSON.stringify({ ok: true, value: matched.value, label: (matched.text || '').trim() });
                  }
                  // Textbox / textarea / contenteditable
                  el.focus();
                  const textVal = $qVal;
                  if (tag === 'input' || tag === 'textarea') {
                    const proto = tag === 'textarea' ? win.HTMLTextAreaElement.prototype : win.HTMLInputElement.prototype;
                    const desc = Object.getOwnPropertyDescriptor(proto, 'value');
                    const nextVal = ${if (clear) "textVal" else "(el.value || '') + textVal"};
                    if (desc && desc.set) desc.set.call(el, nextVal); else el.value = nextVal;
                    el.dispatchEvent(new Event('input', { bubbles: true, composed: true }));
                    el.dispatchEvent(new Event('change', { bubbles: true, composed: true }));
                    return JSON.stringify({ ok: true, typed: true, valueLength: nextVal.length });
                  }
                  if (el.isContentEditable) {
                    if (${if (clear) "true" else "false"}) {
                      try {
                        const sel = win.getSelection && win.getSelection();
                        const rng = el.ownerDocument.createRange();
                        rng.selectNodeContents(el);
                        if (sel) { sel.removeAllRanges(); sel.addRange(rng); }
                        if (!el.ownerDocument.execCommand || !el.ownerDocument.execCommand('insertText', false, textVal)) {
                          el.textContent = textVal;
                        }
                      } catch (_) { el.textContent = textVal; }
                    } else {
                      el.textContent = (el.textContent || '') + textVal;
                    }
                    el.dispatchEvent(new InputEvent('input', { bubbles: true, composed: true, data: textVal, inputType: 'insertText' }));
                    return JSON.stringify({ ok: true, typed: true, valueLength: (el.textContent || '').length });
                  }
                  return JSON.stringify({ ok: false, reason: 'not_editable', tag });
                })()
            """.trimIndent()

            val itemRes = runCatching { parseJson(evalJsSync(session, fieldJs, 4_000L)) }
                .getOrElse { err -> JSONObject().put("ok", false).put("error", err.message ?: err::class.java.simpleName) }
            val ok = itemRes.optBoolean("ok", false)
            if (ok) {
                succeeded++
                lastFilledScriptTarget = fRef to fSel
            } else {
                failed++
            }
            results.put(
                JSONObject().apply {
                    put("index", i)
                    if (fRef != null) put("ref", fRef)
                    if (fSel != null) put("selector", fSel)
                    put("ok", ok)
                    itemRes.optString("reason").takeIf { it.isNotEmpty() }?.let { put("reason", it) }
                    itemRes.optString("error").takeIf { it.isNotEmpty() }?.let { put("error", it) }
                },
            )
        }

        val submitTarget = if (submit) lastFilledScriptTarget else null
        if (submitTarget != null) {
            val (sRef, sSel) = submitTarget
            val submitJs = """
                (() => {
                  ${buildTargetResolveJs(sRef, sSel)}
                  if (!el) return 'false';
                  el.focus();
                  el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true, composed: true }));
                  el.dispatchEvent(new KeyboardEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true, composed: true }));
                  if (el.form && typeof el.form.requestSubmit === 'function') { el.form.requestSubmit(); }
                  else if (el.form && typeof el.form.submit === 'function') { el.form.submit(); }
                  return 'true';
                })()
            """.trimIndent()
            runCatching { evalJsSync(session, submitJs, 3_000L) }
            awaitPostActionNavigationIfStarted(session, beforeNavGen, initialWaitMs = waitMs.coerceAtLeast(150L))
        } else if (waitMs > 0L) {
            awaitSessionPause(session, waitMs)
        }
        waitRafSettle(session)

        val out = JSONObject().apply {
            put("sessionId", session.id)
            put("ok", failed == 0)
            put("filledCount", succeeded)
            put("failedCount", failed)
            put("results", results)
        }
        attachPostActionFeedback(session, out, beforeUrl, beforeTitle, beforeDialogs, failed == 0)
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
            res.put("sessionId", session.id)
                .put("url", session.currentUrl)
                .put("cookiesImported", importedCookies)
        }
    }

    // Collect origins to export cookies from: visitedOrigins + current URL + optional explicit origins[]
    val extraOrigins = LinkedHashSet<String>()
    spec.optJSONArray("origins")?.let { arr ->
        for (i in 0 until arr.length()) {
            val o = arr.optString(i).trim()
            if (o.startsWith("http://", true) || o.startsWith("https://", true)) extraOrigins.add(o)
        }
    }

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
 * single LLM tool call, propagating `sessionId` across steps and stopping early on error when `bail=true`.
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
        val stepOutcome = runCatching {
            when (stepAction) {
                "open", "goto", "navigate" -> openImpl(context, stepSpec)
                "snapshot", "snap" -> snapshotImpl(stepSpec)
                "click" -> clickImpl(stepSpec)
                "hover" -> hoverImpl(stepSpec)
                "check" -> checkUncheckImpl(stepSpec, wantChecked = true)
                "uncheck" -> checkUncheckImpl(stepSpec, wantChecked = false)
                "type", "fill" -> typeImpl(stepSpec)
                "fill_form" -> fillFormImpl(stepSpec)
                "select" -> selectImpl(stepSpec)
                "press_key", "press" -> pressKeyImpl(stepSpec)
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
