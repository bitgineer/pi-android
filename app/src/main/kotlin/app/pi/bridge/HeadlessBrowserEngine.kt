package app.pi.bridge

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.content.MutableContextWrapper
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewRenderProcess
import androidx.webkit.WebViewRenderProcessClient
import app.pi.PiActivityTracker
import app.pi.ui.render.rich.svg.PiWebViewBootstrap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import android.widget.FrameLayout
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/**
 * Dual-mode (Headless <-> Headed) Chromium WebView browser engine powered by `androidx.webkit`:
 *  - Multi-step sessions (`open` -> `eval` / `click` / `type` / `scroll` / `extract` /
 *    `screenshot` / `pdf` / `network` / `cookies` / `request_user` -> `close`).
 *  - Single `WebView` with [MutableContextWrapper] reparents seamlessly between offscreen
 *    [Presentation]/[VirtualDisplay] and the foreground Compose overlay with zero reload and
 *    full IME/dialog/touch support.
 *  - Background CPU/GPU protection: max 3 tabs, automatic 10s idle freeze (`webView.onPause()`),
 *    immediate freeze on `agent_end`, active 3-minute idle reaper, and clean teardown on chat
 *    session switch while preserving logins in the dedicated `"pi_agent_browser"` profile.
 *  - Supports `http(s)://`, `data:`, `file://`, bare local HTML paths / `htmlPath`, and inline
 *    `html` served cleanly over `https://pi-local.androidplatform.net` with RFC 9110 HTTP `206`
 *    byte-range seeking for local `<video>`/`<audio>` assets.
 *  - Blocks external app deep links (`baiduboxapp://`, `intent://`, `tel:`, etc.) so sites never
 *    pull external apps to the foreground over Pi.
 */
object HeadlessBrowserEngine {
    private val visualStateSeq = AtomicLong(1L)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessions = ConcurrentHashMap<String, BrowserSession>()
    @Volatile private var lastActiveSessionId: String? = null
    @Volatile private var activeOverlaySessionId: String? = null
    @Volatile private var blankTabActive: Boolean = false
    @Volatile private var overlayMode: BrowserOverlayMode = BrowserOverlayMode.Hidden
    @Volatile private var restoreFloatingOnChatReturn: Boolean = false
    @Volatile private var userTakeover: Boolean = false
    @Volatile private var agentActionLabel: String? = null
    @Volatile private var pendingUserRequestHolder: PendingUserRequestHolder? = null
    @Volatile private var chatForeground: Boolean = true
    @Volatile private var currentDisplayMode: BrowserDisplayMode = BrowserDisplayMode.Background
    private val destroyHookRegistered = AtomicBoolean(false)
    private val idleReaperScheduled = AtomicBoolean(false)
    private val _uiState = MutableStateFlow(BrowserUiState())
    val uiState: StateFlow<BrowserUiState> = _uiState.asStateFlow()

    private val isOverlayVisible: Boolean get() = overlayMode != BrowserOverlayMode.Hidden

    private const val MAX_SESSIONS = 3
    private const val IDLE_TTL_MS = 3 * 60 * 1000L
    private const val IDLE_PAUSE_MS = 10_000L
    private const val IDLE_REAPER_INTERVAL_MS = 30_000L
    private const val PERSISTENT_PROFILE_NAME = "pi_agent_browser"
    private const val DEFAULT_USER_REQUEST_TIMEOUT_MS = 180_000L
    private const val MAX_USER_REQUEST_TIMEOUT_MS = 300_000L
    private const val MAX_NETWORK_LOG = 500
    private const val MAX_CONSOLE_LOG = 100
    private const val MAX_DIALOG_LOG = 40
    private const val OPEN_BUDGET_MS = 50_000L
    private const val DEFAULT_FULL_PAGE_MAX_HEIGHT = 8192
    private const val HARD_FULL_PAGE_MAX_HEIGHT = 12288
    private const val FILE_BUFFER_BYTES = 64 * 1024
    private const val WEB_MSG_BRIDGE_NAME = "__piBrowserMsg"
    private const val LOCAL_ASSET_DOMAIN = WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN
    private const val LOCAL_ASSET_PREFIX = WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX

    private val BLOCKABLE_MEDIA_EXTS = setOf(
        "png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "bmp", "avif",
        "woff", "woff2", "ttf", "otf", "eot",
        "mp4", "webm", "m4v", "mov", "mp3", "m4a", "ogg", "wav", "flac",
    )

    private class PendingUserRequestHolder(
        val info: BrowserUserRequest,
        val latch: CountDownLatch,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
    )

    private sealed class OpenTarget {
        data class Url(
            val url: String,
            val localBaseDir: File? = null,
            val allowLocalMedia: Boolean = false,
        ) : OpenTarget()

        data class InlineHtml(
            val html: String,
            val baseUrl: String,
            val localBaseDir: File?,
        ) : OpenTarget()
    }

    private class NavWaiter(
        val generation: Long,
        val latch: CountDownLatch,
    )

    private class MsgBridge(val secret: String) {
        private val seq = AtomicLong(0L)
        private val pending = ConcurrentHashMap<String, Pair<CountDownLatch, AtomicReference<String>>>()

        fun register(): Triple<String, CountDownLatch, AtomicReference<String>> {
            val token = "${secret}_${seq.incrementAndGet()}"
            val latch = CountDownLatch(1)
            val value = AtomicReference("null")
            pending[token] = latch to value
            return Triple(token, latch, value)
        }

        fun remove(token: String) {
            pending.remove(token)
        }

        fun onMessage(raw: String?) {
            if (raw.isNullOrEmpty()) return
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
            if (obj.optString("secret") != secret) return
            val token = obj.optString("token")
            val entry = pending.remove(token) ?: return
            entry.second.set(obj.optString("payload", "null"))
            entry.first.countDown()
        }

        fun cancelAll(payload: String? = null) {
            val iter = pending.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (payload != null) entry.value.second.set(payload)
                entry.value.first.countDown()
                iter.remove()
            }
        }
    }

    private class BrowserSession(
        val id: String,
        val createdAtMs: Long = System.currentTimeMillis(),
        @Volatile var width: Int,
        @Volatile var height: Int,
        val hardware: Boolean,
        val webView: WebView,
        val contextWrapper: MutableContextWrapper,
        val headlessContext: Context,
        val headlessContainer: FrameLayout?,
        val virtualDisplay: VirtualDisplay?,
        val presentation: Presentation?,
        @Volatile var imageReader: ImageReader?,
        val readerThread: HandlerThread?,
        val densityDpi: Int,
        val lastHardwareFrame: AtomicReference<Bitmap?>,
        val frameWaitLatch: AtomicReference<CountDownLatch?>,
        val captureRequested: AtomicBoolean,
        val hostActivityRef: WeakReference<Activity>?,
        val profileName: String?,
        val profile: Profile?,
        val isolatedProfile: Boolean,
        val msgBridge: MsgBridge,
        val supportsWebMessageListener: Boolean,
        val networkLog: ArrayDeque<JSONObject>,
        val consoleLog: ArrayDeque<JSONObject>,
        val dialogLog: ArrayDeque<JSONObject> = ArrayDeque(MAX_DIALOG_LOG),
        val opLock: ReentrantLock = ReentrantLock(),
        val readerLock: Any = Any(),
        val navGeneration: AtomicLong = AtomicLong(0L),
        val activeNav: AtomicReference<NavWaiter?> = AtomicReference(null),
        @Volatile var requestCwd: String? = null,
        @Volatile var localMediaBaseDir: File? = null,
        @Volatile var allowLocalMedia: Boolean = false,
        @Volatile var blockMedia: Boolean = false,
        @Volatile var blockUrls: List<String> = emptyList(),
        @Volatile var currentUrl: String = "",
        @Volatile var title: String = "",
        @Volatile var loading: Boolean = false,
        @Volatile var progress: Int = 100,
        @Volatile var canGoBack: Boolean = false,
        @Volatile var canGoForward: Boolean = false,
        @Volatile var desktopMode: Boolean = true,
        @Volatile var frozen: Boolean = false,
        @Volatile var isHeaded: Boolean = false,
        @Volatile var freezeRunnable: Runnable? = null,
        @Volatile var attachedHostContainer: WeakReference<FrameLayout>? = null,
        @Volatile var lastUsedMs: Long = System.currentTimeMillis(),
        @Volatile var lastError: String? = null,
        @Volatile var darkMode: Boolean = false,
        @Volatile var initScriptApplied: Boolean = false,
        @Volatile var initScriptHandler: androidx.webkit.ScriptHandler? = null,
        @Volatile var lastScreenshotWidth: Int = 0,
        @Volatile var lastScreenshotHeight: Int = 0,
        @Volatile var lastViewportWidth: Int = 0,
        @Volatile var lastViewportHeight: Int = 0,
        @Volatile var destroyed: Boolean = false,
        @Volatile var renderProcessGone: Boolean = false,
    ) {
        fun touch() {
            lastUsedMs = System.currentTimeMillis()
        }

        fun cookieManager(): CookieManager = profile?.cookieManager ?: CookieManager.getInstance()

        fun cancelPendingNavigation() {
            activeNav.getAndSet(null)?.latch?.countDown()
            msgBridge.cancelAll()
            frameWaitLatch.getAndSet(null)?.countDown()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun open(context: Context, spec: JSONObject): JSONObject {
        pruneIdleSessions()
        val openDeadlineMs = System.currentTimeMillis() + OPEN_BUDGET_MS
        val rawUrl = spec.optString("url").trim()
        val htmlPath = spec.optString("htmlPath").trim()
        val inlineHtml = if (spec.has("html") && !spec.isNull("html")) spec.optString("html") else ""
        val openTarget = resolveOpenTarget(context, rawUrl, htmlPath, inlineHtml)
        val effectiveCookieUrl = when (openTarget) {
            is OpenTarget.Url -> openTarget.url.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }.orEmpty()
            is OpenTarget.InlineHtml -> openTarget.baseUrl
            null -> ""
        }
        val rawSessionId = spec.optString("sessionId").trim()
        val existingId = rawSessionId.takeIf { it.isNotEmpty() }
            ?.let { MediaPathResolver.sanitizeFileToken(it, fallback = "br_default", maxLen = 40) }
        val width = spec.optInt("width", 1280).coerceIn(128, 3840)
        val height = spec.optInt("height", 800).coerceIn(128, 3840)
        val hardware = spec.optBoolean("hardware", true)
        val isolatedProfile = spec.optBoolean("isolatedProfile", false)
        val darkMode: Boolean? = if (spec.has("darkMode")) spec.optBoolean("darkMode", false) else null
        val userAgent = spec.optString("userAgent").trim().takeIf { it.isNotEmpty() }
        val initScript = spec.optString("initScript").trim().takeIf { it.isNotEmpty() }
        val headers = parseHeaders(spec.optJSONObject("headers"))
        val waitMs = spec.optLong("waitMs", 400L).coerceIn(0L, 30_000L)
        val waitForSelector = spec.optString("waitForSelector").trim().takeIf { it.isNotEmpty() }
        val cookiesSpec = spec.optJSONObject("cookies")
        val hasBlockMedia = spec.has("blockMedia")
        val blockMedia = spec.optBoolean("blockMedia", false)
        val hasBlockUrls = spec.has("blockUrls")
        val blockUrls = parseStringList(spec.optJSONArray("blockUrls"))
        val displayMode = runCatching { DeviceCapabilityStore.get(context).getBrowserDisplayMode() }
            .getOrDefault(BrowserDisplayMode.Background)
        currentDisplayMode = displayMode
        val requestedHeaded: Boolean? = if (spec.has("headed") && !spec.isNull("headed")) {
            spec.optBoolean("headed", false)
        } else {
            null
        }
        val autoOverlayMode = resolveAutoBrowserOverlayMode(
            mode = displayMode,
            requestedHeaded = requestedHeaded,
            isUserRequest = false,
            isChatForeground = chatForeground,
        )

        val capturedCwd = MediaPathResolver.currentRequestCwd()
        val existing = (existingId?.let { sessions[it] }
            ?: if (openTarget == null) resolveActiveSessionOrNull() else null)
            ?.takeUnless { it.destroyed || it.renderProcessGone }
        val session = if (existing != null) {
            if (autoOverlayMode != BrowserOverlayMode.Hidden) {
                activeOverlaySessionId = existing.id
                blankTabActive = false
                if (overlayMode == BrowserOverlayMode.Hidden) {
                    overlayMode = autoOverlayMode
                }
                restoreFloatingOnChatReturn = false
                lastActiveSessionId = existing.id
                publishUiState()
            }
            withSessionLock(existing, actionLabel = "正在打开网页…") {
                existing.touch()
                existing.requestCwd = capturedCwd
                if (hasBlockMedia) existing.blockMedia = blockMedia
                if (hasBlockUrls) existing.blockUrls = blockUrls
                updateExistingSessionConfig(
                    appContext = context.applicationContext,
                    session = existing,
                    darkMode = darkMode,
                    userAgent = userAgent,
                    initScript = initScript,
                    newWidth = if (spec.has("width")) width else null,
                    newHeight = if (spec.has("height")) height else null,
                    deadlineMs = openDeadlineMs,
                )
                applyCookies(existing.cookieManager(), cookiesSpec, effectiveCookieUrl.ifEmpty { existing.currentUrl }, openDeadlineMs)
                if (openTarget != null) {
                    navigateToTarget(existing, openTarget, headers, waitMs, waitForSelector, openDeadlineMs)
                }
            }
            existing
        } else {
            evictOldestIfAtCapacity()
            val id = existingId ?: "br_${UUID.randomUUID().toString().replace("-", "").take(8)}"
            val created = createSession(
                appContext = context.applicationContext,
                id = id,
                width = width,
                height = height,
                preferHardware = hardware,
                isolatedProfile = isolatedProfile,
                userAgent = userAgent,
                darkMode = darkMode,
                initScript = initScript,
                blockMedia = blockMedia,
                blockUrls = blockUrls,
                requestCwd = capturedCwd,
                deadlineMs = openDeadlineMs,
            )
            val previous = sessions.put(id, created)
            if (previous != null && previous !== created) {
                teardownSession(previous)
            }
            scheduleIdleReaper()
            lastActiveSessionId = created.id
            if (autoOverlayMode != BrowserOverlayMode.Hidden) {
                activeOverlaySessionId = created.id
                blankTabActive = false
                if (overlayMode == BrowserOverlayMode.Hidden) {
                    overlayMode = autoOverlayMode
                }
                restoreFloatingOnChatReturn = false
                publishUiState()
            } else if (activeOverlaySessionId == null || !sessions.containsKey(activeOverlaySessionId)) {
                activeOverlaySessionId = created.id
                publishUiState()
            }
            withSessionLock(created, actionLabel = "正在打开网页…") {
                applyCookies(created.cookieManager(), cookiesSpec, effectiveCookieUrl, openDeadlineMs)
                if (openTarget != null) {
                    navigateToTarget(created, openTarget, headers, waitMs, waitForSelector, openDeadlineMs)
                }
            }
            created
        }

        lastActiveSessionId = session.id
        if (autoOverlayMode == BrowserOverlayMode.Hidden && (activeOverlaySessionId == null || !sessions.containsKey(activeOverlaySessionId))) {
            activeOverlaySessionId = session.id
        }
        publishUiState()

        val info = withSessionLock(session, actionLabel = "正在读取页面…") {
            extractDom(session, includeHtml = false, maxLinks = 50, selector = null, deadlineMs = openDeadlineMs)
        }
        val title = info.optString("title")
        if (title.isNotEmpty()) {
            session.title = title
            publishUiState()
        }
        return JSONObject().apply {
            put("sessionId", session.id)
            put("hardware", session.hardware && session.virtualDisplay != null)
            put("headed", isOverlayVisible && activeOverlaySessionId == session.id)
            put("overlayMode", overlayMode.name.lowercase())
            put("desktopMode", session.desktopMode)
            put("isolatedProfile", session.isolatedProfile)
            put("darkMode", session.darkMode)
            put("width", session.width)
            put("height", session.height)
            put("url", info.optString("url").ifEmpty { session.currentUrl })
            put("title", title.ifEmpty { session.title })
            put("networkCount", synchronized(session.networkLog) { session.networkLog.size })
            session.lastError?.let { put("lastError", it) }
        }
    }

    fun eval(spec: JSONObject): JSONObject {
        val session = requireSession(spec.optString("sessionId"))
        val script = spec.optString("script").trim()
        if (script.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "eval 需要 script 参数。"))
        }
        val waitMs = spec.optLong("waitMs", 0L).coerceIn(0L, 30_000L)
        val timeoutMs = spec.optLong("timeoutMs", 20_000L).coerceIn(1_000L, 60_000L)
        return withSessionLock(session, actionLabel = "正在执行页面脚本…") {
            val rawResult = evalJsAsyncAware(session, script, timeoutMs)
            // Sleep BEFORE reading final location.href so post-click/SPA navigations are reflected accurately.
            if (waitMs > 0L) Thread.sleep(waitMs)
            val rawUrl = evalJsSync(session, "location.href", 3_000L)
            val parsedResult = decodeJsValue(rawResult)
            val parsedUrl = (decodeJsValue(rawUrl) as? String)?.takeIf { it.isNotEmpty() } ?: session.currentUrl
            if (parsedUrl.isNotEmpty()) session.currentUrl = parsedUrl
            session.touch()
            JSONObject().apply {
                put("sessionId", session.id)
                put("url", parsedUrl)
                put("result", parsedResult)
            }
        }
    }

    /**
     * Produces a compact, token-efficient interactive snapshot of the live page (including open
     * Shadow DOM): assigns sequential refs (`e1`, `e2`, ...) to interactive elements for reliable
     * `click`/`type`/`select`/`press_key` targeting, alongside clean readable text, console errors,
     * auto-handled dialogs, and lightweight login/CAPTCHA hints.
     */
    fun snapshot(spec: JSONObject): JSONObject {
        val session = requireSession(spec.optString("sessionId"))
        val maxElements = spec.optInt("maxElements", 120).coerceIn(10, 400)
        val maxChars = spec.optInt("maxChars", 8_000).coerceIn(500, 40_000)
        val viewportOnly = spec.optBoolean("viewportOnly", false)
        val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
        return withSessionLock(session, actionLabel = "正在分析页面结构…") {
            val res = runInteractiveSnapshot(
                session = session,
                maxElements = maxElements,
                maxChars = maxChars,
                viewportOnly = viewportOnly,
                selector = selector,
                drawSomBadges = false,
            )
            val liveUrl = res.optString("url")
            val liveTitle = res.optString("title")
            if (liveUrl.isNotEmpty()) session.currentUrl = liveUrl
            if (liveTitle.isNotEmpty()) session.title = liveTitle
            session.touch()
            publishUiState()
            res.apply {
                put("sessionId", session.id)
                put("headed", session.isHeaded)
                put("desktopMode", session.desktopMode)
                put("consoleErrors", recentConsoleIssues(session))
                put("dialogs", recentDialogs(session))
                session.lastError?.let { put("lastError", it) }
            }
        }
    }

    fun click(spec: JSONObject): JSONObject {
        val session = requireSession(spec.optString("sessionId"))
        val ref = normalizeBrowserRef(spec.optString("ref"))
        val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
        val hasCoords = spec.has("x") && spec.has("y")
        if (ref == null && selector == null && !hasCoords) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "click 需要提供 ref、selector 或 (x, y) 坐标。"))
        }
        val waitMs = spec.optLong("waitMs", 250L).coerceIn(0L, 30_000L)
        val nativeTouch = spec.optBoolean("nativeTouch", false)
        val coordSpace = spec.optString("coordSpace").trim().takeIf { it.isNotEmpty() }

        return withSessionLock(session, actionLabel = "正在点击页面元素…") {
            val res: JSONObject = if (ref != null || selector != null) {
                val script = """
                    (() => {
                      ${buildTargetResolveJs(ref, selector)}
                      if (!el) return JSON.stringify({ clicked: false, reason: ${JSONObject.quote(if (ref != null) "ref_not_found" else "selector_not_found")} });
                      el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
                      const elWin = (el.ownerDocument && el.ownerDocument.defaultView) || window;
                      const rect = el.getBoundingClientRect();
                      const cx = rect.left + rect.width / 2;
                      const cy = rect.top + rect.height / 2;
                      const topCx = __ox + cx;
                      const topCy = __oy + cy;
                      const vw = window.innerWidth || document.documentElement.clientWidth || 1280;
                      const vh = window.innerHeight || document.documentElement.clientHeight || 800;
                      if (${if (nativeTouch) "true" else "false"}) {
                        return JSON.stringify({
                          needNativeTouch: true,
                          topX: topCx,
                          topY: topCy,
                          vw,
                          vh,
                          tagName: el.tagName || '',
                          frame: __frame || '',
                          text: (el.innerText || el.value || el.getAttribute?.('aria-label') || '').trim().slice(0, 120)
                        });
                      }
                      if (typeof el.focus === 'function') el.focus();
                      const MouseEvt = elWin.MouseEvent || MouseEvent;
                      for (const evType of ['pointerdown', 'mousedown', 'pointerup', 'mouseup']) {
                        el.dispatchEvent(new MouseEvt(evType, { bubbles: true, cancelable: true, view: elWin, clientX: cx, clientY: cy }));
                      }
                      if (typeof el.click === 'function') {
                        el.click();
                      } else {
                        el.dispatchEvent(new MouseEvt('click', { bubbles: true, cancelable: true, view: elWin, clientX: cx, clientY: cy }));
                      }
                      return JSON.stringify({
                        clicked: true,
                        tagName: el.tagName || '',
                        frame: __frame || '',
                        text: (el.innerText || el.value || el.getAttribute?.('aria-label') || '').trim().slice(0, 120)
                      });
                    })()
                """.trimIndent()
                val raw = parseJson(evalJsSync(session, script, 5_000L))
                if (raw.optBoolean("needNativeTouch", false)) {
                    val vw = raw.optDouble("vw", session.width.toDouble()).coerceAtLeast(1.0)
                    val vh = raw.optDouble("vh", session.height.toDouble()).coerceAtLeast(1.0)
                    dispatchNativeWebViewTap(session, raw.optDouble("topX", 0.0), raw.optDouble("topY", 0.0), vw, vh)
                    raw.remove("needNativeTouch")
                    raw.put("clicked", true).put("nativeTouch", true)
                } else {
                    raw
                }
            } else {
                val rawX = spec.optDouble("x", 0.0)
                val rawY = spec.optDouble("y", 0.0)
                val vpMeta = parseJson(
                    evalJsSync(
                        session,
                        "JSON.stringify({ vw: window.innerWidth || document.documentElement.clientWidth || ${session.width}, vh: window.innerHeight || document.documentElement.clientHeight || ${session.height} })",
                        2_000L,
                    ),
                )
                val liveVw = vpMeta.optInt("vw", session.lastViewportWidth.takeIf { it > 0 } ?: session.width)
                val liveVh = vpMeta.optInt("vh", session.lastViewportHeight.takeIf { it > 0 } ?: session.height)
                val (vx, vy) = mapBrowserClickCoords(
                    x = rawX,
                    y = rawY,
                    coordSpace = coordSpace,
                    lastImageWidth = session.lastScreenshotWidth,
                    lastImageHeight = session.lastScreenshotHeight,
                    viewportWidth = liveVw,
                    viewportHeight = liveVh,
                )
                if (nativeTouch) {
                    dispatchNativeWebViewTap(session, vx, vy, liveVw.toDouble(), liveVh.toDouble())
                    JSONObject().put("clicked", true).put("nativeTouch", true).put("x", vx).put("y", vy)
                } else {
                    val pointScript = """
                        (() => {
                          let doc = document;
                          let win = window;
                          let lx = $vx;
                          let ly = $vy;
                          let frameLabel = '';
                          let el = null;
                          let crossOriginIframe = false;
                          for (let depth = 0; depth < 6; depth++) {
                            el = doc.elementFromPoint ? doc.elementFromPoint(lx, ly) : null;
                            if (!el) break;
                            while (el && el.shadowRoot && el.shadowRoot.elementFromPoint) {
                              const inner = el.shadowRoot.elementFromPoint(lx, ly);
                              if (!inner || inner === el) break;
                              el = inner;
                            }
                            if (el && (el.tagName === 'IFRAME' || el.tagName === 'FRAME')) {
                              const r = el.getBoundingClientRect();
                              let childDoc = null;
                              try { childDoc = el.contentDocument; } catch (_) {}
                              if (childDoc && childDoc.elementFromPoint) {
                                lx = lx - r.left - (el.clientLeft || 0);
                                ly = ly - r.top - (el.clientTop || 0);
                                doc = childDoc;
                                win = el.contentWindow || win;
                                frameLabel = el.id ? ('#' + el.id) : (el.name ? ('iframe[name="' + el.name + '"]') : 'iframe');
                                continue;
                              } else {
                                crossOriginIframe = true;
                                break;
                              }
                            }
                            break;
                          }
                          if (crossOriginIframe) {
                            return JSON.stringify({ needNativeTouch: true, crossOriginIframe: true, tagName: 'IFRAME' });
                          }
                          if (!el) return JSON.stringify({ clicked: false, reason: 'no_element_at_point' });
                          if (typeof el.focus === 'function') el.focus();
                          const MouseEvt = win.MouseEvent || MouseEvent;
                          for (const evType of ['pointerdown', 'mousedown', 'pointerup', 'mouseup']) {
                            el.dispatchEvent(new MouseEvt(evType, { bubbles: true, cancelable: true, view: win, clientX: lx, clientY: ly }));
                          }
                          if (typeof el.click === 'function') {
                            el.click();
                          } else {
                            el.dispatchEvent(new MouseEvt('click', { bubbles: true, cancelable: true, view: win, clientX: lx, clientY: ly }));
                          }
                          return JSON.stringify({
                            clicked: true,
                            tagName: el.tagName || '',
                            frame: frameLabel,
                            x: Math.round($vx),
                            y: Math.round($vy),
                            text: (el.innerText || el.value || el.getAttribute?.('aria-label') || '').trim().slice(0, 120)
                          });
                        })()
                    """.trimIndent()
                    val raw = parseJson(evalJsSync(session, pointScript, 5_000L))
                    if (raw.optBoolean("needNativeTouch", false)) {
                        dispatchNativeWebViewTap(session, vx, vy, liveVw.toDouble(), liveVh.toDouble())
                        raw.remove("needNativeTouch")
                        raw.put("clicked", true).put("nativeTouch", true).put("x", Math.round(vx)).put("y", Math.round(vy))
                    } else {
                        raw
                    }
                }
            }
            if (waitMs > 0L) Thread.sleep(waitMs)
            val meta = parseJson(evalJsSync(session, "JSON.stringify({ url: location.href, title: document.title || '' })", 3_000L))
            val finalUrl = meta.optString("url").takeIf { it.isNotEmpty() } ?: session.currentUrl
            val finalTitle = meta.optString("title").takeIf { it.isNotEmpty() } ?: session.title
            if (finalUrl.isNotEmpty()) session.currentUrl = finalUrl
            if (finalTitle.isNotEmpty()) session.title = finalTitle
            session.touch()
            publishUiState()
            if (!res.optBoolean("clicked", false)) {
                res.put("ok", false)
            }
            res.put("sessionId", session.id).put("url", finalUrl).put("title", finalTitle)
        }
    }

    fun type(spec: JSONObject): JSONObject {
        val session = requireSession(spec.optString("sessionId"))
        val ref = normalizeBrowserRef(spec.optString("ref"))
        val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
        if (ref == null && selector == null) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "type 需要提供 ref 或 selector 参数。"))
        }
        val text = spec.optString("text", "")
        val clear = spec.optBoolean("clear", true)
        val submit = spec.optBoolean("submit", false)
        val waitMs = spec.optLong("waitMs", 150L).coerceIn(0L, 30_000L)
        val qText = JSONObject.quote(text)
        val script = """
            (() => {
              ${buildTargetResolveJs(ref, selector)}
              if (!el) return JSON.stringify({ typed: false, reason: ${JSONObject.quote(if (ref != null) "ref_not_found" else "selector_not_found")} });
              el.scrollIntoView({ behavior: 'instant', block: 'center' });
              if (typeof el.focus === 'function') el.focus();
              const elWin = (el.ownerDocument && el.ownerDocument.defaultView) || window;
              const nextVal = ${if (clear) qText else "((el.value || el.textContent || '') + $qText)"};
              const TextAreaCtor = elWin.HTMLTextAreaElement || HTMLTextAreaElement;
              const InputCtor = elWin.HTMLInputElement || HTMLInputElement;
              const proto = el instanceof TextAreaCtor
                ? TextAreaCtor.prototype
                : (el instanceof InputCtor ? InputCtor.prototype : null);
              const setter = proto ? Object.getOwnPropertyDescriptor(proto, 'value')?.set : null;
              if (setter) {
                setter.call(el, nextVal);
              } else if ('value' in el) {
                el.value = nextVal;
              } else if (el.isContentEditable) {
                el.textContent = nextVal;
              }
              const Evt = elWin.Event || Event;
              const KbdEvt = elWin.KeyboardEvent || KeyboardEvent;
              el.dispatchEvent(new Evt('input', { bubbles: true }));
              el.dispatchEvent(new Evt('change', { bubbles: true }));
              if (${if (submit) "true" else "false"}) {
                el.dispatchEvent(new KbdEvt('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true }));
                el.dispatchEvent(new KbdEvt('keyup', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                if (el.form && typeof el.form.requestSubmit === 'function') el.form.requestSubmit();
                else if (el.form && typeof el.form.submit === 'function') el.form.submit();
              }
              return JSON.stringify({ typed: true, frame: __frame || '', valueLength: String(nextVal).length });
            })()
        """.trimIndent()
        return withSessionLock(session, actionLabel = "正在输入内容…") {
            val res = parseJson(evalJsSync(session, script, 5_000L))
            if (waitMs > 0L) Thread.sleep(waitMs)
            val meta = parseJson(evalJsSync(session, "JSON.stringify({ url: location.href, title: document.title || '' })", 3_000L))
            val finalUrl = meta.optString("url").takeIf { it.isNotEmpty() } ?: session.currentUrl
            val finalTitle = meta.optString("title").takeIf { it.isNotEmpty() } ?: session.title
            if (finalUrl.isNotEmpty()) session.currentUrl = finalUrl
            if (finalTitle.isNotEmpty()) session.title = finalTitle
            session.touch()
            publishUiState()
            if (!res.optBoolean("typed", false)) {
                res.put("ok", false)
            }
            res.put("sessionId", session.id).put("url", finalUrl).put("title", finalTitle)
        }
    }

    fun select(spec: JSONObject): JSONObject {
        val session = requireSession(spec.optString("sessionId"))
        val ref = normalizeBrowserRef(spec.optString("ref"))
        val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
        if (ref == null && selector == null) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "select 需要提供 ref 或 selector 参数。"))
        }
        val targetValue = if (spec.has("value") && !spec.isNull("value")) spec.optString("value") else null
        val targetLabel = spec.optString("label").trim().ifEmpty { spec.optString("text").trim() }.takeIf { it.isNotEmpty() }
        if (targetValue == null && targetLabel == null) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "select 需要提供 value 或 label/text 参数。"))
        }
        val waitMs = spec.optLong("waitMs", 150L).coerceIn(0L, 30_000L)
        val qVal = if (targetValue != null) JSONObject.quote(targetValue) else "null"
        val qLabel = if (targetLabel != null) JSONObject.quote(targetLabel) else "null"
        val script = """
            (() => {
              ${buildTargetResolveJs(ref, selector)}
              if (!el) return JSON.stringify({ selected: false, reason: ${JSONObject.quote(if (ref != null) "ref_not_found" else "selector_not_found")} });
              if (el.tagName !== 'SELECT') return JSON.stringify({ selected: false, reason: 'not_a_select_element', tagName: el.tagName || '' });
              el.scrollIntoView({ behavior: 'instant', block: 'center' });
              const wantVal = $qVal;
              const wantLabel = $qLabel;
              const opts = Array.from(el.options || []);
              let match = null;
              if (wantVal !== null) match = opts.find(o => o.value === wantVal) || null;
              if (!match && wantLabel !== null) {
                const wl = wantLabel.toLowerCase();
                match = opts.find(o => (o.text || '').trim() === wantLabel)
                  || opts.find(o => (o.text || '').trim().toLowerCase().includes(wl))
                  || null;
              }
              if (!match) {
                return JSON.stringify({
                  selected: false,
                  reason: 'option_not_found',
                  options: opts.slice(0, 30).map(o => ({ value: o.value, label: (o.text || '').trim() }))
                });
              }
              const elWin = (el.ownerDocument && el.ownerDocument.defaultView) || window;
              const Evt = elWin.Event || Event;
              el.value = match.value;
              match.selected = true;
              el.dispatchEvent(new Evt('input', { bubbles: true }));
              el.dispatchEvent(new Evt('change', { bubbles: true }));
              return JSON.stringify({ selected: true, frame: __frame || '', value: match.value, label: (match.text || '').trim() });
            })()
        """.trimIndent()
        return withSessionLock(session, actionLabel = "正在选择下拉项…") {
            val res = parseJson(evalJsSync(session, script, 5_000L))
            if (waitMs > 0L) Thread.sleep(waitMs)
            val finalUrl = (decodeJsValue(evalJsSync(session, "location.href", 3_000L)) as? String)
                ?.takeIf { it.isNotEmpty() } ?: session.currentUrl
            if (finalUrl.isNotEmpty()) session.currentUrl = finalUrl
            session.touch()
            if (!res.optBoolean("selected", false)) res.put("ok", false)
            res.put("sessionId", session.id).put("url", finalUrl)
        }
    }

    fun pressKey(spec: JSONObject): JSONObject {
        val session = requireSession(spec.optString("sessionId"))
        val rawKey = spec.optString("key").trim()
        if (rawKey.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "press_key 需要提供 key 参数（如 Enter / Escape / Tab / ArrowDown）。"))
        }
        val ref = normalizeBrowserRef(spec.optString("ref"))
        val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
        val waitMs = spec.optLong("waitMs", 150L).coerceIn(0L, 30_000L)
        val qKey = JSONObject.quote(rawKey)
        val targetBlock = if (ref != null || selector != null) {
            """
                ${buildTargetResolveJs(ref, selector)}
                if (!el) return JSON.stringify({ pressed: false, reason: ${JSONObject.quote(if (ref != null) "ref_not_found" else "selector_not_found")} });
                if (typeof el.focus === 'function') el.focus();
            """.trimIndent()
        } else {
            """
                let el = document.activeElement || document.body || document.documentElement;
                for (let d = 0; d < 4 && el && (el.tagName === 'IFRAME' || el.tagName === 'FRAME'); d++) {
                  let cd = null;
                  try { cd = el.contentDocument; } catch (_) {}
                  if (!cd || !cd.activeElement) break;
                  el = cd.activeElement;
                }
            """.trimIndent()
        }
        val script = """
            (() => {
              $targetBlock
              const elWin = (el && el.ownerDocument && el.ownerDocument.defaultView) || window;
              const KbdEvt = elWin.KeyboardEvent || KeyboardEvent;
              const key = $qKey;
              const map = {
                Enter: { code: 'Enter', keyCode: 13 },
                Escape: { code: 'Escape', keyCode: 27 },
                Tab: { code: 'Tab', keyCode: 9 },
                Backspace: { code: 'Backspace', keyCode: 8 },
                Space: { code: 'Space', keyCode: 32 },
                ' ': { code: 'Space', keyCode: 32 },
                ArrowDown: { code: 'ArrowDown', keyCode: 40 },
                ArrowUp: { code: 'ArrowUp', keyCode: 38 },
                ArrowLeft: { code: 'ArrowLeft', keyCode: 37 },
                ArrowRight: { code: 'ArrowRight', keyCode: 39 },
                PageDown: { code: 'PageDown', keyCode: 34 },
                PageUp: { code: 'PageUp', keyCode: 33 },
                Home: { code: 'Home', keyCode: 36 },
                End: { code: 'End', keyCode: 35 },
              };
              const info = map[key] || { code: key.length === 1 ? ('Key' + key.toUpperCase()) : key, keyCode: key.length === 1 ? key.toUpperCase().charCodeAt(0) : 0 };
              const normKey = key === 'Space' ? ' ' : key;
              const init = { key: normKey, code: info.code, keyCode: info.keyCode, which: info.keyCode, bubbles: true, cancelable: true };
              const downNotCanceled = el.dispatchEvent(new KbdEvt('keydown', init));
              el.dispatchEvent(new KbdEvt('keypress', init));
              el.dispatchEvent(new KbdEvt('keyup', init));
              if (normKey === 'Enter' && downNotCanceled && el && el.form) {
                if (typeof el.form.requestSubmit === 'function') el.form.requestSubmit();
                else if (typeof el.form.submit === 'function') el.form.submit();
              }
              return JSON.stringify({ pressed: true, key: normKey, targetTag: el ? (el.tagName || '') : '' });
            })()
        """.trimIndent()
        return withSessionLock(session, actionLabel = "正在发送按键…") {
            val res = parseJson(evalJsSync(session, script, 5_000L))
            if (waitMs > 0L) Thread.sleep(waitMs)
            val meta = parseJson(evalJsSync(session, "JSON.stringify({ url: location.href, title: document.title || '' })", 3_000L))
            val finalUrl = meta.optString("url").takeIf { it.isNotEmpty() } ?: session.currentUrl
            val finalTitle = meta.optString("title").takeIf { it.isNotEmpty() } ?: session.title
            if (finalUrl.isNotEmpty()) session.currentUrl = finalUrl
            if (finalTitle.isNotEmpty()) session.title = finalTitle
            session.touch()
            publishUiState()
            if (!res.optBoolean("pressed", false)) res.put("ok", false)
            res.put("sessionId", session.id).put("url", finalUrl).put("title", finalTitle)
        }
    }

    fun wait(spec: JSONObject): JSONObject {
        val session = requireSession(spec.optString("sessionId"))
        val waitForSelector = spec.optString("waitForSelector").trim().ifEmpty { spec.optString("selector").trim() }.takeIf { it.isNotEmpty() }
        val waitForText = spec.optString("waitForText").trim().ifEmpty { spec.optString("text").trim() }.takeIf { it.isNotEmpty() }
        val waitForUrl = spec.optString("waitForUrl").trim().ifEmpty { spec.optString("url").trim() }.takeIf { it.isNotEmpty() }
        val waitMs = spec.optLong("waitMs", 0L).coerceIn(0L, 30_000L)
        val timeoutMs = spec.optLong("timeoutMs", 10_000L).coerceIn(500L, 30_000L)
        val startMs = System.currentTimeMillis()
        return withSessionLock(session, actionLabel = "正在等待页面就绪…") {
            if (waitForSelector == null && waitForText == null && waitForUrl == null) {
                val sleepMs = if (waitMs > 0L) waitMs else 1_000L
                Thread.sleep(sleepMs)
                val meta = parseJson(evalJsSync(session, "JSON.stringify({ url: location.href, title: document.title || '' })", 3_000L))
                val url = meta.optString("url").ifEmpty { session.currentUrl }
                val title = meta.optString("title").ifEmpty { session.title }
                if (url.isNotEmpty()) session.currentUrl = url
                if (title.isNotEmpty()) session.title = title
                return@withSessionLock JSONObject()
                    .put("sessionId", session.id)
                    .put("matched", true)
                    .put("elapsedMs", System.currentTimeMillis() - startMs)
                    .put("url", url)
                    .put("title", title)
            }
            val deadline = startMs + timeoutMs
            val qSel = waitForSelector?.let { JSONObject.quote(it) } ?: "null"
            val qText = waitForText?.let { JSONObject.quote(it) } ?: "null"
            val qUrl = waitForUrl?.let { JSONObject.quote(it) } ?: "null"
            val checkJs = """
                (() => {
                  const sel = $qSel;
                  const txt = $qText;
                  const u = $qUrl;
                  const collectDocs = (doc, depth, out) => {
                    if (!doc || depth > 3 || out.length > 16) return;
                    out.push(doc);
                    const iframes = doc.querySelectorAll ? doc.querySelectorAll('iframe, frame') : [];
                    for (let i = 0; i < iframes.length; i++) {
                      let cd = null;
                      try { cd = iframes[i].contentDocument; } catch (_) {}
                      if (cd) collectDocs(cd, depth + 1, out);
                    }
                  };
                  const docs = [];
                  collectDocs(document, 0, docs);
                  let ok = true;
                  if (sel !== null) {
                    ok = docs.some(d => { try { return Boolean(d.querySelector(sel)); } catch (_) { return false; } });
                  }
                  if (ok && txt !== null) {
                    ok = docs.some(d => ((d.body && d.body.innerText) || '').includes(txt));
                  }
                  if (ok && u !== null && !location.href.includes(u)) ok = false;
                  return JSON.stringify({ matched: ok, url: location.href, title: document.title || '' });
                })()
            """.trimIndent()
            var lastMeta = JSONObject()
            var matched = false
            while (System.currentTimeMillis() < deadline && !session.destroyed && !session.renderProcessGone) {
                val rem = (deadline - System.currentTimeMillis()).coerceIn(300L, 2_500L)
                lastMeta = parseJson(evalJsSync(session, checkJs, rem))
                if (lastMeta.optBoolean("matched", false)) {
                    matched = true
                    break
                }
                val pause = (deadline - System.currentTimeMillis()).coerceIn(0L, 140L)
                if (pause > 0L) Thread.sleep(pause)
            }
            if (matched && waitMs > 0L) {
                Thread.sleep(waitMs.coerceAtMost(5_000L))
            }
            val url = lastMeta.optString("url").ifEmpty { session.currentUrl }
            val title = lastMeta.optString("title").ifEmpty { session.title }
            if (url.isNotEmpty()) session.currentUrl = url
            if (title.isNotEmpty()) session.title = title
            publishUiState()
            JSONObject().apply {
                put("sessionId", session.id)
                put("matched", matched)
                if (!matched) put("ok", false)
                put("elapsedMs", System.currentTimeMillis() - startMs)
                put("url", url)
                put("title", title)
            }
        }
    }

    fun navigateHistory(spec: JSONObject, action: String): JSONObject {
        val session = requireSession(spec.optString("sessionId"))
        val timeoutMs = spec.optLong("timeoutMs", 12_000L).coerceIn(1_000L, 30_000L)
        val waitMs = spec.optLong("waitMs", 250L).coerceIn(0L, 10_000L)
        val label = when (action) {
            "back" -> "正在返回上一页…"
            "forward" -> "正在前进到下一页…"
            else -> "正在刷新页面…"
        }
        return withSessionLock(session, actionLabel = label) {
            val gen = session.navGeneration.incrementAndGet()
            val waiter = NavWaiter(gen, CountDownLatch(1))
            session.activeNav.getAndSet(waiter)?.latch?.countDown()
            val triggered = AtomicBoolean(false)
            val triggerLatch = CountDownLatch(1)
            try {
                mainHandler.post {
                    try {
                        if (!session.destroyed && !session.renderProcessGone) {
                            when (action) {
                                "back" -> if (session.webView.canGoBack()) {
                                    session.webView.goBack()
                                    triggered.set(true)
                                }
                                "forward" -> if (session.webView.canGoForward()) {
                                    session.webView.goForward()
                                    triggered.set(true)
                                }
                                else -> {
                                    session.webView.reload()
                                    triggered.set(true)
                                }
                            }
                        }
                    } finally {
                        triggerLatch.countDown()
                    }
                }
                triggerLatch.await(2_000L, TimeUnit.MILLISECONDS)
                if (triggered.get()) {
                    waiter.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
                    if (waitMs > 0L) Thread.sleep(waitMs)
                }
            } finally {
                session.activeNav.compareAndSet(waiter, null)
            }
            val meta = parseJson(evalJsSync(session, "JSON.stringify({ url: location.href, title: document.title || '' })", 3_000L))
            val url = meta.optString("url").ifEmpty { session.currentUrl }
            val title = meta.optString("title").ifEmpty { session.title }
            if (url.isNotEmpty()) session.currentUrl = url
            if (title.isNotEmpty()) session.title = title
            mainHandler.post { syncNavFlagsOnMain(session) }
            JSONObject().apply {
                put("sessionId", session.id)
                put("action", action)
                put("navigated", triggered.get())
                put("url", url)
                put("title", title)
                put("canGoBack", session.canGoBack)
                put("canGoForward", session.canGoForward)
            }
        }
    }

    fun scroll(spec: JSONObject): JSONObject {
        val session = requireSession(spec.optString("sessionId"))
        val ref = normalizeBrowserRef(spec.optString("ref"))
        val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
        val position = spec.optString("position").trim().lowercase()
        val script = when {
            ref != null || selector != null -> {
                """
                    (() => {
                      ${buildTargetResolveJs(ref, selector)}
                      if (el) el.scrollIntoView({ behavior: 'instant', block: 'center' });
                      return JSON.stringify({ found: Boolean(el), scrollX: window.scrollX||0, scrollY: window.scrollY||0, scrollHeight: Math.max(document.documentElement.scrollHeight||0, document.body?document.body.scrollHeight:0) });
                    })()
                """.trimIndent()
            }
            position == "bottom" -> {
                """
                    (() => {
                      const h = Math.max(document.documentElement.scrollHeight||0, document.body?document.body.scrollHeight:0);
                      window.scrollTo({ left: 0, top: h, behavior: 'instant' });
                      return JSON.stringify({ scrollX: window.scrollX||0, scrollY: window.scrollY||0, scrollHeight: h });
                    })()
                """.trimIndent()
            }
            position == "top" -> {
                """
                    (() => {
                      window.scrollTo({ left: 0, top: 0, behavior: 'instant' });
                      return JSON.stringify({ scrollX: window.scrollX||0, scrollY: window.scrollY||0, scrollHeight: Math.max(document.documentElement.scrollHeight||0, document.body?document.body.scrollHeight:0) });
                    })()
                """.trimIndent()
            }
            spec.has("deltaX") || spec.has("deltaY") -> {
                val dx = spec.optInt("deltaX", 0)
                val dy = spec.optInt("deltaY", 0)
                """
                    (() => {
                      window.scrollBy({ left: $dx, top: $dy, behavior: 'instant' });
                      return JSON.stringify({ scrollX: window.scrollX||0, scrollY: window.scrollY||0, scrollHeight: Math.max(document.documentElement.scrollHeight||0, document.body?document.body.scrollHeight:0) });
                    })()
                """.trimIndent()
            }
            else -> {
                val x = spec.optInt("x", 0)
                val y = spec.optInt("y", 0)
                """
                    (() => {
                      window.scrollTo({ left: $x, top: $y, behavior: 'instant' });
                      return JSON.stringify({ scrollX: window.scrollX||0, scrollY: window.scrollY||0, scrollHeight: Math.max(document.documentElement.scrollHeight||0, document.body?document.body.scrollHeight:0) });
                    })()
                """.trimIndent()
            }
        }
        return withSessionLock(session, actionLabel = "正在滚动页面…") {
            val res = parseJson(evalJsSync(session, script, 5_000L))
            waitRafSettle(session)
            session.touch()
            res.put("sessionId", session.id)
        }
    }

    fun pdf(context: Context, spec: JSONObject): JSONObject {
        val session = requireSession(spec.optString("sessionId"))
        val outFile = MediaPathResolver.resolveOutputFile(
            context,
            spec.optString("outputPath").takeIf { it.isNotBlank() },
            "browser_${session.id}_${System.currentTimeMillis()}.pdf",
        )
        val options = WebViewPdfExporter.parseOptions(spec)
        val meta = withSessionLock(session, actionLabel = "正在导出 PDF…") {
            val metrics = parseJson(
                evalJsSync(
                    session,
                    "JSON.stringify({ scrollH: Math.max(document.documentElement.scrollHeight||0, document.body?document.body.scrollHeight:0, window.innerHeight||${session.height}), viewH: window.innerHeight||${session.height}, scrollY: window.scrollY||0 })",
                    3_000L,
                ),
            )
            val scrollH = metrics.optDouble("scrollH", session.height.toDouble())
            val viewH = metrics.optDouble("viewH", session.height.toDouble()).coerceAtLeast(1.0)
            val origScrollCssY = metrics.optInt("scrollY", 0)
            val pxPerCss = session.height.toDouble() / viewH
            val docHeightPx = Math.round(scrollH * pxPerCss).toInt().coerceAtLeast(session.height)
            try {
                WebViewPdfExporter.export(
                    webView = session.webView,
                    viewportWidthPx = session.width,
                    documentHeightPx = docHeightPx,
                    outFile = outFile,
                    options = options,
                    viewportHeightPx = session.height,
                    scrollToY = { targetYPx ->
                        val targetCssY = Math.round(targetYPx / pxPerCss).toInt()
                        evalJsSync(session, "window.scrollTo({left:0,top:$targetCssY,behavior:'instant'})", 3_000L)
                        waitRafSettle(session)
                    },
                )
            } finally {
                runCatching { evalJsSync(session, "window.scrollTo({left:0,top:$origScrollCssY,behavior:'instant'})", 2_000L) }
            }
        }
        session.touch()
        return JSONObject().apply {
            put("sessionId", session.id)
            put("path", MediaPathResolver.toGuestPath(context, outFile))
            put("hostPath", outFile.absolutePath)
            put("pages", meta.optInt("pages", 1))
            put("pageWidthPt", meta.optInt("pageWidthPt"))
            put("pageHeightPt", meta.optInt("pageHeightPt"))
            put("truncated", meta.optBoolean("truncated", false))
            put("bytes", outFile.length())
        }
    }

    fun extract(spec: JSONObject): JSONObject {
        val session = requireSession(spec.optString("sessionId"))
        val includeHtml = spec.optBoolean("includeHtml", false)
        val maxLinks = spec.optInt("maxLinks", 200).coerceIn(0, 2000)
        val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
        return withSessionLock(session, actionLabel = "正在提取页面内容…") {
            val parsed = extractDom(session, includeHtml, maxLinks, selector, deadlineMs = null)
            session.touch()
            parsed.apply {
                put("sessionId", session.id)
                put("console", synchronized(session.consoleLog) { JSONArray(session.consoleLog.toList()) })
                session.lastError?.let { put("lastError", it) }
            }
        }
    }

    fun screenshot(context: Context, spec: JSONObject): JSONObject {
        val session = requireSession(spec.optString("sessionId"))
        val format = spec.optString("format", "png").trim().lowercase()
        val fullPage = spec.optBoolean("fullPage", false)
        val annotate = spec.optBoolean("annotate", false)
        val maxHeight = spec.optInt("maxHeight", DEFAULT_FULL_PAGE_MAX_HEIGHT)
            .coerceIn(session.height, HARD_FULL_PAGE_MAX_HEIGHT)
        val (ext, compressFmt, defaultQuality) = when (format) {
            "jpg", "jpeg" -> Triple("jpg", Bitmap.CompressFormat.JPEG, 92)
            "webp" -> {
                val webpFmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
                Triple("webp", webpFmt, 90)
            }
            else -> Triple("png", Bitmap.CompressFormat.PNG, 100)
        }
        val quality = spec.optInt("quality", defaultQuality).coerceIn(1, 100)
        val outFile = MediaPathResolver.resolveOutputFile(
            context,
            spec.optString("outputPath").takeIf { it.isNotBlank() },
            "browser_${session.id}_${System.currentTimeMillis()}.$ext",
        )
        var truncated = false
        var fullScrollHeightPx = session.height
        var annotatedElements: JSONArray? = null
        var viewportW = session.width
        var viewportH = session.height
        var captureMethod = "software_canvas"
        val bmp = withSessionLock(session, actionLabel = if (annotate) "正在标注并截取网页…" else "正在截取网页…") {
            val vpMeta = parseJson(
                evalJsSync(
                    session,
                    "JSON.stringify({ vw: window.innerWidth || document.documentElement.clientWidth || ${session.width}, vh: window.innerHeight || document.documentElement.clientHeight || ${session.height} })",
                    2_000L,
                ),
            )
            viewportW = vpMeta.optInt("vw", session.width).coerceAtLeast(1)
            viewportH = vpMeta.optInt("vh", session.height).coerceAtLeast(1)
            if (annotate && !fullPage) {
                val snap = runInteractiveSnapshot(
                    session = session,
                    maxElements = spec.optInt("maxElements", 80).coerceIn(10, 200),
                    maxChars = 500,
                    viewportOnly = true,
                    selector = null,
                    drawSomBadges = true,
                )
                annotatedElements = snap.optJSONArray("elements")
                waitRafSettle(session)
            }
            try {
                if (fullPage) {
                    val res = captureFullPageBitmap(session, maxHeight)
                    truncated = res.truncated
                    fullScrollHeightPx = res.scrollHeightPx
                    captureMethod = res.captureMethod
                    res.bitmap
                } else {
                    val res = captureSessionBitmap(session)
                    captureMethod = res.method
                    res.bitmap
                }
            } finally {
                if (annotate && !fullPage) {
                    clearSomBadges(session)
                }
            }
        }
        val outWidth: Int
        val outHeight: Int
        try {
            outWidth = bmp.width
            outHeight = bmp.height
            BufferedOutputStream(FileOutputStream(outFile), FILE_BUFFER_BYTES).use { stream ->
                bmp.compress(compressFmt, quality, stream)
            }
        } finally {
            bmp.recycle()
        }
        if (!fullPage) {
            session.lastScreenshotWidth = outWidth
            session.lastScreenshotHeight = outHeight
            session.lastViewportWidth = viewportW
            session.lastViewportHeight = viewportH
        }
        session.touch()
        return JSONObject().apply {
            put("sessionId", session.id)
            put("hardware", captureMethod == "pixel_copy" || captureMethod == "virtual_display")
            put("captureMethod", captureMethod)
            put("format", ext)
            put("fullPage", fullPage)
            if (annotate && !fullPage) {
                put("annotated", true)
                annotatedElements?.let { put("elements", it) }
            }
            if (fullPage) {
                put("truncated", truncated)
                put("scrollHeightPx", fullScrollHeightPx)
            }
            put("path", MediaPathResolver.toGuestPath(context, outFile))
            put("hostPath", outFile.absolutePath)
            put("width", outWidth)
            put("height", outHeight)
            put("viewportWidth", viewportW)
            put("viewportHeight", viewportH)
            if (!fullPage && outWidth > 0 && outHeight > 0) {
                put("coordScaleX", Math.round(viewportW * 1000.0 / outWidth) / 1000.0)
                put("coordScaleY", Math.round(viewportH * 1000.0 / outHeight) / 1000.0)
            }
            put("bytes", outFile.length())
        }
    }

    fun network(spec: JSONObject): JSONObject {
        val session = requireSession(spec.optString("sessionId"))
        val filter = spec.optString("filter").trim().lowercase()
        val clear = spec.optBoolean("clear", false)
        val limit = spec.optInt("limit", 200).coerceIn(1, 2000)
        val items = synchronized(session.networkLog) {
            val snapshot = session.networkLog.toList()
            val filtered = if (filter.isEmpty()) {
                snapshot
            } else {
                snapshot.filter { it.optString("url").lowercase().contains(filter) }
            }
            if (clear) session.networkLog.clear()
            filtered.takeLast(limit)
        }
        session.touch()
        return JSONObject().apply {
            put("sessionId", session.id)
            put("count", items.size)
            put("requests", JSONArray(items))
        }
    }

    fun cookies(spec: JSONObject): JSONObject {
        val url = spec.optString("url").trim()
        val sessionId = spec.optString("sessionId").trim()
        // Never silently fall back to global CookieManager when caller explicitly targeted a sessionId.
        val session = if (sessionId.isNotEmpty()) requireSession(sessionId) else resolveActiveSessionOrNull()
        val targetUrl = url.ifEmpty { session?.currentUrl ?: "" }
        val cm = session?.cookieManager() ?: CookieManager.getInstance()
        val mergedSpec = mergeCookieSpec(spec)
        if (mergedSpec != null) {
            applyCookies(cm, mergedSpec, targetUrl, deadlineMs = null)
        }
        cm.flush()
        val value = if (targetUrl.isNotEmpty()) cm.getCookie(targetUrl) ?: "" else ""
        return JSONObject().apply {
            session?.let { put("sessionId", it.id) }
            put("url", targetUrl)
            put("isolatedProfile", session?.isolatedProfile == true)
            put("cookies", value)
        }
    }

    /**
     * Human-in-the-loop handoff: opens the live headed browser overlay for the user to solve
     * login / CAPTCHA / 2FA / confirmation, waits until the user taps Done or Cancel (or timeout),
     * then returns the updated page URL, title, and DOM summary to the AI.
     */
    fun requestUser(context: Context, spec: JSONObject): JSONObject {
        requireBackgroundThread("requestUser")
        val rawUrl = spec.optString("url").trim()
        val htmlPath = spec.optString("htmlPath").trim()
        val inlineHtml = if (spec.has("html") && !spec.isNull("html")) spec.optString("html") else ""
        val requestedSessionId = spec.optString("sessionId").trim()

        val displayMode = runCatching { DeviceCapabilityStore.get(context).getBrowserDisplayMode() }
            .getOrDefault(BrowserDisplayMode.Background)
        currentDisplayMode = displayMode

        val session = if (rawUrl.isNotEmpty() || htmlPath.isNotEmpty() || inlineHtml.isNotEmpty()) {
            val openSpec = JSONObject(spec.toString()).put("headed", false)
            val opened = open(context, openSpec)
            requireSession(opened.optString("sessionId"))
        } else if (requestedSessionId.isNotEmpty()) {
            requireSession(requestedSessionId)
        } else {
            resolveActiveSessionOrNull() ?: throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "request_user 需要现有浏览器会话或提供 url 参数。",
                    hint = "传入 url 参数，或先调用 web_browser(action=\"open\", url=...) 打开页面。",
                ),
            )
        }

        val reason = spec.optString("reason").trim().ifEmpty {
            "请在页面中完成操作（如登录、验证码或确认），完成后点击下方按钮继续。"
        }
        val timeoutMs = spec.optLong("timeoutMs", DEFAULT_USER_REQUEST_TIMEOUT_MS)
            .coerceIn(15_000L, MAX_USER_REQUEST_TIMEOUT_MS)
        val reqId = "req_${UUID.randomUUID().toString().replace("-", "").take(8)}"
        val holder = PendingUserRequestHolder(
            info = BrowserUserRequest(
                requestId = reqId,
                sessionId = session.id,
                reason = reason,
                createdAtMs = System.currentTimeMillis(),
            ),
            latch = CountDownLatch(1),
        )

        val previous = pendingUserRequestHolder
        pendingUserRequestHolder = holder
        previous?.let {
            it.cancelled.set(true)
            it.latch.countDown()
        }
        val autoOverlayMode = resolveAutoBrowserOverlayMode(
            mode = displayMode,
            requestedHeaded = true,
            isUserRequest = true,
            isChatForeground = chatForeground,
        )
        activeOverlaySessionId = session.id
        blankTabActive = false
        if (autoOverlayMode != BrowserOverlayMode.Hidden && overlayMode == BrowserOverlayMode.Hidden) {
            overlayMode = autoOverlayMode
        }
        restoreFloatingOnChatReturn = false
        userTakeover = true
        lastActiveSessionId = session.id
        publishUiState()

        val finished = try {
            holder.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } finally {
            if (pendingUserRequestHolder === holder) {
                pendingUserRequestHolder = null
            }
            userTakeover = false
            val keepFloatingInFollowMode = displayMode == BrowserDisplayMode.Floating &&
                !holder.cancelled.get() &&
                chatForeground &&
                isOverlayVisible
            overlayMode = if (keepFloatingInFollowMode) {
                BrowserOverlayMode.Floating
            } else {
                BrowserOverlayMode.Hidden
            }
            restoreFloatingOnChatReturn = false
            publishUiState()
        }

        val cancelled = holder.cancelled.get()
        val timedOut = !finished && !cancelled
        val completed = finished && !cancelled

        var finalUrl = session.currentUrl
        var finalTitle = session.title
        var textSnippet = ""
        if (!session.destroyed && !session.renderProcessGone) {
            runCatching {
                val info = withSessionLock(session, actionLabel = "正在读取页面状态…", allowDuringUserTakeover = true) {
                    extractDom(session, includeHtml = false, maxLinks = 30, selector = null, deadlineMs = System.currentTimeMillis() + 8_000L)
                }
                finalUrl = info.optString("url").ifEmpty { finalUrl }
                finalTitle = info.optString("title").ifEmpty { finalTitle }
                textSnippet = info.optString("text").take(3_000)
                if (finalUrl.isNotEmpty()) session.currentUrl = finalUrl
                if (finalTitle.isNotEmpty()) session.title = finalTitle
            }
        }
        publishUiState()

        return JSONObject().apply {
            put("sessionId", session.id)
            put("completed", completed)
            put("cancelled", cancelled)
            put("timedOut", timedOut)
            put("url", finalUrl)
            put("title", finalTitle)
            if (textSnippet.isNotEmpty()) put("text", textSnippet)
        }
    }

    /** Called by the Compose overlay when the user finishes or cancels a `request_user` handoff. */
    fun completeUserRequest(requestId: String, cancelled: Boolean) {
        val holder = pendingUserRequestHolder ?: return
        if (holder.info.requestId != requestId) return
        if (cancelled) holder.cancelled.set(true)
        holder.latch.countDown()
    }

    /**
     * Immediately pauses (`webView.onPause()`) all currently headless sessions so background
     * tabs consume ~0% CPU/GPU while staying warm in memory for follow-up turns.
     */
    fun freezeAllHeadlessSessions(): Int {
        var count = 0
        val pendingSessionId = pendingUserRequestHolder?.info?.sessionId
        for (s in sessions.values.toList()) {
            if (s.destroyed || s.renderProcessGone || s.isHeaded || s.frozen) continue
            if (s.id == pendingSessionId) continue
            count++
            mainHandler.post { freezeSessionOnMain(s) }
        }
        return count
    }

    /**
     * Called when the user switches Pi chat sessions: closes active tab WebViews cleanly so
     * previous chat pages never leak or drain CPU, while keeping persistent logins intact.
     */
    fun onChatSessionSwitched(): Int {
        cancelPendingUserRequest()
        overlayMode = BrowserOverlayMode.Hidden
        restoreFloatingOnChatReturn = false
        userTakeover = false
        blankTabActive = false
        return closeAllSessions()
    }

    // -------------------------------------------------------- Headed UI Controls ----

    /**
     * Tracks whether the user is currently on the main Chat screen (no Settings/Workbench/Terminal/
     * Sessions overlay covering it). AI-triggered auto-opening is strictly gated on this flag so
     * floating windows never linger over non-Chat screens, and cleanly restore when returning.
     */
    fun setChatForeground(inChat: Boolean) {
        val changed = chatForeground != inChat
        chatForeground = inChat
        if (!changed) return
        if (!inChat) {
            if (overlayMode == BrowserOverlayMode.Floating) {
                restoreFloatingOnChatReturn = true
                overlayMode = BrowserOverlayMode.Hidden
                publishUiState()
            }
            return
        }
        if (overlayMode == BrowserOverlayMode.Hidden) {
            val req = pendingUserRequestHolder?.info
            if (req != null && sessions.containsKey(req.sessionId)) {
                activeOverlaySessionId = req.sessionId
                blankTabActive = false
                overlayMode = BrowserOverlayMode.Floating
                restoreFloatingOnChatReturn = false
                publishUiState()
            } else if (restoreFloatingOnChatReturn) {
                restoreFloatingOnChatReturn = false
                val hasAlive = sessions.values.any { !it.destroyed && !it.renderProcessGone }
                if (hasAlive) {
                    overlayMode = BrowserOverlayMode.Floating
                    publishUiState()
                }
            }
        }
    }

    fun syncDisplayMode(mode: BrowserDisplayMode) {
        if (currentDisplayMode != mode) {
            currentDisplayMode = mode
            publishUiState()
        }
    }

    /**
     * Opens the unified interactive browser overlay. Defaults to the draggable/resizable
     * [BrowserOverlayMode.Floating] window so headed sessions never force full-screen unless
     * the user explicitly expands (or [fullScreen] is requested).
     */
    fun openOverlay(sessionId: String? = null, fullScreen: Boolean = false) {
        val targetId = sessionId?.takeIf { sessions.containsKey(it) }
            ?: activeOverlaySessionId?.takeIf { sessions.containsKey(it) }
            ?: lastActiveSessionId?.takeIf { sessions.containsKey(it) }
            ?: sessions.values.filter { !it.destroyed && !it.renderProcessGone }.maxByOrNull { it.lastUsedMs }?.id
        activeOverlaySessionId = targetId
        blankTabActive = false
        restoreFloatingOnChatReturn = false
        overlayMode = if (fullScreen || overlayMode == BrowserOverlayMode.FullScreen) {
            BrowserOverlayMode.FullScreen
        } else {
            BrowserOverlayMode.Floating
        }
        publishUiState()
    }

    fun setOverlayMode(mode: BrowserOverlayMode) {
        if (mode == BrowserOverlayMode.Hidden) {
            hideOverlay()
            return
        }
        restoreFloatingOnChatReturn = false
        if (overlayMode != mode) {
            overlayMode = mode
            publishUiState()
        }
    }

    fun hideOverlay() {
        val pending = pendingUserRequestHolder
        if (pending != null) {
            pending.cancelled.set(true)
            pending.latch.countDown()
        }
        overlayMode = BrowserOverlayMode.Hidden
        restoreFloatingOnChatReturn = false
        userTakeover = false
        blankTabActive = false
        publishUiState()
    }

    fun setUserTakeover(enabled: Boolean) {
        if (pendingUserRequestHolder != null && !enabled) return
        userTakeover = enabled
        publishUiState()
    }

    fun selectOverlaySession(sessionId: String) {
        val s = sessions[sessionId] ?: return
        if (s.destroyed || s.renderProcessGone) return
        activeOverlaySessionId = s.id
        lastActiveSessionId = s.id
        blankTabActive = false
        s.touch()
        publishUiState()
    }

    fun startNewBlankTab() {
        blankTabActive = true
        if (overlayMode == BrowserOverlayMode.Hidden) {
            overlayMode = BrowserOverlayMode.Floating
        }
        publishUiState()
    }

    /**
     * Navigates the active headed tab — or opens a fresh user tab — directly from the built-in
     * browser URL bar (`⋯ → 内置浏览器`). Safe to call from the UI/main thread.
     */
    fun navigateFromUser(context: Context, rawInput: String, sessionId: String? = null) {
        val normalized = normalizeUserBrowserInput(rawInput)
        if (normalized.isEmpty()) return
        val appContext = context.applicationContext
        val targetSession = if (blankTabActive && sessionId == null) {
            null
        } else {
            val id = sessionId ?: activeOverlaySessionId
            id?.let { sessions[it] }?.takeUnless { it.destroyed || it.renderProcessGone }
        }

        mainHandler.post {
            if (targetSession != null && !targetSession.destroyed && !targetSession.renderProcessGone) {
                cancelIdleFreeze(targetSession)
                resumeSessionOnMain(targetSession)
                targetSession.lastError = null
                targetSession.currentUrl = normalized
                targetSession.loading = true
                targetSession.progress = 12
                targetSession.touch()
                lastActiveSessionId = targetSession.id
                activeOverlaySessionId = targetSession.id
                blankTabActive = false
                targetSession.webView.loadUrl(normalized)
                publishUiState()
                return@post
            }

            evictOldestIfAtCapacity()
            val id = "br_${UUID.randomUUID().toString().replace("-", "").take(8)}"
            val created = runCatching {
                createSession(
                    appContext = appContext,
                    id = id,
                    width = 430,
                    height = 932,
                    preferHardware = true,
                    isolatedProfile = false,
                    userAgent = "mobile",
                    darkMode = null,
                    initScript = null,
                    blockMedia = false,
                    blockUrls = emptyList(),
                    requestCwd = null,
                    deadlineMs = null,
                )
            }.getOrNull() ?: return@post
            created.desktopMode = false
            created.currentUrl = normalized
            created.loading = true
            created.progress = 12
            val prev = sessions.put(id, created)
            if (prev != null && prev !== created) teardownSession(prev)
            lastActiveSessionId = created.id
            activeOverlaySessionId = created.id
            blankTabActive = false
            if (overlayMode == BrowserOverlayMode.Hidden) {
                overlayMode = BrowserOverlayMode.Floating
            }
            scheduleIdleReaper()
            created.webView.loadUrl(normalized)
            publishUiState()
        }
    }

    fun goBack(sessionId: String) {
        val s = sessions[sessionId] ?: return
        mainHandler.post {
            if (!s.destroyed && !s.renderProcessGone && s.webView.canGoBack()) {
                s.webView.goBack()
                s.touch()
                syncNavFlagsOnMain(s)
            }
        }
    }

    fun goForward(sessionId: String) {
        val s = sessions[sessionId] ?: return
        mainHandler.post {
            if (!s.destroyed && !s.renderProcessGone && s.webView.canGoForward()) {
                s.webView.goForward()
                s.touch()
                syncNavFlagsOnMain(s)
            }
        }
    }

    fun reloadOrStop(sessionId: String) {
        val s = sessions[sessionId] ?: return
        mainHandler.post {
            if (s.destroyed || s.renderProcessGone) return@post
            cancelIdleFreeze(s)
            resumeSessionOnMain(s)
            if (s.loading) {
                s.webView.stopLoading()
                s.loading = false
                s.progress = 100
            } else {
                s.loading = true
                s.progress = 15
                s.webView.reload()
            }
            s.touch()
            publishUiState()
        }
    }

    fun toggleDesktopMode(context: Context, sessionId: String) {
        val s = sessions[sessionId] ?: return
        val appContext = context.applicationContext
        mainHandler.post {
            if (s.destroyed || s.renderProcessGone) return@post
            cancelIdleFreeze(s)
            resumeSessionOnMain(s)
            val nextDesktop = !s.desktopMode
            s.desktopMode = nextDesktop
            val defaultUa = runCatching { WebSettings.getDefaultUserAgent(appContext) }.getOrNull()
            s.webView.settings.apply {
                userAgentString = if (nextDesktop) {
                    buildDesktopUserAgent(defaultUa)
                } else {
                    buildMobileUserAgent(defaultUa) ?: defaultUa ?: userAgentString
                }
                applyClientHints(this, nextDesktop)
                // Both mobile (`width=device-width`) and desktop (`width=1280`) require wide viewport
                // + overview mode on Android WebView so `<meta name="viewport">` scales accurately.
                useWideViewPort = true
                loadWithOverviewMode = true
            }
            s.webView.setInitialScale(0)
            s.loading = true
            s.progress = 15
            val liveUrl = runCatching { s.webView.url }.getOrNull()?.takeIf { it.isNotBlank() } ?: s.currentUrl
            val targetUrl = normalizeUrlForViewMode(liveUrl, toDesktop = nextDesktop)
            if (targetUrl.startsWith("http://", ignoreCase = true) || targetUrl.startsWith("https://", ignoreCase = true)) {
                s.currentUrl = targetUrl
                s.webView.loadUrl(targetUrl, mapOf("Cache-Control" to "no-cache"))
            } else {
                s.webView.reload()
            }
            s.touch()
            publishUiState()
        }
    }

    fun closeSessionFromUser(sessionId: String) {
        destroySession(sessionId)
        if (sessions.isEmpty()) {
            overlayMode = BrowserOverlayMode.Hidden
            restoreFloatingOnChatReturn = false
            userTakeover = false
            blankTabActive = false
            publishUiState()
        }
    }

    fun clearPersistentBrowsingData(context: Context) {
        mainHandler.post {
            runCatching {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    val profile = ProfileStore.getInstance().getProfile(PERSISTENT_PROFILE_NAME)
                    profile?.cookieManager?.removeAllCookies(null)
                    profile?.cookieManager?.flush()
                    profile?.webStorage?.deleteAllData()
                } else {
                    CookieManager.getInstance().removeAllCookies(null)
                    CookieManager.getInstance().flush()
                    WebStorage.getInstance().deleteAllData()
                }
            }
            for (s in sessions.values.toList()) {
                if (!s.destroyed && !s.renderProcessGone) {
                    runCatching { s.webView.clearCache(true) }
                }
            }
        }
    }

    /**
     * Moves a live session's single [WebView] from its offscreen container into the foreground
     * Compose [FrameLayout] host, switching its [MutableContextWrapper] to [activity] so IME,
     * `<select>` dialogs, and touch zoom work natively without reloading the page.
     */
    @SuppressLint("ClickableViewAccessibility")
    fun attachSessionToHeadedHost(
        sessionId: String,
        host: FrameLayout,
        activity: Activity,
        onUserTouch: (() -> Unit)? = null,
    ) {
        val s = sessions[sessionId] ?: return
        if (s.destroyed || s.renderProcessGone) return
        cancelIdleFreeze(s)
        resumeSessionOnMain(s)
        val wv = s.webView
        // Detach from VirtualDisplay Presentation and hide Presentation window so secondary display
        // never competes with the Activity window for InputMethodManager / focus on MIUI/HyperOS.
        (wv.parent as? ViewGroup)?.removeView(wv)
        runCatching { s.presentation?.hide() }
        s.contextWrapper.baseContext = activity
        host.isFocusable = true
        host.isFocusableInTouchMode = false
        host.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        host.removeAllViews()
        wv.setLayerType(View.LAYER_TYPE_NONE, null)
        wv.isVerticalScrollBarEnabled = true
        wv.isHorizontalScrollBarEnabled = false
        wv.overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        wv.settings.apply {
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            applyClientHints(this, s.desktopMode)
        }
        wv.setInitialScale(0)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) {
            runCatching { WebViewCompat.setAudioMuted(wv, false) }
        }
        wv.isFocusable = true
        wv.isFocusableInTouchMode = true
        wv.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                onUserTouch?.invoke()
                if (!v.hasFocus()) {
                    v.requestFocus()
                    v.requestFocusFromTouch()
                }
            }
            false
        }
        host.addView(
            wv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        runCatching {
            wv.onResume()
            wv.resumeTimers()
        }
        s.isHeaded = true
        s.attachedHostContainer = WeakReference(host)
        wv.post {
            if (s.isHeaded && !s.destroyed && !s.renderProcessGone) {
                wv.requestFocus()
                wv.requestFocusFromTouch()
            }
        }
        if (s.desktopMode) {
            applyHeadedViewportOverrideOnMain(s)
        }
        syncNavFlagsOnMain(s)
    }

    /**
     * Returns a session's [WebView] cleanly back to its offscreen headless host when the user
     * minimizes the overlay or switches tabs, preserving DOM, cookies, and JS state.
     */
    fun detachSessionFromHeadedHost(sessionId: String, host: FrameLayout? = null) {
        val s = sessions[sessionId] ?: return
        if (s.destroyed || s.renderProcessGone) return
        val currentHost = s.attachedHostContainer?.get()
        if (host != null && currentHost != null && currentHost !== host) return
        val wv = s.webView
        wv.setOnTouchListener(null)
        runCatching {
            val imm = wv.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(wv.windowToken, 0)
        }
        wv.clearFocus()
        (wv.parent as? ViewGroup)?.removeView(wv)
        s.attachedHostContainer = null
        s.isHeaded = false
        s.contextWrapper.baseContext = s.headlessContext
        wv.isVerticalScrollBarEnabled = false
        wv.isHorizontalScrollBarEnabled = false
        wv.overScrollMode = View.OVER_SCROLL_NEVER
        wv.settings.apply {
            setSupportZoom(false)
            builtInZoomControls = false
            useWideViewPort = false
            loadWithOverviewMode = false
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) {
            runCatching { WebViewCompat.setAudioMuted(wv, true) }
        }
        val headlessBox = s.headlessContainer
        if (s.hardware && headlessBox != null && s.presentation != null) {
            synchronized(s.readerLock) {
                s.lastHardwareFrame.getAndSet(null)?.let { old ->
                    runCatching { if (!old.isRecycled) old.recycle() }
                }
            }
            headlessBox.removeAllViews()
            headlessBox.addView(wv, FrameLayout.LayoutParams(s.width, s.height))
            runCatching { s.presentation.show() }
            runCatching {
                wv.onResume()
                wv.resumeTimers()
                wv.invalidate()
            }
        } else {
            wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            layoutOffscreenWebView(wv, s.width, s.height)
        }
        s.touch()
        scheduleIdleFreeze(s)
        publishUiState()
    }

    fun close(spec: JSONObject): JSONObject {
        val id = spec.optString("sessionId").trim()
        if (id.isEmpty() || id == "*") {
            val count = closeAllSessions()
            return JSONObject().put("closedAll", count)
        }
        val existed = destroySession(id)
        return JSONObject().put("sessionId", id).put("closed", existed)
    }

    /** Closes and releases all active browser sessions. */
    fun closeAllSessions(): Int {
        cancelPendingUserRequest()
        val keys = sessions.keys.toList()
        var closed = 0
        for (key in keys) {
            if (destroySession(key)) closed++
        }
        lastActiveSessionId = null
        activeOverlaySessionId = null
        overlayMode = BrowserOverlayMode.Hidden
        restoreFloatingOnChatReturn = false
        userTakeover = false
        blankTabActive = false
        publishUiState()
        return closed
    }

    /** Memory pressure hook wired into [app.pi.ui.PiMemoryTrimmer]. */
    fun trimMemory(aggressive: Boolean) {
        if (aggressive) {
            // Preserve a currently headed tab if user is actively interacting; otherwise release everything.
            val activeHeaded = activeOverlaySessionId?.takeIf { isOverlayVisible }
            if (activeHeaded == null) {
                closeAllSessions()
            } else {
                for (key in sessions.keys.toList()) {
                    if (key != activeHeaded) destroySession(key)
                }
            }
        } else {
            freezeAllHeadlessSessions()
            pruneIdleSessions()
        }
    }

    fun listSessions(): JSONObject {
        pruneIdleSessions()
        val arr = JSONArray()
        for (s in sessions.values.sortedBy { it.createdAtMs }) {
            if (s.destroyed || s.renderProcessGone) continue
            arr.put(
                JSONObject().apply {
                    put("sessionId", s.id)
                    put("url", s.currentUrl)
                    put("title", s.title)
                    put("width", s.width)
                    put("height", s.height)
                    put("hardware", s.hardware && s.virtualDisplay != null)
                    put("headed", s.isHeaded)
                    put("frozen", s.frozen)
                    put("isolatedProfile", s.isolatedProfile)
                    put("darkMode", s.darkMode)
                    put("blockMedia", s.blockMedia)
                    put("lastUsedMs", s.lastUsedMs)
                    s.lastError?.let { put("lastError", it) }
                },
            )
        }
        return JSONObject().put("count", arr.length()).put("sessions", arr)
    }

    /**
     * Derives a clean Desktop Chrome User-Agent matching this device's real Chromium WebView
     * version so sites serve full desktop pages instead of mobile H5 views.
     */
    internal fun buildDesktopUserAgent(defaultAndroidUa: String?): String =
        buildDesktopBrowserUserAgent(defaultAndroidUa)

    internal fun buildMobileUserAgent(defaultAndroidUa: String?): String? =
        buildMobileBrowserUserAgent(defaultAndroidUa)

    internal fun resolveUserAgent(requested: String?, defaultAndroidUa: String?): String? =
        resolveBrowserUserAgent(requested, defaultAndroidUa)

    internal fun normalizeUrlForViewMode(rawUrl: String, toDesktop: Boolean): String =
        normalizeBrowserUrlForViewMode(rawUrl, toDesktop)

    /**
     * Synchronizes Chromium User-Agent Client Hints (`Sec-CH-UA-Mobile` / `Sec-CH-UA-Platform`)
     * with the active Desktop/Mobile mode so modern sites that check Client Hints instead of
     * `User-Agent` serve the requested site variant.
     */
    private fun applyClientHints(settings: WebSettings, desktop: Boolean) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) return
        runCatching {
            val base = WebSettingsCompat.getUserAgentMetadata(settings)
            val updated = UserAgentMetadata.Builder(base)
                .setMobile(!desktop)
                .setPlatform(if (desktop) "Linux" else "Android")
                .apply {
                    if (desktop) {
                        setArchitecture("x86")
                        setBitness(64)
                    }
                }
                .build()
            WebSettingsCompat.setUserAgentMetadata(settings, updated)
        }
    }

    /**
     * Enforces a real 1280px desktop layout viewport when a Desktop-mode tab is displayed inside
     * the headed phone overlay so responsive `@media (min-width: 1024px)` sites genuinely switch
     * to desktop layout instead of staying stuck at phone `device-width`.
     */
    private fun applyHeadedViewportOverrideOnMain(session: BrowserSession) {
        if (session.destroyed || session.renderProcessGone || !session.isHeaded || !session.desktopMode) return
        val wv = session.webView
        val density = wv.resources.displayMetrics.density.coerceAtLeast(1f)
        val screenDp = ((wv.width.takeIf { it > 0 } ?: wv.resources.displayMetrics.widthPixels) / density)
            .coerceIn(320f, 1280f)
        val scale = (screenDp / 1280f).coerceIn(0.25f, 1.0f)
        val scaleStr = String.format(java.util.Locale.US, "%.3f", scale)
        val js = """
            (function(){
              try {
                var head = document.head || document.documentElement;
                if (!head) return;
                var content = 'width=1280, initial-scale=$scaleStr, minimum-scale=0.2, maximum-scale=5.0, user-scalable=yes';
                var metas = document.querySelectorAll('meta[name="viewport"]');
                if (metas.length > 0) {
                  metas[0].setAttribute('content', content);
                  for (var i = 1; i < metas.length; i++) metas[i].remove();
                } else {
                  var m = document.createElement('meta');
                  m.setAttribute('name', 'viewport');
                  m.setAttribute('content', content);
                  head.appendChild(m);
                }
              } catch(e) {}
            })();
        """.trimIndent()
        runCatching { wv.evaluateJavascript(js, null) }
    }

    /**
     * Navigation allowlist for offscreen WebViews:
     * - Always allows `http://`, `https://`, `about:blank`, `data:`, and `blob:`.
     * - When [allowLocalSchemes] is true (`web_browser`), also allows `file://`.
     * - Always blocks external app deep-link schemes (`baiduboxapp://`, `intent://`, `market://`,
     *   `tel:`, `alipays://`, `weixin://`, etc.) so websites never hijack Android Intents or pull
     *   external apps to the foreground over Pi.
     */
    internal fun shouldBlockNavigationUrl(rawUrl: String?, allowLocalSchemes: Boolean = true): Boolean {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return true
        if (trimmed.equals("about:blank", ignoreCase = true)) return false
        val colon = trimmed.indexOf(':')
        if (colon <= 0) return true
        val scheme = trimmed.substring(0, colon).lowercase()
        return when (scheme) {
            "http", "https", "data", "blob" -> false
            "file" -> !allowLocalSchemes
            else -> true
        }
    }

    private fun resolveOpenTarget(
        context: Context,
        rawUrl: String,
        htmlPath: String,
        inlineHtml: String,
    ): OpenTarget? {
        if (htmlPath.isNotEmpty()) {
            return buildLocalFileTarget(context, htmlPath, suffix = "")
        }
        if (inlineHtml.isNotEmpty()) {
            val workspaceDir = MediaPathResolver.currentRequestCwd()?.let { File(it) }?.takeIf { it.isDirectory }
                ?: runCatching { DeviceWorkspace.resolveHostDir(context) }.getOrNull()?.takeIf { it.isDirectory }
            val explicitHttpBase = rawUrl.takeIf {
                it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
            }
            val baseUrl = explicitHttpBase ?: if (workspaceDir != null) {
                "https://$LOCAL_ASSET_DOMAIN$LOCAL_ASSET_PREFIX"
            } else {
                "https://$LOCAL_ASSET_DOMAIN/"
            }
            return OpenTarget.InlineHtml(inlineHtml, baseUrl, localBaseDir = workspaceDir)
        }
        if (rawUrl.isNotEmpty()) {
            val lower = rawUrl.lowercase()
            if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("data:") || lower == "about:blank") {
                return OpenTarget.Url(rawUrl, localBaseDir = null, allowLocalMedia = false)
            }
            if (lower.startsWith("file://")) {
                val suffixIdx = rawUrl.indexOfAny(charArrayOf('?', '#'))
                val pathPart = if (suffixIdx >= 0) rawUrl.substring(0, suffixIdx) else rawUrl
                val suffix = if (suffixIdx >= 0) rawUrl.substring(suffixIdx) else ""
                val localPath = Uri.decode(pathPart.removePrefix("file://"))
                return buildLocalFileTarget(context, localPath, suffix)
            }
            if (!rawUrl.contains("://")) {
                val suffixIdx = rawUrl.indexOfAny(charArrayOf('?', '#'))
                val pathPart = if (suffixIdx >= 0) rawUrl.substring(0, suffixIdx) else rawUrl
                val suffix = if (suffixIdx >= 0) rawUrl.substring(suffixIdx) else ""
                return buildLocalFileTarget(context, pathPart, suffix)
            }
            throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "不支持的 URL 协议：$rawUrl（支持 http://、https://、data:、about:blank、file:// 或本地文件路径）。",
                ),
            )
        }
        return null
    }

    private fun buildLocalFileTarget(context: Context, localPath: String, suffix: String): OpenTarget.Url {
        val file = MediaPathResolver.resolveExistingFile(context, localPath)
        val parentDir = file.parentFile ?: file
        val encodedName = Uri.encode(file.name)
        return OpenTarget.Url(
            url = "https://$LOCAL_ASSET_DOMAIN$LOCAL_ASSET_PREFIX$encodedName$suffix",
            localBaseDir = parentDir,
            allowLocalMedia = true,
        )
    }

    private fun resolveActiveSessionOrNull(): BrowserSession? {
        val preferred = lastActiveSessionId?.let { sessions[it] }
            ?.takeUnless { it.destroyed || it.renderProcessGone }
        if (preferred != null) return preferred
        return sessions.values
            .filter { !it.destroyed && !it.renderProcessGone }
            .maxByOrNull { it.lastUsedMs }
    }

    // -------------------------------------------------------------- Internals ----

    private fun isMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

    private fun requireBackgroundThread(operation: String) {
        if (isMainThread()) {
            throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.ERROR,
                    "$operation 不可在主线程同步阻塞调用，请在后台线程执行以避免死锁。",
                ),
            )
        }
    }

    private fun publishUiState() {
        val alive = sessions.values
            .filter { !it.destroyed && !it.renderProcessGone }
            .sortedBy { it.createdAtMs }
        val tabs = alive.map { s ->
            BrowserTabSummary(
                id = s.id,
                url = s.currentUrl,
                title = s.title,
                loading = s.loading,
                progress = s.progress,
                canGoBack = s.canGoBack,
                canGoForward = s.canGoForward,
                frozen = s.frozen,
                desktopMode = s.desktopMode,
                isolatedProfile = s.isolatedProfile,
                lastError = s.lastError,
            )
        }
        val resolvedActiveId = activeOverlaySessionId?.takeIf { id -> alive.any { it.id == id } }
            ?: lastActiveSessionId?.takeIf { id -> alive.any { it.id == id } }
            ?: alive.lastOrNull()?.id
        activeOverlaySessionId = resolvedActiveId
        _uiState.value = BrowserUiState(
            sessions = tabs,
            activeSessionId = resolvedActiveId,
            blankTabActive = blankTabActive && tabs.isNotEmpty(),
            overlayMode = overlayMode,
            userTakeover = userTakeover,
            agentActionLabel = agentActionLabel,
            pendingUserRequest = pendingUserRequestHolder?.info,
            displayMode = currentDisplayMode,
        )
    }

    private fun syncNavFlagsOnMain(s: BrowserSession) {
        if (s.destroyed || s.renderProcessGone) return
        s.canGoBack = runCatching { s.webView.canGoBack() }.getOrDefault(false)
        s.canGoForward = runCatching { s.webView.canGoForward() }.getOrDefault(false)
        val wvUrl = runCatching { s.webView.url }.getOrNull()
        if (!wvUrl.isNullOrBlank()) s.currentUrl = wvUrl
        val wvTitle = runCatching { s.webView.title }.getOrNull()
        if (!wvTitle.isNullOrBlank()) s.title = wvTitle
        publishUiState()
    }

    private fun cancelPendingUserRequest() {
        val pending = pendingUserRequestHolder ?: return
        pendingUserRequestHolder = null
        pending.cancelled.set(true)
        pending.latch.countDown()
    }

    private fun evictOldestIfAtCapacity() {
        if (sessions.size < MAX_SESSIONS) return
        val pendingSessionId = pendingUserRequestHolder?.info?.sessionId
        val candidate = sessions.values
            .filter { !it.isHeaded && it.id != pendingSessionId }
            .minByOrNull { it.lastUsedMs }
            ?: sessions.values.minByOrNull { it.lastUsedMs }
        if (candidate != null) destroySession(candidate.id)
    }

    private fun cancelIdleFreeze(session: BrowserSession) {
        val r = session.freezeRunnable ?: return
        session.freezeRunnable = null
        mainHandler.removeCallbacks(r)
    }

    private fun scheduleIdleFreeze(session: BrowserSession) {
        if (session.destroyed || session.renderProcessGone || session.isHeaded) return
        cancelIdleFreeze(session)
        val r = Runnable {
            session.freezeRunnable = null
            freezeSessionOnMain(session)
        }
        session.freezeRunnable = r
        mainHandler.postDelayed(r, IDLE_PAUSE_MS)
    }

    private fun freezeSessionOnMain(session: BrowserSession) {
        if (session.destroyed || session.renderProcessGone || session.isHeaded || session.frozen) return
        if (pendingUserRequestHolder?.info?.sessionId == session.id) return
        runCatching { session.webView.onPause() }
        session.frozen = true
        publishUiState()
    }

    private fun resumeSessionOnMain(session: BrowserSession) {
        if (session.destroyed || session.renderProcessGone || !session.frozen) return
        runCatching { session.webView.onResume() }
        session.frozen = false
        publishUiState()
    }

    private fun resumeSessionSync(session: BrowserSession) {
        cancelIdleFreeze(session)
        if (!session.frozen) return
        if (isMainThread()) {
            resumeSessionOnMain(session)
            return
        }
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                resumeSessionOnMain(session)
            } finally {
                latch.countDown()
            }
        }
        latch.await(1_500L, TimeUnit.MILLISECONDS)
    }

    private val idleReaperRunnable = object : Runnable {
        override fun run() {
            idleReaperScheduled.set(false)
            if (sessions.isEmpty()) return
            pruneIdleSessions()
            if (sessions.isNotEmpty()) {
                scheduleIdleReaper()
            }
        }
    }

    private fun scheduleIdleReaper() {
        if (sessions.isEmpty()) return
        if (idleReaperScheduled.compareAndSet(false, true)) {
            mainHandler.postDelayed(idleReaperRunnable, IDLE_REAPER_INTERVAL_MS)
        }
    }

    private fun <T> withSessionLock(
        session: BrowserSession,
        actionLabel: String? = null,
        allowDuringUserTakeover: Boolean = false,
        block: () -> T,
    ): T {
        if (!allowDuringUserTakeover && userTakeover && session.isHeaded && pendingUserRequestHolder == null) {
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.BUSY,
                    reason = "用户正在手动操作浏览器页面，AI 操作已暂停。",
                    hint = "请等待用户在浏览器中点击「恢复 AI」或返回会话后再重试。",
                    retryable = true,
                ),
            )
        }
        session.opLock.lock()
        val prevLabel = agentActionLabel
        try {
            if (session.destroyed || session.renderProcessGone) {
                throw DeviceActionException(
                    DeviceDenial(
                        DeviceDenial.NOT_FOUND,
                        "浏览器会话已关闭或渲染进程已退出：${session.id}",
                        hint = "请重新调用 web_browser(action=\"open\", url=...) 创建新会话。",
                    ),
                )
            }
            if (actionLabel != null) {
                agentActionLabel = actionLabel
                publishUiState()
            }
            resumeSessionSync(session)
            return block()
        } finally {
            if (actionLabel != null) {
                agentActionLabel = prevLabel
                publishUiState()
            }
            session.touch()
            if (!session.isHeaded && !session.destroyed && !session.renderProcessGone) {
                scheduleIdleFreeze(session)
            }
            session.opLock.unlock()
        }
    }

    private fun requireSession(id: String): BrowserSession {
        val clean = id.trim()
        val s = if (clean.isNotEmpty()) {
            sessions[clean]
        } else {
            resolveActiveSessionOrNull()
        }
        if (s == null || s.destroyed || s.renderProcessGone) {
            throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.NOT_FOUND,
                    if (clean.isNotEmpty()) "浏览器会话不存在或已关闭：$clean" else "当前没有活动的浏览器会话。",
                    hint = "先调用 web_browser(action=\"open\", url=...) 创建会话。",
                ),
            )
        }
        lastActiveSessionId = s.id
        return s
    }

    private fun remainingBudgetMs(deadlineMs: Long?, defaultMs: Long): Long {
        if (deadlineMs == null) return defaultMs
        return (deadlineMs - System.currentTimeMillis()).coerceIn(0L, defaultMs)
    }

    private fun applyDarkModeSetting(webView: WebView, enabled: Boolean): Boolean {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(webView.settings, enabled)
            webView.setBackgroundColor(if (enabled) Color.BLACK else Color.WHITE)
            return enabled
        }
        return false
    }

    private fun updateExistingSessionConfig(
        appContext: Context,
        session: BrowserSession,
        darkMode: Boolean?,
        userAgent: String?,
        initScript: String?,
        newWidth: Int?,
        newHeight: Int?,
        deadlineMs: Long?,
    ) {
        val needsResize = (newWidth != null && newWidth != session.width) ||
            (newHeight != null && newHeight != session.height)
        if (darkMode == null && userAgent == null && initScript == null && !needsResize) return
        val applyOnMain: () -> Unit = {
            if (!session.destroyed && !session.renderProcessGone) {
                if (darkMode != null) session.darkMode = applyDarkModeSetting(session.webView, darkMode)
                if (userAgent != null) {
                    val defaultUa = runCatching { WebSettings.getDefaultUserAgent(appContext) }.getOrNull()
                    val isDesktop = !userAgent.equals("mobile", ignoreCase = true) && !userAgent.equals("default", ignoreCase = true)
                    session.webView.settings.userAgentString = resolveUserAgent(userAgent, defaultUa) ?: defaultUa
                    applyClientHints(session.webView.settings, isDesktop)
                    session.desktopMode = isDesktop
                }
                if (initScript != null && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    runCatching { session.initScriptHandler?.remove() }
                    session.initScriptHandler = null
                    val h = runCatching { WebViewCompat.addDocumentStartJavaScript(session.webView, initScript, setOf("*")) }.getOrNull()
                    if (h != null) {
                        session.initScriptHandler = h
                        session.initScriptApplied = true
                    }
                }
                if (needsResize) {
                    val w = newWidth ?: session.width
                    val h = newHeight ?: session.height
                    if (session.hardware && session.virtualDisplay != null && session.readerThread != null) {
                        runCatching {
                            val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
                            attachImageReaderListener(
                                reader = newReader,
                                handler = Handler(session.readerThread.looper),
                                readerLock = session.readerLock,
                                captureRequested = session.captureRequested,
                                lastHardwareFrame = session.lastHardwareFrame,
                                frameWaitLatch = session.frameWaitLatch,
                            )
                            session.virtualDisplay.resize(w, h, session.densityDpi)
                            session.virtualDisplay.setSurface(newReader.surface)
                            val oldReader = session.imageReader
                            session.imageReader = newReader
                            session.width = w
                            session.height = h
                            if (!session.isHeaded) {
                                val lp = session.webView.layoutParams
                                if (lp != null) {
                                    lp.width = w
                                    lp.height = h
                                    session.webView.layoutParams = lp
                                } else {
                                    session.webView.layoutParams = FrameLayout.LayoutParams(w, h)
                                }
                                session.webView.requestLayout()
                            }
                            synchronized(session.readerLock) {
                                runCatching { oldReader?.setOnImageAvailableListener(null, null) }
                                runCatching { oldReader?.close() }
                                session.lastHardwareFrame.getAndSet(null)?.let {
                                    runCatching { if (!it.isRecycled) it.recycle() }
                                }
                            }
                        }
                    } else {
                        session.width = w
                        session.height = h
                        if (!session.isHeaded) {
                            layoutOffscreenWebView(session.webView, w, h)
                        }
                    }
                }
            }
        }
        if (isMainThread()) {
            applyOnMain()
            return
        }
        val waitMs = remainingBudgetMs(deadlineMs, 2_000L)
        if (waitMs <= 0L) return
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                applyOnMain()
            } finally {
                latch.countDown()
            }
        }
        latch.await(waitMs, TimeUnit.MILLISECONDS)
    }

    private fun ensureActivityDestroyHook() {
        if (destroyHookRegistered.compareAndSet(false, true)) {
            PiActivityTracker.addDestroyListener { destroyedActivity ->
                for (s in sessions.values.toList()) {
                    if (s.hostActivityRef?.get() === destroyedActivity) {
                        destroySession(s.id)
                    }
                }
            }
        }
    }

    private fun attachImageReaderListener(
        reader: ImageReader,
        handler: Handler,
        readerLock: Any,
        captureRequested: AtomicBoolean,
        lastHardwareFrame: AtomicReference<Bitmap?>,
        frameWaitLatch: AtomicReference<CountDownLatch?>,
    ) {
        reader.setOnImageAvailableListener({ r ->
            runCatching {
                synchronized(readerLock) {
                    val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@synchronized
                    try {
                        // Only allocate & copy ARGB pixels when a capture is actively waiting or no cached frame exists yet.
                        if (captureRequested.get() || lastHardwareFrame.get() == null) {
                            val bmp = imageToBitmap(img)
                            val prev = lastHardwareFrame.getAndSet(bmp)
                            if (prev != null && prev !== bmp && !prev.isRecycled) {
                                runCatching { prev.recycle() }
                            }
                        }
                    } finally {
                        runCatching { img.close() }
                    }
                }
                if (captureRequested.get()) {
                    frameWaitLatch.getAndSet(null)?.countDown()
                }
            }
        }, handler)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createSession(
        appContext: Context,
        id: String,
        width: Int,
        height: Int,
        preferHardware: Boolean,
        isolatedProfile: Boolean,
        userAgent: String?,
        darkMode: Boolean?,
        initScript: String?,
        blockMedia: Boolean,
        blockUrls: List<String>,
        requestCwd: String?,
        deadlineMs: Long?,
    ): BrowserSession {
        ensureActivityDestroyHook()
        val buildOnMain: () -> BrowserSession = {
            PiWebViewBootstrap.ensureWholeDocumentDraw()
            val netLog = ArrayDeque<JSONObject>(MAX_NETWORK_LOG)
            val conLog = ArrayDeque<JSONObject>(MAX_CONSOLE_LOG)
            var vDisplay: VirtualDisplay? = null
            var presentation: Presentation? = null
            var reader: ImageReader? = null
            var readerThread: HandlerThread? = null
            val readerLock = Any()
            val lastHardwareFrame = AtomicReference<Bitmap?>(null)
            val frameWaitLatch = AtomicReference<CountDownLatch?>(null)
            val captureRequested = AtomicBoolean(false)
            var wv: WebView? = null
            var createdProfileName: String? = null
            var createdProfile: Profile? = null
            var initScriptAppliedFlag = false
            var createdInitScriptHandler: androidx.webkit.ScriptHandler? = null
            val densityDpi = 160
            val msgBridge = MsgBridge(UUID.randomUUID().toString().replace("-", ""))
            val supportsWebMsg = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
            val activeActivity = PiActivityTracker.currentActivity()
            var hostContext: Context = appContext

            try {
                if (preferHardware && activeActivity != null) {
                    var tmpReader: ImageReader? = null
                    var tmpThread: HandlerThread? = null
                    var tmpDisplay: VirtualDisplay? = null
                    val hwOk = runCatching {
                        val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                        val imgReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
                        tmpReader = imgReader
                        val thread = HandlerThread("pi-browser-img-$id").apply { start() }
                        tmpThread = thread
                        attachImageReaderListener(
                            reader = imgReader,
                            handler = Handler(thread.looper),
                            readerLock = readerLock,
                            captureRequested = captureRequested,
                            lastHardwareFrame = lastHardwareFrame,
                            frameWaitLatch = frameWaitLatch,
                        )
                        tmpDisplay = dm.createVirtualDisplay(
                            "pi-browser-$id",
                            width,
                            height,
                            densityDpi,
                            imgReader.surface,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                        )
                        val vd = tmpDisplay ?: error("createVirtualDisplay returned null")
                        val rawDisplayCtx = activeActivity.createDisplayContext(vd.display)
                        val pinnedCfg = Configuration(rawDisplayCtx.resources.configuration).apply {
                            this.densityDpi = densityDpi
                            this.fontScale = 1.0f
                            if (darkMode == true) {
                                this.uiMode = (this.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
                            } else if (darkMode == false) {
                                this.uiMode = (this.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_NO
                            }
                        }
                        hostContext = rawDisplayCtx.createConfigurationContext(pinnedCfg)
                    }.isSuccess
                    if (hwOk && tmpDisplay != null && tmpReader != null) {
                        vDisplay = tmpDisplay
                        reader = tmpReader
                        readerThread = tmpThread
                    } else {
                        runCatching { tmpDisplay?.release() }
                        runCatching { tmpReader?.setOnImageAvailableListener(null, null) }
                        runCatching { tmpReader?.close() }
                        runCatching { tmpThread?.quitSafely() }
                        hostContext = appContext
                    }
                }

                val sessionHolder = AtomicReference<BrowserSession?>()
                val contextWrapper = MutableContextWrapper(hostContext)
                var headlessContext: Context = hostContext
                var headlessContainer: FrameLayout? = null

                fun configureBrowserWebView(target: WebView, isSoftware: Boolean): Boolean {
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                        runCatching {
                            val pName = if (isolatedProfile) "pi_br_$id" else PERSISTENT_PROFILE_NAME
                            val store = ProfileStore.getInstance()
                            val p = store.getOrCreateProfile(pName)
                            WebViewCompat.setProfile(target, pName)
                            createdProfileName = pName
                            createdProfile = p
                        }
                    }
                    val cm = createdProfile?.cookieManager ?: CookieManager.getInstance()
                    cm.setAcceptCookie(true)
                    cm.setAcceptThirdPartyCookies(target, true)
                    if (supportsWebMsg) {
                        runCatching {
                            WebViewCompat.addWebMessageListener(
                                target,
                                WEB_MSG_BRIDGE_NAME,
                                setOf("*"),
                            ) { _, message, _, _, _ ->
                                msgBridge.onMessage(message.data)
                            }
                        }
                    }
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) {
                        runCatching { WebViewCompat.setAudioMuted(target, true) }
                    }
                    if (initScript != null && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                        val h = runCatching { WebViewCompat.addDocumentStartJavaScript(target, initScript, setOf("*")) }.getOrNull()
                        if (h != null) {
                            createdInitScriptHandler = h
                            initScriptAppliedFlag = true
                        }
                    }
                    if (isSoftware) {
                        target.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                    }
                    target.setBackgroundColor(Color.WHITE)
                    target.isVerticalScrollBarEnabled = false
                    target.isHorizontalScrollBarEnabled = false
                    target.overScrollMode = View.OVER_SCROLL_NEVER
                    target.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        // Official Android WebView setting recommended alongside postVisualStateCallback
                        // for offscreen WebViews so tiles rasterize instead of flashing black.
                        offscreenPreRaster = true
                        // Local files & media are served strictly via WebViewLocalMediaResponder
                        // on https://pi-local.androidplatform.net/ (with sensitive-path filtering),
                        // so raw file:// / content:// WebView access stays locked down.
                        allowFileAccess = false
                        allowContentAccess = false
                        @Suppress("DEPRECATION")
                        allowFileAccessFromFileURLs = false
                        @Suppress("DEPRECATION")
                        allowUniversalAccessFromFileURLs = false
                        mediaPlaybackRequiresUserGesture = false
                        cacheMode = WebSettings.LOAD_DEFAULT
                        useWideViewPort = false
                        loadWithOverviewMode = false
                        layoutAlgorithm = WebSettings.LayoutAlgorithm.NORMAL
                        textZoom = 100
                        setSupportZoom(false)
                        builtInZoomControls = false
                        val resolvedUa = resolveUserAgent(userAgent, userAgentString)
                        if (resolvedUa != null) userAgentString = resolvedUa
                        val initialDesktop = userAgent.isNullOrBlank() ||
                            userAgent.equals("desktop", ignoreCase = true) ||
                            (!userAgent.equals("mobile", ignoreCase = true) && !userAgent.equals("default", ignoreCase = true))
                        applyClientHints(this, initialDesktop)
                    }
                    val appliedDark = if (darkMode != null) applyDarkModeSetting(target, darkMode) else false
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_CLIENT_BASIC_USAGE)) {
                        runCatching {
                            WebViewCompat.setWebViewRenderProcessClient(
                                target,
                                object : WebViewRenderProcessClient() {
                                    override fun onRenderProcessUnresponsive(
                                        view: WebView,
                                        renderer: WebViewRenderProcess?,
                                    ) {
                                        sessionHolder.get()?.let { s ->
                                            s.lastError = "WebView 渲染进程无响应，已自动终止以防止死锁。"
                                            s.activeNav.get()?.latch?.countDown()
                                        }
                                        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_TERMINATE)) {
                                            runCatching { renderer?.terminate() }
                                        }
                                    }

                                    override fun onRenderProcessResponsive(
                                        view: WebView,
                                        renderer: WebViewRenderProcess?,
                                    ) = Unit
                                },
                            )
                        }
                    }
                    target.webChromeClient = object : WebChromeClient() {
                        override fun onProgressChanged(view: WebView?, newProgress: Int) {
                            sessionHolder.get()?.let { s ->
                                s.progress = newProgress.coerceIn(0, 100)
                                s.loading = newProgress in 1..99
                                publishUiState()
                            }
                        }

                        override fun onReceivedTitle(view: WebView?, title: String?) {
                            sessionHolder.get()?.let { s ->
                                if (!title.isNullOrBlank()) {
                                    s.title = title
                                    publishUiState()
                                }
                            }
                        }

                        override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                            synchronized(conLog) {
                                if (conLog.size >= MAX_CONSOLE_LOG) conLog.removeFirst()
                                conLog.addLast(
                                    JSONObject()
                                        .put("level", msg.messageLevel().name.lowercase())
                                        .put("message", msg.message()),
                                )
                            }
                            return true
                        }

                        private fun recordHeadlessDialog(type: String, message: String?, defaultValue: String? = null) {
                            val s = sessionHolder.get() ?: return
                            synchronized(s.dialogLog) {
                                if (s.dialogLog.size >= MAX_DIALOG_LOG) s.dialogLog.removeFirst()
                                s.dialogLog.addLast(
                                    JSONObject().apply {
                                        put("type", type)
                                        put("message", message.orEmpty().take(300))
                                        if (defaultValue != null) put("defaultValue", defaultValue.take(120))
                                        put("ts", System.currentTimeMillis())
                                    },
                                )
                            }
                        }

                        override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                            if (sessionHolder.get()?.isHeaded == true) return false
                            recordHeadlessDialog("alert", message)
                            result?.confirm()
                            return true
                        }

                        override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                            if (sessionHolder.get()?.isHeaded == true) return false
                            recordHeadlessDialog("confirm", message)
                            result?.confirm()
                            return true
                        }

                        override fun onJsPrompt(
                            view: WebView?,
                            url: String?,
                            message: String?,
                            defaultValue: String?,
                            result: JsPromptResult?,
                        ): Boolean {
                            if (sessionHolder.get()?.isHeaded == true) return false
                            recordHeadlessDialog("prompt", message, defaultValue)
                            result?.confirm(defaultValue ?: "")
                            return true
                        }

                        override fun onJsBeforeUnload(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                            if (sessionHolder.get()?.isHeaded == true) return false
                            recordHeadlessDialog("beforeunload", message)
                            result?.confirm()
                            return true
                        }
                    }
                    target.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView,
                            request: WebResourceRequest,
                        ): Boolean {
                            val reqUrl = request.url?.toString()
                            if (shouldBlockNavigationUrl(reqUrl, allowLocalSchemes = true)) {
                                synchronized(conLog) {
                                    if (conLog.size >= MAX_CONSOLE_LOG) conLog.removeFirst()
                                    conLog.addLast(
                                        JSONObject()
                                            .put("level", "warning")
                                            .put("message", "Blocked external app link: ${reqUrl.orEmpty().take(160)}"),
                                    )
                                }
                                return true
                            }
                            return false
                        }

                        override fun shouldInterceptRequest(
                            view: WebView,
                            request: WebResourceRequest,
                        ): WebResourceResponse? {
                            val sess = sessionHolder.get()
                            if (sess != null && sess.allowLocalMedia) {
                                WebViewLocalMediaResponder.intercept(
                                    context = appContext,
                                    request = request,
                                    baseDir = sess.localMediaBaseDir,
                                    allowLocalMedia = true,
                                    requestCwd = sess.requestCwd,
                                )?.let { return it }
                            }
                            val reqUrl = request.url.toString()
                            val blocked = if (!request.isForMainFrame && sess != null) {
                                shouldBlockRequest(reqUrl, sess.blockMedia, sess.blockUrls)
                            } else {
                                false
                            }
                            val headerObj = JSONObject()
                            request.requestHeaders?.forEach { (k, v) ->
                                val lower = k.lowercase()
                                val safeVal = if (lower == "authorization" || lower == "cookie") "<redacted>" else v.take(256)
                                headerObj.put(k, safeVal)
                            }
                            synchronized(netLog) {
                                if (netLog.size >= MAX_NETWORK_LOG) netLog.removeFirst()
                                netLog.addLast(
                                    JSONObject().apply {
                                        put("url", reqUrl)
                                        put("method", request.method)
                                        put("isMainFrame", request.isForMainFrame)
                                        put("blocked", blocked)
                                        if (headerObj.length() > 0) put("headers", headerObj)
                                        put("ts", System.currentTimeMillis())
                                    },
                                )
                            }
                            if (blocked) {
                                return WebResourceResponse("text/plain", "UTF-8", 204, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                            }
                            return super.shouldInterceptRequest(view, request)
                        }

                        override fun onPageStarted(view: WebView, startedUrl: String?, favicon: Bitmap?) {
                            val s = sessionHolder.get() ?: return
                            if (!startedUrl.isNullOrEmpty()) s.currentUrl = startedUrl
                            s.loading = true
                            s.progress = 10
                            // Unblock any in-flight async eval immediately when navigation tears down the old JS context.
                            s.msgBridge.cancelAll(
                                JSONObject()
                                    .put("navigated", true)
                                    .put("url", startedUrl ?: s.currentUrl)
                                    .toString(),
                            )
                            s.canGoBack = runCatching { view.canGoBack() }.getOrDefault(false)
                            s.canGoForward = runCatching { view.canGoForward() }.getOrDefault(false)
                            val parsed = startedUrl?.let { runCatching { Uri.parse(it) }.getOrNull() }
                            val scheme = parsed?.scheme?.lowercase()
                            if ((scheme == "http" || scheme == "https") && !parsed.host.equals(LOCAL_ASSET_DOMAIN, ignoreCase = true)) {
                                s.allowLocalMedia = false
                                s.localMediaBaseDir = null
                            }
                            publishUiState()
                        }

                        override fun onPageCommitVisible(view: WebView, url: String?) {
                            sessionHolder.get()?.let { s ->
                                if (s.isHeaded && s.desktopMode) {
                                    applyHeadedViewportOverrideOnMain(s)
                                }
                            }
                        }

                        override fun onPageFinished(view: WebView, finishedUrl: String?) {
                            sessionHolder.get()?.let { s ->
                                if (!finishedUrl.isNullOrEmpty()) s.currentUrl = finishedUrl
                                val t = runCatching { view.title }.getOrNull()
                                if (!t.isNullOrBlank()) s.title = t
                                if (s.isHeaded && s.desktopMode) {
                                    applyHeadedViewportOverrideOnMain(s)
                                }
                                s.loading = false
                                s.progress = 100
                                s.canGoBack = runCatching { view.canGoBack() }.getOrDefault(false)
                                s.canGoForward = runCatching { view.canGoForward() }.getOrDefault(false)
                                val waiter = s.activeNav.get()
                                if (waiter != null && waiter.generation == s.navGeneration.get()) {
                                    waiter.latch.countDown()
                                }
                                publishUiState()
                            }
                        }

                        override fun onReceivedError(
                            view: WebView,
                            request: WebResourceRequest,
                            error: WebResourceError,
                        ) {
                            if (request.isForMainFrame) {
                                sessionHolder.get()?.let { s ->
                                    s.lastError = "Load error ${error.errorCode}: ${error.description} (${request.url})"
                                    // Unblock navigateSession immediately on main-frame network/DNS failures.
                                    val waiter = s.activeNav.get()
                                    if (waiter != null && waiter.generation == s.navGeneration.get()) {
                                        waiter.latch.countDown()
                                    }
                                }
                            }
                        }

                        override fun onReceivedHttpError(
                            view: WebView,
                            request: WebResourceRequest,
                            errorResponse: WebResourceResponse,
                        ) {
                            if (request.isForMainFrame) {
                                sessionHolder.get()?.let { s ->
                                    val reason = errorResponse.reasonPhrase?.takeIf { it.isNotBlank() } ?: ""
                                    s.lastError = "HTTP ${errorResponse.statusCode} $reason (${request.url})".trim()
                                }
                            }
                        }

                        override fun onRenderProcessGone(
                            view: WebView,
                            detail: RenderProcessGoneDetail,
                        ): Boolean {
                            val s = sessionHolder.get()
                            if (s != null) {
                                s.renderProcessGone = true
                                s.lastError = if (detail.didCrash()) {
                                    "WebView render process crashed"
                                } else {
                                    "WebView render process killed by system"
                                }
                                s.cancelPendingNavigation()
                                destroySession(s.id)
                            } else {
                                runCatching { (view.parent as? ViewGroup)?.removeView(view) }
                                runCatching { view.destroy() }
                            }
                            return true
                        }
                    }
                    return appliedDark
                }

                var webView = WebView(contextWrapper)
                wv = webView
                var appliedDarkMode = configureBrowserWebView(webView, isSoftware = vDisplay == null)

                var useHardware = false
                if (vDisplay != null && activeActivity != null) {
                    val pres = object : Presentation(activeActivity, vDisplay!!.display) {}
                    pres.window?.apply {
                        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                        setFormat(PixelFormat.TRANSLUCENT)
                        clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                    }
                    val container = FrameLayout(hostContext)
                    container.addView(webView, FrameLayout.LayoutParams(width, height))
                    pres.setContentView(container)
                    val shown = runCatching { pres.show() }.isSuccess
                    if (shown) {
                        presentation = pres
                        headlessContainer = container
                        useHardware = true
                    } else {
                        // Destroy display-bound WebView and recreate a clean appContext WebView for software mode.
                        runCatching { pres.dismiss() }
                        runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
                        runCatching { webView.destroy() }
                        runCatching { vDisplay?.release() }
                        synchronized(readerLock) {
                            runCatching { reader?.setOnImageAvailableListener(null, null) }
                            runCatching { reader?.close() }
                            lastHardwareFrame.getAndSet(null)?.let { runCatching { if (!it.isRecycled) it.recycle() } }
                        }
                        runCatching { readerThread?.quitSafely() }
                        vDisplay = null
                        reader = null
                        readerThread = null
                        presentation = null
                        headlessContainer = null
                        headlessContext = appContext
                        contextWrapper.baseContext = appContext

                        webView = WebView(contextWrapper)
                        wv = webView
                        appliedDarkMode = configureBrowserWebView(webView, isSoftware = true)
                        layoutOffscreenWebView(webView, width, height)
                    }
                } else {
                    layoutOffscreenWebView(webView, width, height)
                }

                val isDesktop = userAgent.isNullOrBlank() ||
                    userAgent.equals("desktop", ignoreCase = true) ||
                    (!userAgent.equals("mobile", ignoreCase = true) && !userAgent.equals("default", ignoreCase = true))

                val s = BrowserSession(
                    id = id,
                    width = width,
                    height = height,
                    hardware = useHardware,
                    webView = webView,
                    contextWrapper = contextWrapper,
                    headlessContext = headlessContext,
                    headlessContainer = headlessContainer,
                    virtualDisplay = vDisplay,
                    presentation = presentation,
                    imageReader = reader,
                    readerThread = readerThread,
                    densityDpi = densityDpi,
                    lastHardwareFrame = lastHardwareFrame,
                    frameWaitLatch = frameWaitLatch,
                    captureRequested = captureRequested,
                    hostActivityRef = if (useHardware && activeActivity != null) WeakReference(activeActivity) else null,
                    profileName = createdProfileName,
                    profile = createdProfile,
                    isolatedProfile = isolatedProfile,
                    msgBridge = msgBridge,
                    supportsWebMessageListener = supportsWebMsg,
                    networkLog = netLog,
                    consoleLog = conLog,
                    readerLock = readerLock,
                    requestCwd = requestCwd,
                    blockMedia = blockMedia,
                    blockUrls = blockUrls,
                    desktopMode = isDesktop,
                    darkMode = appliedDarkMode,
                    initScriptApplied = initScriptAppliedFlag,
                    initScriptHandler = createdInitScriptHandler,
                )
                sessionHolder.set(s)
                s
            } catch (t: Throwable) {
                runCatching { (wv?.parent as? ViewGroup)?.removeView(wv) }
                runCatching { presentation?.dismiss() }
                runCatching { vDisplay?.release() }
                synchronized(readerLock) {
                    runCatching { reader?.setOnImageAvailableListener(null, null) }
                    runCatching { reader?.close() }
                    lastHardwareFrame.getAndSet(null)?.let { runCatching { if (!it.isRecycled) it.recycle() } }
                }
                runCatching { readerThread?.quitSafely() }
                runCatching { wv?.destroy() }
                if (isolatedProfile && createdProfileName != null && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    runCatching { ProfileStore.getInstance().deleteProfile(createdProfileName!!) }
                }
                throw t
            }
        }

        if (isMainThread()) {
            return try {
                buildOnMain()
            } catch (t: Throwable) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "创建无头浏览器失败：${t.message}"))
            }
        }

        val waitBudgetMs = remainingBudgetMs(deadlineMs, 10_000L)
        if (waitBudgetMs <= 0L) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "创建无头浏览器超时。"))
        }

        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<BrowserSession?>()
        val errRef = AtomicReference<Throwable?>()
        mainHandler.post {
            try {
                resultRef.set(buildOnMain())
            } catch (t: Throwable) {
                errRef.set(t)
            } finally {
                latch.countDown()
            }
        }
        latch.await(waitBudgetMs, TimeUnit.MILLISECONDS)
        errRef.get()?.let {
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "创建无头浏览器失败：${it.message}"))
        }
        return resultRef.get()
            ?: throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "创建无头浏览器超时。"))
    }

    internal fun shouldBlockRequest(url: String, blockMedia: Boolean, blockUrls: List<String>): Boolean {
        val lower = url.lowercase()
        for (pattern in blockUrls) {
            if (pattern.isNotEmpty() && lower.contains(pattern)) return true
        }
        if (blockMedia) {
            val cleanPath = lower.substringBefore('?').substringBefore('#')
            val dot = cleanPath.lastIndexOf('.')
            if (dot >= 0 && dot < cleanPath.length - 1) {
                val ext = cleanPath.substring(dot + 1)
                if (ext in BLOCKABLE_MEDIA_EXTS) return true
            }
        }
        return false
    }

    private fun layoutOffscreenWebView(webView: WebView, width: Int, height: Int) {
        val wSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        webView.measure(wSpec, hSpec)
        webView.layout(0, 0, width, height)
    }

    private fun navigateToTarget(
        session: BrowserSession,
        target: OpenTarget,
        headers: Map<String, String>,
        waitMs: Long,
        waitForSelector: String?,
        deadlineMs: Long?,
    ) {
        requireBackgroundThread("navigateToTarget")
        val gen = session.navGeneration.incrementAndGet()
        val waiter = NavWaiter(gen, CountDownLatch(1))
        session.activeNav.getAndSet(waiter)?.latch?.countDown()
        session.lastError = null
        when (target) {
            is OpenTarget.Url -> {
                session.localMediaBaseDir = target.localBaseDir
                session.allowLocalMedia = target.allowLocalMedia
                session.currentUrl = target.url
            }
            is OpenTarget.InlineHtml -> {
                session.localMediaBaseDir = target.localBaseDir
                session.allowLocalMedia = true
                session.currentUrl = target.baseUrl
            }
        }

        try {
            mainHandler.post {
                if (session.destroyed || session.renderProcessGone) {
                    waiter.latch.countDown()
                    return@post
                }
                when (target) {
                    is OpenTarget.Url -> {
                        if (headers.isNotEmpty() && (target.url.startsWith("http://", true) || target.url.startsWith("https://", true))) {
                            session.webView.loadUrl(target.url, headers)
                        } else {
                            session.webView.loadUrl(target.url)
                        }
                    }
                    is OpenTarget.InlineHtml -> {
                        session.webView.loadDataWithBaseURL(target.baseUrl, target.html, "text/html", "UTF-8", null)
                    }
                }
            }
            val loadBudgetMs = remainingBudgetMs(deadlineMs, 25_000L)
            if (loadBudgetMs > 0L) {
                waiter.latch.await(loadBudgetMs, TimeUnit.MILLISECONDS)
            }
        } finally {
            session.activeNav.compareAndSet(waiter, null)
        }

        if (session.destroyed || session.renderProcessGone) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "页面加载期间浏览器会话已退出：${session.lastError ?: session.id}"))
        }

        if (waitMs > 0L) {
            val sleepMs = remainingBudgetMs(deadlineMs, waitMs)
            if (sleepMs > 0L) Thread.sleep(sleepMs)
        }
        if (waitForSelector != null) {
            val checkJs = "(() => { ${buildTargetResolveJs(ref = null, selector = waitForSelector)}; return Boolean(el); })()"
            val selectorBudget = remainingBudgetMs(deadlineMs, 10_000L)
            val pollDeadline = System.currentTimeMillis() + selectorBudget
            while (System.currentTimeMillis() < pollDeadline && !session.destroyed && !session.renderProcessGone) {
                val evalTimeout = (pollDeadline - System.currentTimeMillis()).coerceIn(500L, 3_000L)
                if (evalJsSync(session, checkJs, evalTimeout) == "true") break
                val pause = (pollDeadline - System.currentTimeMillis()).coerceIn(0L, 150L)
                if (pause > 0L) Thread.sleep(pause)
            }
        }
    }

    /**
     * Dispatches a real native Android touch tap (`ACTION_DOWN` -> `ACTION_UP`) directly to
     * [BrowserSession.webView] mapped from CSS viewport coordinates `(vpX, vpY)`. Works across
     * cross-origin `<iframe>`s, WebGL canvases, and `isTrusted`-checked controls.
     */
    private fun dispatchNativeWebViewTap(
        session: BrowserSession,
        vpX: Double,
        vpY: Double,
        viewportWidth: Double,
        viewportHeight: Double,
    ) {
        if (session.destroyed || session.renderProcessGone) return
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                if (session.destroyed || session.renderProcessGone) return@post
                val wv = session.webView
                val viewW = (if (session.isHeaded) wv.width.takeIf { it > 0 } else null) ?: session.width
                val viewH = (if (session.isHeaded) wv.height.takeIf { it > 0 } else null) ?: session.height
                val px = (vpX * viewW.toDouble() / viewportWidth.coerceAtLeast(1.0)).toFloat().coerceIn(0f, (viewW - 1).coerceAtLeast(0).toFloat())
                val py = (vpY * viewH.toDouble() / viewportHeight.coerceAtLeast(1.0)).toFloat().coerceIn(0f, (viewH - 1).coerceAtLeast(0).toFloat())
                val downTime = SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, px, py, 0)
                val up = MotionEvent.obtain(downTime, downTime + 45L, MotionEvent.ACTION_UP, px, py, 0)
                try {
                    wv.dispatchTouchEvent(down)
                    wv.dispatchTouchEvent(up)
                } finally {
                    down.recycle()
                    up.recycle()
                }
            } finally {
                latch.countDown()
            }
        }
        latch.await(2_000L, TimeUnit.MILLISECONDS)
    }

    private fun buildTargetResolveJs(ref: String?, selector: String?): String {
        val refJs = if (ref != null) {
            val qRef = JSONObject.quote(ref)
            """
                const __refMap = window.__piBrowserRefs;
                if (__refMap && typeof __refMap.get === 'function') {
                  const __entry = __refMap.get($qRef);
                  const __cand = __entry && __entry.el ? __entry.el : __entry;
                  if (__cand && __cand.isConnected) {
                    el = __cand;
                    __ox = (__entry && typeof __entry.ox === 'number') ? __entry.ox : 0;
                    __oy = (__entry && typeof __entry.oy === 'number') ? __entry.oy : 0;
                    __frame = (__entry && __entry.frame) ? __entry.frame : '';
                  }
                }
            """.trimIndent()
        } else {
            ""
        }
        val selJs = if (selector != null) {
            val qSel = JSONObject.quote(selector)
            """
                if (!el) {
                  const __q = $qSel;
                  const __pierce = (rootDoc, query) => {
                    const __parts = query.split('>>>').map(p => p.trim()).filter(Boolean);
                    let __cur = rootDoc;
                    let __accX = 0;
                    let __accY = 0;
                    let __frm = '';
                    for (let i = 0; i < __parts.length; i++) {
                      const __found = __cur && __cur.querySelector ? __cur.querySelector(__parts[i]) : null;
                      if (!__found) return null;
                      if (i < __parts.length - 1) {
                        if (__found.shadowRoot) {
                          __cur = __found.shadowRoot;
                        } else if (__found.tagName === 'IFRAME' || __found.tagName === 'FRAME') {
                          let cd = null;
                          try { cd = __found.contentDocument; } catch (_) {}
                          if (!cd) return null;
                          const fr = __found.getBoundingClientRect();
                          __accX += fr.left + (__found.clientLeft || 0);
                          __accY += fr.top + (__found.clientTop || 0);
                          __frm = __found.id ? ('#' + __found.id) : (__found.name || 'iframe');
                          __cur = cd;
                        } else {
                          __cur = __found;
                        }
                      } else {
                        return { el: __found, ox: __accX, oy: __accY, frame: __frm };
                      }
                    }
                    return null;
                  };
                  const __findInFrames = (doc, query, ox, oy, depth) => {
                    if (!doc || depth > 3) return null;
                    let hit = null;
                    try { hit = doc.querySelector(query); } catch (_) {}
                    if (hit) return { el: hit, ox, oy, frame: depth > 0 ? (doc.defaultView?.frameElement?.id ? ('#' + doc.defaultView.frameElement.id) : 'iframe') : '' };
                    const iframes = doc.querySelectorAll ? doc.querySelectorAll('iframe, frame') : [];
                    for (let i = 0; i < iframes.length; i++) {
                      const f = iframes[i];
                      let cd = null;
                      try { cd = f.contentDocument; } catch (_) {}
                      if (!cd) continue;
                      const fr = f.getBoundingClientRect();
                      const res = __findInFrames(cd, query, ox + fr.left + (f.clientLeft || 0), oy + fr.top + (f.clientTop || 0), depth + 1);
                      if (res) return res;
                    }
                    return null;
                  };
                  const __hit = __q.includes('>>>') ? __pierce(document, __q) : __findInFrames(document, __q, 0, 0, 0);
                  if (__hit && __hit.el) {
                    el = __hit.el;
                    __ox = __hit.ox || 0;
                    __oy = __hit.oy || 0;
                    __frame = __hit.frame || '';
                  }
                }
            """.trimIndent()
        } else {
            ""
        }
        return "let el = null; let __ox = 0; let __oy = 0; let __frame = '';\n$refJs\n$selJs"
    }

    private fun runInteractiveSnapshot(
        session: BrowserSession,
        maxElements: Int,
        maxChars: Int,
        viewportOnly: Boolean,
        selector: String?,
        drawSomBadges: Boolean,
    ): JSONObject {
        val qRoot = if (selector != null) JSONObject.quote(selector) else "null"
        val script = """
            (() => {
              const rootSel = $qRoot;
              const root = rootSel ? document.querySelector(rootSel) : (document.body || document.documentElement);
              const vw = window.innerWidth || document.documentElement.clientWidth || 1280;
              const vh = window.innerHeight || document.documentElement.clientHeight || 800;
              const maxEl = $maxElements;
              const maxChars = $maxChars;
              const vpOnly = ${if (viewportOnly) "true" else "false"};
              const drawBadges = ${if (drawSomBadges) "true" else "false"};
              const prevOverlay = document.getElementById('__pi_som_overlay');
              if (prevOverlay) prevOverlay.remove();

              const interactiveRoles = new Set(['button','link','textbox','searchbox','checkbox','radio','combobox','tab','menuitem','switch','option']);
              const interactiveTags = new Set(['A','BUTTON','INPUT','TEXTAREA','SELECT','SUMMARY']);
              const seen = new Set();
              const candidates = [];
              const frameTexts = [];
              const framesSeen = [];
              let hasPasswordField = false;
              let hasCaptcha = false;

              const captchaRegex = /(captcha|yidun|dun\.163|necaptcha|tcaptcha|turnstile|recaptcha|hcaptcha|geetest|nc_1_n1z|verifycode)/i;
              const cleanText = (s, lim) => String(s || '').replace(/\s+/g, ' ').trim().slice(0, lim);
              const labelOf = (el, ownerDoc) => {
                const doc = ownerDoc || document;
                const aria = el.getAttribute('aria-label');
                if (aria && aria.trim()) return cleanText(aria, 100);
                const lb = el.getAttribute('aria-labelledby');
                if (lb) {
                  const parts = lb.split(/\s+/).map(id => doc.getElementById(id)?.innerText || '').join(' ');
                  if (parts.trim()) return cleanText(parts, 100);
                }
                if (el.id) {
                  try {
                    const lbl = doc.querySelector('label[for="' + CSS.escape(el.id) + '"]');
                    if (lbl && lbl.innerText) return cleanText(lbl.innerText, 100);
                  } catch (_) {}
                }
                const wrapLbl = el.closest && el.closest('label');
                if (wrapLbl && wrapLbl.innerText) return cleanText(wrapLbl.innerText, 100);
                const ph = el.getAttribute('placeholder');
                if (ph && ph.trim()) return cleanText(ph, 100);
                const alt = el.getAttribute('alt') || el.querySelector?.('img[alt]')?.getAttribute('alt');
                if (alt && alt.trim()) return cleanText(alt, 100);
                const title = el.getAttribute('title');
                if (title && title.trim()) return cleanText(title, 100);
                const txt = el.innerText || el.textContent || '';
                if (txt.trim()) return cleanText(txt, 100);
                if (typeof el.value === 'string' && el.value.trim() && el.type !== 'password') return cleanText(el.value, 80);
                return '';
              };

              const isVisible = (el, r, cs) => {
                if (!r || r.width < 2 || r.height < 2) return false;
                if (cs.display === 'none' || cs.visibility === 'hidden' || parseFloat(cs.opacity || '1') <= 0.02) return false;
                if (el.getAttribute('aria-hidden') === 'true') return false;
                return true;
              };

              const walk = (node, depth, ownerDoc, ownerWin, ox, oy, frameLabel, frameDepth) => {
                if (!node || depth > 8 || frameDepth > 3 || candidates.length > maxEl * 4) return;
                const list = node.children || [];
                for (let i = 0; i < list.length; i++) {
                  const el = list[i];
                  if (seen.has(el)) continue;
                  seen.add(el);
                  const tag = el.tagName || '';
                  if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'NOSCRIPT' || tag === 'TEMPLATE') continue;
                  const idCls = (el.id || '') + ' ' + (typeof el.className === 'string' ? el.className : '');
                  if (idCls.length > 2 && captchaRegex.test(idCls)) hasCaptcha = true;

                  if (tag === 'IFRAME' || tag === 'FRAME') {
                    const src = el.getAttribute('src') || '';
                    if (captchaRegex.test(src)) hasCaptcha = true;
                    const fr = el.getBoundingClientRect();
                    const fcs = ownerWin.getComputedStyle(el);
                    if (isVisible(el, fr, fcs)) {
                      const fLabel = el.id ? ('#' + el.id) : (el.name ? ('iframe[name="' + el.name + '"]') : ('iframe#' + framesSeen.length));
                      let childDoc = null;
                      let childWin = null;
                      try {
                        childDoc = el.contentDocument;
                        childWin = el.contentWindow;
                      } catch (_) {}
                      if (childDoc && childDoc.body && childWin) {
                        framesSeen.push({ frame: fLabel, sameOrigin: true, url: String(childDoc.location?.href || src).slice(0, 200) });
                        const fTxt = (childDoc.body.innerText || '').replace(/\n{3,}/g, '\n\n').trim();
                        if (fTxt.length > 0) frameTexts.push('[' + fLabel + ']\n' + fTxt);
                        walk(
                          childDoc.body,
                          0,
                          childDoc,
                          childWin,
                          ox + fr.left + (el.clientLeft || 0),
                          oy + fr.top + (el.clientTop || 0),
                          fLabel,
                          frameDepth + 1
                        );
                      } else {
                        framesSeen.push({ frame: fLabel, sameOrigin: false, url: src.slice(0, 200) });
                      }
                    }
                    continue;
                  }

                  if (tag === 'INPUT' && (el.type || '').toLowerCase() === 'password') {
                    hasPasswordField = true;
                  }
                  const role = (el.getAttribute('role') || '').toLowerCase();
                  const isEditable = el.isContentEditable === true;
                  const hasTab = el.hasAttribute('tabindex') && el.getAttribute('tabindex') !== '-1';
                  const hasClick = el.hasAttribute('onclick');
                  let interactive = (interactiveTags.has(tag) && !(tag === 'A' && !el.hasAttribute('href')) && !(tag === 'INPUT' && (el.type || '').toLowerCase() === 'hidden'))
                    || interactiveRoles.has(role)
                    || isEditable
                    || hasClick
                    || hasTab;
                  if (!interactive && el.childElementCount <= 2) {
                    const cs0 = ownerWin.getComputedStyle(el);
                    if (cs0 && cs0.cursor === 'pointer' && (el.innerText || '').trim().length > 0 && (el.innerText || '').trim().length <= 80) {
                      interactive = true;
                    }
                  }
                  if (interactive) {
                    const r = el.getBoundingClientRect();
                    const cs = ownerWin.getComputedStyle(el);
                    if (isVisible(el, r, cs)) {
                      const topLeft = ox + r.left;
                      const topTop = oy + r.top;
                      const inVp = (topTop + r.height) > 0 && topTop < vh && (topLeft + r.width) > 0 && topLeft < vw;
                      if (!vpOnly || inVp) {
                        candidates.push({
                          el,
                          doc: ownerDoc,
                          win: ownerWin,
                          ox,
                          oy,
                          frame: frameLabel,
                          tag,
                          role,
                          r: { left: topLeft, top: topTop, width: r.width, height: r.height },
                          inVp
                        });
                      }
                    }
                  }
                  if (el.shadowRoot) walk(el.shadowRoot, depth + 1, ownerDoc, ownerWin, ox, oy, frameLabel, frameDepth);
                  walk(el, depth + 1, ownerDoc, ownerWin, ox, oy, frameLabel, frameDepth);
                }
              };

              if (root) walk(root, 0, document, window, 0, 0, '', 0);
              const totalInteractive = candidates.length;
              candidates.sort((a, b) => (a.inVp === b.inVp ? 0 : (a.inVp ? -1 : 1)));
              const selected = candidates.slice(0, maxEl);

              const refMap = new Map();
              const elements = [];
              let overlay = null;
              if (drawBadges) {
                overlay = document.createElement('div');
                overlay.id = '__pi_som_overlay';
                overlay.style.cssText = 'position:fixed;inset:0;pointer-events:none;z-index:2147483647;';
                document.documentElement.appendChild(overlay);
              }

              for (let i = 0; i < selected.length; i++) {
                const { el, doc, win, ox, oy, frame, tag, role, r, inVp } = selected[i];
                const ref = 'e' + (i + 1);
                refMap.set(ref, { el, doc, win, ox, oy, frame });
                const item = {
                  ref,
                  tag: tag.toLowerCase(),
                  role: role || (tag === 'A' ? 'link' : tag === 'BUTTON' ? 'button' : tag === 'SELECT' ? 'combobox' : tag === 'TEXTAREA' ? 'textbox' : tag === 'INPUT' ? ((el.type || 'text').toLowerCase()) : 'interactive'),
                  name: labelOf(el, doc),
                  inViewport: inVp,
                  rect: { x: Math.round(r.left), y: Math.round(r.top), w: Math.round(r.width), h: Math.round(r.height) }
                };
                if (frame) item.frame = frame;
                if (tag === 'A' && el.href) item.href = String(el.href).slice(0, 240);
                if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') {
                  if (el.type) item.type = String(el.type).toLowerCase();
                  if (item.type !== 'password' && typeof el.value === 'string' && el.value.length > 0) {
                    item.value = el.value.slice(0, 120);
                  }
                  if (el.placeholder) item.placeholder = String(el.placeholder).slice(0, 80);
                  if (item.type === 'checkbox' || item.type === 'radio') item.checked = Boolean(el.checked);
                }
                if (el.disabled) item.disabled = true;
                elements.push(item);

                if (overlay && inVp) {
                  const box = document.createElement('div');
                  const top = Math.max(0, Math.min(vh - 18, Math.round(r.top)));
                  const left = Math.max(0, Math.min(vw - 36, Math.round(r.left)));
                  box.textContent = ref;
                  box.style.cssText = 'position:fixed;left:' + left + 'px;top:' + top + 'px;background:#111827;color:#ffffff;border:1.5px solid #38bdf8;border-radius:4px;font:700 11px/14px monospace;padding:1px 4px;box-shadow:0 1px 3px rgba(0,0,0,0.45);';
                  overlay.appendChild(box);
                }
              }
              window.__piBrowserRefs = refMap;

              const scrollH = Math.max(document.documentElement.scrollHeight || 0, document.body ? document.body.scrollHeight : 0, vh);
              const scrollY = Math.round(window.scrollY || 0);
              const topText = ((root ? root.innerText : (document.body ? document.body.innerText : '')) || '').replace(/\n{3,}/g, '\n\n').trim();
              const combinedText = frameTexts.length > 0 ? (topText + '\n\n' + frameTexts.join('\n\n')).trim() : topText;
              const textTruncated = combinedText.length > maxChars;

              return JSON.stringify({
                url: location.href,
                title: document.title || '',
                viewport: { width: vw, height: vh, scrollX: Math.round(window.scrollX || 0), scrollY, scrollHeight: scrollH },
                frames: framesSeen.slice(0, 10),
                elements,
                text: combinedText.slice(0, maxChars),
                textTruncated,
                hints: {
                  totalInteractive,
                  hasPasswordField,
                  hasCaptcha,
                  isScrolledToBottom: scrollY + vh >= scrollH - 24
                }
              });
            })()
        """.trimIndent()
        return parseJson(evalJsSync(session, script, 10_000L))
    }

    private fun clearSomBadges(session: BrowserSession) {
        runCatching {
            evalJsSync(session, "document.getElementById('__pi_som_overlay')?.remove(); true", 1_500L)
        }
    }

    private fun recentConsoleIssues(session: BrowserSession): JSONArray = synchronized(session.consoleLog) {
        val issues = session.consoleLog
            .filter {
                val lvl = it.optString("level").lowercase()
                lvl == "error" || lvl == "warning"
            }
            .takeLast(20)
        JSONArray(issues)
    }

    private fun recentDialogs(session: BrowserSession): JSONArray = synchronized(session.dialogLog) {
        JSONArray(session.dialogLog.toList().takeLast(10))
    }

    private fun extractDom(
        session: BrowserSession,
        includeHtml: Boolean,
        maxLinks: Int,
        selector: String? = null,
        deadlineMs: Long? = null,
    ): JSONObject {
        val resolveBlock = if (selector != null) {
            buildTargetResolveJs(ref = null, selector = selector)
        } else {
            "const el = document.body;"
        }
        val script = """
            (() => {
              $resolveBlock
              const root = el;
              const collectLinks = (node, out, limit) => {
                if (!node || out.length >= limit) return;
                const anchors = node.querySelectorAll ? node.querySelectorAll('a[href]') : [];
                for (let i = 0; i < anchors.length && out.length < limit; i++) {
                  const a = anchors[i];
                  if (a.href) out.push({ text: (a.innerText || '').trim().slice(0, 160), href: a.href });
                }
              };
              const links = [];
              collectLinks(root || document, links, $maxLinks);
              const frameTexts = [];
              if (${if (selector == null) "true" else "false"}) {
                const iframes = document.querySelectorAll('iframe, frame');
                for (let i = 0; i < iframes.length; i++) {
                  let cd = null;
                  try { cd = iframes[i].contentDocument; } catch (_) {}
                  if (!cd || !cd.body) continue;
                  const t = (cd.body.innerText || '').trim();
                  if (t) frameTexts.push(t);
                  collectLinks(cd.body, links, $maxLinks);
                }
              }
              const baseText = (root ? root.innerText : '') || '';
              const fullText = frameTexts.length > 0 ? (baseText + '\n\n' + frameTexts.join('\n\n')).trim() : baseText;
              return JSON.stringify({
                title: document.title || '',
                url: location.href,
                text: fullText,
                links: links,
                html: ${if (includeHtml) "(root ? root.outerHTML : document.documentElement.outerHTML)" else "null"}
              });
            })()
        """.trimIndent()
        val timeoutMs = remainingBudgetMs(deadlineMs, 10_000L).coerceAtLeast(if (deadlineMs == null) 10_000L else 0L)
        if (timeoutMs <= 0L) return JSONObject()
        val raw = evalJsSync(session, script, timeoutMs)
        return parseJson(raw)
    }

    private data class CaptureBitmapResult(
        val bitmap: Bitmap,
        val method: String,
    )

    private data class FullPageCapture(
        val bitmap: Bitmap,
        val truncated: Boolean,
        val scrollHeightPx: Int,
        val captureMethod: String,
    )

    private fun captureFullPageBitmap(session: BrowserSession, maxHeightPx: Int): FullPageCapture {
        requireBackgroundThread("captureFullPageBitmap")
        val metricsScript = """
            (() => {
              const de = document.documentElement;
              const b = document.body;
              const scrollH = Math.max(
                de ? de.scrollHeight : 0,
                b ? b.scrollHeight : 0,
                window.innerHeight || 0
              );
              return JSON.stringify({
                scrollH: scrollH,
                viewH: window.innerHeight || 1,
                scrollY: window.scrollY || 0
              });
            })()
        """.trimIndent()
        val metrics = parseJson(evalJsSync(session, metricsScript, 3_000L))
        val scrollH = metrics.optDouble("scrollH", 0.0)
        val viewH = metrics.optDouble("viewH", 0.0).coerceAtLeast(1.0)
        val origScrollY = metrics.optInt("scrollY", 0)
        val tileW = if (session.isHeaded) session.webView.width.takeIf { it > 0 } ?: session.width else session.width
        val tileH = if (session.isHeaded) session.webView.height.takeIf { it > 0 } ?: session.height else session.height
        val scale = tileH.toDouble() / viewH
        val fullScrollHeightPx = Math.round(scrollH * scale).toInt().coerceAtLeast(tileH)
        val targetHeightPx = fullScrollHeightPx.coerceIn(tileH, maxHeightPx.coerceAtLeast(tileH))
        val truncated = fullScrollHeightPx > targetHeightPx
        if (targetHeightPx <= tileH) {
            val single = captureSessionBitmap(session)
            return FullPageCapture(single.bitmap, truncated = false, scrollHeightPx = fullScrollHeightPx, captureMethod = single.method)
        }

        val fullBmp = Bitmap.createBitmap(tileW, targetHeightPx, Bitmap.Config.ARGB_8888)
        val fullCanvas = Canvas(fullBmp)
        fullBmp.eraseColor(if (session.darkMode) Color.BLACK else Color.WHITE)
        var succeeded = false
        var lastMethod = "software_canvas"
        try {
            var yPx = 0
            var tiles = 0
            val maxTiles = (targetHeightPx / tileH.coerceAtLeast(1)) + 3
            while (yPx < targetHeightPx && tiles < maxTiles && !session.destroyed && !session.renderProcessGone) {
                val targetCssY = Math.round(yPx / scale).toInt()
                val actualRaw = evalJsSync(session, "window.scrollTo({left:0,top:$targetCssY,behavior:'instant'}); window.scrollY", 3_000L)
                val actualCssY = (decodeJsValue(actualRaw) as? Number)?.toDouble() ?: targetCssY.toDouble()
                val actualYPx = Math.round(actualCssY * scale).toInt().coerceIn(0, (targetHeightPx - 1).coerceAtLeast(0))
                waitRafSettle(session)
                val tileRes = captureSessionBitmap(session, softwareScrollOffsetY = actualYPx)
                lastMethod = tileRes.method
                val tile = tileRes.bitmap
                try {
                    val remainingPx = targetHeightPx - yPx
                    val drawW = minOf(tile.width, tileW)
                    // If browser clamped scrollY near bottom, slice only the uncaptured lower strip of the tile.
                    val srcTop = (yPx - actualYPx).coerceIn(0, tile.height)
                    val drawH = minOf(remainingPx, tile.height - srcTop).coerceAtLeast(0)
                    if (drawW > 0 && drawH > 0) {
                        fullCanvas.drawBitmap(tile, Rect(0, srcTop, drawW, srcTop + drawH), Rect(0, yPx, drawW, yPx + drawH), null)
                    }
                } finally {
                    tile.recycle()
                }
                yPx += tileH
                tiles++
            }
            succeeded = true
            return FullPageCapture(fullBmp, truncated = truncated, scrollHeightPx = fullScrollHeightPx, captureMethod = lastMethod)
        } finally {
            runCatching { evalJsSync(session, "window.scrollTo({left:0,top:$origScrollY,behavior:'instant'})", 2_000L) }
            if (!succeeded) fullBmp.recycle()
        }
    }

    private fun waitRafSettle(session: BrowserSession) {
        if (session.destroyed || session.renderProcessGone) return
        if (!session.supportsWebMessageListener) {
            Thread.sleep(50L)
            return
        }
        val (token, latch, _) = session.msgBridge.register()
        val secretQ = JSONObject.quote(session.msgBridge.secret)
        val tokenQ = JSONObject.quote(token)
        val script = """
            (() => {
              const done = () => {
                if (window.$WEB_MSG_BRIDGE_NAME && typeof window.$WEB_MSG_BRIDGE_NAME.postMessage === 'function') {
                  window.$WEB_MSG_BRIDGE_NAME.postMessage(JSON.stringify({ secret: $secretQ, token: $tokenQ, payload: 'ok' }));
                }
              };
              if (typeof requestAnimationFrame === 'function') requestAnimationFrame(() => requestAnimationFrame(done));
              else setTimeout(done, 16);
            })();
        """.trimIndent()
        try {
            mainHandler.post {
                if (!session.destroyed && !session.renderProcessGone) {
                    runCatching { session.webView.evaluateJavascript(script, null) }.onFailure { latch.countDown() }
                } else {
                    latch.countDown()
                }
            }
            latch.await(500L, TimeUnit.MILLISECONDS)
        } finally {
            session.msgBridge.remove(token)
        }
    }

    /**
     * Synchronize with Chromium's compositor via official Android API 23+
     * [WebView.postVisualStateCallback] so pending image uploads, DOM paints, and scroll tiles
     * have actually been committed for draw before we capture the surface.
     */
    private fun awaitVisualStateCommit(session: BrowserSession, timeoutMs: Long = 1_500L) {
        if (session.destroyed || session.renderProcessGone || isMainThread()) return
        val latch = CountDownLatch(1)
        val reqId = visualStateSeq.getAndIncrement()
        mainHandler.post {
            if (session.destroyed || session.renderProcessGone || !session.webView.isAttachedToWindow) {
                latch.countDown()
                return@post
            }
            runCatching {
                session.webView.postVisualStateCallback(
                    reqId,
                    object : WebView.VisualStateCallback() {
                        override fun onComplete(requestId: Long) {
                            if (requestId == reqId) latch.countDown()
                        }
                    },
                )
            }.onFailure {
                latch.countDown()
            }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    /**
     * Captures a headed (on-screen Floating or FullScreen) [WebView] directly from SurfaceFlinger
     * via Android API 26+ [PixelCopy] so GPU-composited WebGL, `<video>`, and CSS 3D layers are
     * captured accurately instead of turning black as happens with software `View.draw(Canvas)`.
     */
    private fun captureHeadedPixelCopy(session: BrowserSession): Bitmap? {
        if (isMainThread() || session.destroyed || session.renderProcessGone) return null
        val rectRef = AtomicReference<Rect?>(null)
        val windowRef = AtomicReference<android.view.Window?>(null)
        val prepLatch = CountDownLatch(1)
        mainHandler.post {
            try {
                if (session.isHeaded && !session.destroyed && !session.renderProcessGone) {
                    val wv = session.webView
                    val activity = (session.contextWrapper.baseContext as? Activity)
                        ?: PiActivityTracker.currentActivity()
                    val win = activity?.window
                    if (win != null && wv.isAttachedToWindow && wv.visibility == View.VISIBLE && wv.width > 0 && wv.height > 0) {
                        val loc = IntArray(2)
                        wv.getLocationInWindow(loc)
                        val decor = win.decorView
                        val decorW = decor.width
                        val decorH = decor.height
                        val left = loc[0].coerceIn(0, decorW)
                        val top = loc[1].coerceIn(0, decorH)
                        val right = (loc[0] + wv.width).coerceIn(left, decorW)
                        val bottom = (loc[1] + wv.height).coerceIn(top, decorH)
                        if (right - left > 4 && bottom - top > 4) {
                            rectRef.set(Rect(left, top, right, bottom))
                            windowRef.set(win)
                        }
                    }
                }
            } finally {
                prepLatch.countDown()
            }
        }
        if (!prepLatch.await(1_500L, TimeUnit.MILLISECONDS)) return null
        val rect = rectRef.get() ?: return null
        val win = windowRef.get() ?: return null

        val bmp = Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888)
        val copyLatch = CountDownLatch(1)
        val copySuccess = AtomicBoolean(false)
        try {
            PixelCopy.request(
                win,
                rect,
                bmp,
                { result ->
                    copySuccess.set(result == PixelCopy.SUCCESS)
                    copyLatch.countDown()
                },
                mainHandler,
            )
        } catch (_: Throwable) {
            bmp.recycle()
            return null
        }
        val completed = copyLatch.await(2_000L, TimeUnit.MILLISECONDS)
        if (completed && copySuccess.get()) {
            return bmp
        }
        runCatching { bmp.recycle() }
        return null
    }

    private fun captureSessionBitmap(session: BrowserSession, softwareScrollOffsetY: Int? = null): CaptureBitmapResult {
        // Path 1: Headed (Floating or FullScreen) -> GPU PixelCopy captures WebGL & video layers accurately.
        if (session.isHeaded && !isMainThread()) {
            waitRafSettle(session)
            awaitVisualStateCommit(session, 1_000L)
            captureHeadedPixelCopy(session)?.let { gpuBmp ->
                return CaptureBitmapResult(gpuBmp, "pixel_copy")
            }
        }

        // Path 2: Headless GPU VirtualDisplay + ImageReader.
        // Arm captureRequested & frameWaitLatch *before* committing rAF + visualState so the
        // resulting GPU-composited WebGL frame is never dropped by OnImageAvailableListener.
        if (!session.isHeaded && session.hardware && session.virtualDisplay != null && session.imageReader != null) {
            requireBackgroundThread("captureSessionBitmap")
            val frameLatch = CountDownLatch(1)
            session.captureRequested.set(true)
            session.frameWaitLatch.set(frameLatch)
            try {
                val prepLatch = CountDownLatch(1)
                mainHandler.post {
                    try {
                        if (!session.destroyed && !session.renderProcessGone) {
                            resumeSessionOnMain(session)
                            runCatching {
                                if (session.presentation?.isShowing == false) {
                                    session.presentation.show()
                                }
                            }
                            session.webView.invalidate()
                        }
                    } finally {
                        prepLatch.countDown()
                    }
                }
                prepLatch.await(2, TimeUnit.SECONDS)
                waitRafSettle(session)
                awaitVisualStateCommit(session, 1_000L)
                mainHandler.post {
                    if (!session.destroyed && !session.renderProcessGone) {
                        session.webView.invalidate()
                    }
                }
                frameLatch.await(700L, TimeUnit.MILLISECONDS)
            } finally {
                session.frameWaitLatch.set(null)
                session.captureRequested.set(false)
            }
            synchronized(session.readerLock) {
                val cached = session.lastHardwareFrame.get()
                if (cached != null && !cached.isRecycled && !session.destroyed && !session.renderProcessGone) {
                    val copy = Bitmap.createBitmap(session.width, session.height, Bitmap.Config.ARGB_8888)
                    val c = Canvas(copy)
                    c.drawBitmap(cached, Rect(0, 0, cached.width, cached.height), Rect(0, 0, session.width, session.height), null)
                    return CaptureBitmapResult(copy, "virtual_display")
                }
            }
        }

        // Path 3: Software Canvas fallback (used only when hardware VirtualDisplay & PixelCopy are unavailable).
        awaitVisualStateCommit(session)
        val targetW = if (session.isHeaded) session.webView.width.takeIf { it > 0 } ?: session.width else session.width
        val targetH = if (session.isHeaded) session.webView.height.takeIf { it > 0 } ?: session.height else session.height
        val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val drawOnMain: () -> Unit = {
            bmp.eraseColor(if (session.darkMode) Color.BLACK else Color.WHITE)
            if (!session.destroyed && !session.renderProcessGone) {
                canvas.save()
                val offsetX = session.webView.scrollX
                val offsetY = session.webView.scrollY.takeIf { it > 0 } ?: (softwareScrollOffsetY ?: 0)
                if (offsetX != 0 || offsetY != 0) {
                    canvas.translate(-offsetX.toFloat(), -offsetY.toFloat())
                }
                session.webView.draw(canvas)
                canvas.restore()
            }
        }
        if (isMainThread()) {
            drawOnMain()
            return CaptureBitmapResult(bmp, "software_canvas")
        }
        val latch = CountDownLatch(1)
        val drawLock = Any()
        val timedOut = AtomicBoolean(false)
        mainHandler.post {
            try {
                synchronized(drawLock) {
                    if (!timedOut.get() && !bmp.isRecycled) {
                        drawOnMain()
                    }
                }
            } finally {
                latch.countDown()
            }
        }
        val completed = latch.await(3, TimeUnit.SECONDS)
        if (!completed) {
            synchronized(drawLock) {
                timedOut.set(true)
            }
        }
        return CaptureBitmapResult(bmp, "software_canvas")
    }

    private fun imageToBitmap(img: Image): Bitmap {
        val imgWidth = img.width
        val imgHeight = img.height
        val plane = img.planes[0]
        val buf = plane.buffer
        buf.rewind()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val tightRowBytes = imgWidth * 4
        if (pixelStride == 4 && rowStride == tightRowBytes) {
            val bmp = Bitmap.createBitmap(imgWidth, imgHeight, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(buf)
            return bmp
        }
        val compact = ByteArray(tightRowBytes * imgHeight)
        val rowBuf = ByteArray(rowStride.coerceAtLeast(tightRowBytes))
        for (y in 0 until imgHeight) {
            val rowStart = y * rowStride
            val avail = (buf.limit() - rowStart).coerceAtLeast(0)
            if (avail <= 0) break
            buf.position(rowStart)
            val toRead = minOf(rowStride, avail)
            buf.get(rowBuf, 0, toRead)
            val dstRow = y * tightRowBytes
            if (pixelStride == 4) {
                System.arraycopy(rowBuf, 0, compact, dstRow, minOf(tightRowBytes, toRead))
            } else {
                for (x in 0 until imgWidth) {
                    val srcOff = x * pixelStride
                    if (srcOff + 3 >= toRead) break
                    val dstOff = dstRow + x * 4
                    compact[dstOff] = rowBuf[srcOff]
                    compact[dstOff + 1] = rowBuf[srcOff + 1]
                    compact[dstOff + 2] = rowBuf[srcOff + 2]
                    compact[dstOff + 3] = rowBuf[srcOff + 3]
                }
            }
        }
        val bmp = Bitmap.createBitmap(imgWidth, imgHeight, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(compact))
        return bmp
    }

    private fun mergeCookieSpec(spec: JSONObject): JSONObject? {
        val nested = spec.optJSONObject("cookies")
        val hasTopClear = spec.has("clear")
        val hasTopSet = spec.has("set")
        if (nested == null && !hasTopClear && !hasTopSet) return null
        val clear = (nested?.optBoolean("clear", false) == true) || spec.optBoolean("clear", false)
        val mergedSet = JSONArray()
        nested?.optJSONArray("set")?.let { arr ->
            for (i in 0 until arr.length()) mergedSet.put(arr.get(i))
        }
        spec.optJSONArray("set")?.let { arr ->
            for (i in 0 until arr.length()) mergedSet.put(arr.get(i))
        }
        return JSONObject().apply {
            put("clear", clear)
            if (mergedSet.length() > 0) put("set", mergedSet)
        }
    }

    private fun applyCookies(cm: CookieManager, spec: JSONObject?, defaultUrl: String, deadlineMs: Long?) {
        if (spec == null) return
        requireBackgroundThread("applyCookies")

        val shouldClear = spec.optBoolean("clear", false)
        val setList = spec.optJSONArray("set")
        if (!shouldClear && (setList == null || setList.length() == 0)) return

        if (shouldClear) {
            val clearTimeoutMs = remainingBudgetMs(deadlineMs, 3_000L)
            if (clearTimeoutMs > 0L) {
                val clearLatch = CountDownLatch(1)
                mainHandler.post {
                    runCatching {
                        cm.setAcceptCookie(true)
                        cm.removeAllCookies { clearLatch.countDown() }
                    }.onFailure { clearLatch.countDown() }
                }
                clearLatch.await(clearTimeoutMs, TimeUnit.MILLISECONDS)
            }
        }

        val setTimeoutMs = remainingBudgetMs(deadlineMs, 3_000L)
        if (setTimeoutMs <= 0L) return

        val setLatch = CountDownLatch(1)
        mainHandler.post {
            try {
                cm.setAcceptCookie(true)
                if (setList != null) {
                    for (i in 0 until setList.length()) {
                        val item = setList.optJSONObject(i) ?: continue
                        val cUrl = item.optString("url").trim().ifEmpty { defaultUrl }
                        val cVal = item.optString("cookie").trim()
                        if (cUrl.isNotEmpty() && cVal.isNotEmpty()) {
                            cm.setCookie(cUrl, cVal)
                        }
                    }
                }
                cm.flush()
            } finally {
                setLatch.countDown()
            }
        }
        setLatch.await(setTimeoutMs, TimeUnit.MILLISECONDS)
    }

    private fun evalJsSync(session: BrowserSession, script: String, timeoutMs: Long): String {
        requireBackgroundThread("evalJsSync")
        if (timeoutMs <= 0L || session.destroyed || session.renderProcessGone) return "null"
        val latch = CountDownLatch(1)
        val out = AtomicReference("null")
        mainHandler.post {
            if (session.destroyed || session.renderProcessGone) {
                latch.countDown()
                return@post
            }
            runCatching {
                session.webView.evaluateJavascript(script) { value ->
                    out.set(value ?: "null")
                    latch.countDown()
                }
            }.onFailure { latch.countDown() }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return out.get()
    }

    /**
     * Evaluates JS expressions or statements AND awaits returned Promises via WebMessageListener
     * directly through `WebView.evaluateJavascript` without `new Function` / `eval`, so strict
     * Content-Security-Policy (`script-src` without `'unsafe-eval'`) pages work cleanly.
     */
    private fun evalJsAsyncAware(session: BrowserSession, script: String, timeoutMs: Long): String {
        requireBackgroundThread("evalJsAsyncAware")
        if (timeoutMs <= 0L || session.destroyed || session.renderProcessGone) return "null"
        if (!session.supportsWebMessageListener) {
            return evalJsSync(session, script, timeoutMs)
        }
        val (token, latch, valueRef) = session.msgBridge.register()
        val trimmedExpr = script.trimEnd().removeSuffix(";").trimEnd()
        val exprWrapper = buildCspSafeAsyncEvalWrapper(
            bridgeName = WEB_MSG_BRIDGE_NAME,
            secret = session.msgBridge.secret,
            token = token,
            bodyJs = "return (\n$trimmedExpr\n);",
        )
        val hasReturnOrAwait = Regex("""\b(return|await)\b""").containsMatchIn(script)
        val stmtWrapper = buildCspSafeAsyncEvalWrapper(
            bridgeName = WEB_MSG_BRIDGE_NAME,
            secret = session.msgBridge.secret,
            token = token,
            bodyJs = script,
        )
        return try {
            mainHandler.post {
                if (session.destroyed || session.renderProcessGone) {
                    latch.countDown()
                    return@post
                }
                val started = runCatching {
                    session.webView.evaluateJavascript(exprWrapper) { rv ->
                        if (rv == "\"__pi_async_pending__\"") return@evaluateJavascript
                        // Expression wrapper had a syntax error; try statement-block form (still zero eval/Function).
                        if (!hasReturnOrAwait) {
                            val blockScript = "try {\n$script\n} catch (__e) { ({ error: String(__e && __e.message ? __e.message : __e) }) }"
                            runCatching {
                                session.webView.evaluateJavascript(blockScript) { blockRv ->
                                    valueRef.set(blockRv ?: "null")
                                    latch.countDown()
                                }
                            }.onFailure { latch.countDown() }
                        } else {
                            runCatching {
                                session.webView.evaluateJavascript(stmtWrapper) { rv2 ->
                                    if (rv2 != "\"__pi_async_pending__\"") {
                                        valueRef.set(JSONObject().put("error", "SyntaxError: 无法解析传入的 JavaScript 脚本。").toString())
                                        latch.countDown()
                                    }
                                }
                            }.onFailure { latch.countDown() }
                        }
                    }
                }
                if (started.isFailure) latch.countDown()
            }
            val done = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            if (!done) {
                JSONObject().put("error", "JavaScript 执行超时（${timeoutMs}ms）。").toString()
            } else {
                valueRef.get()
            }
        } finally {
            session.msgBridge.remove(token)
        }
    }

    private fun decodeJsValue(raw: String): Any {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "null" || trimmed == "undefined") return JSONObject.NULL
        return runCatching {
            JSONTokener(trimmed).nextValue() ?: JSONObject.NULL
        }.getOrElse { trimmed }
    }

    private fun parseJson(raw: String): JSONObject {
        val decoded = decodeJsValue(raw)
        return when (decoded) {
            is JSONObject -> decoded
            is String -> runCatching { JSONObject(decoded) }.getOrDefault(JSONObject())
            else -> JSONObject()
        }
    }

    private fun parseHeaders(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k)
            if (v.isNotEmpty()) out[k] = v
        }
        return out
    }

    private fun parseStringList(arr: JSONArray?): List<String> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i).trim().lowercase()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    private fun destroySession(id: String): Boolean {
        val s = sessions.remove(id) ?: return false
        teardownSession(s)
        if (lastActiveSessionId == id) {
            lastActiveSessionId = sessions.values
                .filter { !it.destroyed && !it.renderProcessGone }
                .maxByOrNull { it.lastUsedMs }?.id
        }
        if (activeOverlaySessionId == id) {
            activeOverlaySessionId = lastActiveSessionId
        }
        publishUiState()
        return true
    }

    private fun teardownSession(s: BrowserSession) {
        s.destroyed = true
        s.isHeaded = false
        s.attachedHostContainer = null
        cancelIdleFreeze(s)
        val pending = pendingUserRequestHolder
        if (pending != null && pending.info.sessionId == s.id) {
            pendingUserRequestHolder = null
            pending.cancelled.set(true)
            pending.latch.countDown()
        }
        s.cancelPendingNavigation()
        val releaseOnMain: () -> Unit = {
            runCatching { s.webView.stopLoading() }
            if (s.supportsWebMessageListener) {
                runCatching { WebViewCompat.removeWebMessageListener(s.webView, WEB_MSG_BRIDGE_NAME) }
            }
            runCatching { (s.webView.parent as? ViewGroup)?.removeView(s.webView) }
            runCatching { s.presentation?.dismiss() }
            runCatching { s.virtualDisplay?.release() }
            synchronized(s.readerLock) {
                runCatching { s.imageReader?.setOnImageAvailableListener(null, null) }
                runCatching { s.imageReader?.close() }
                s.lastHardwareFrame.getAndSet(null)?.let { runCatching { if (!it.isRecycled) it.recycle() } }
            }
            runCatching { s.readerThread?.quitSafely() }
            runCatching { s.webView.destroy() }
            if (s.isolatedProfile && s.profileName != null && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                runCatching { ProfileStore.getInstance().deleteProfile(s.profileName) }
            }
        }
        if (isMainThread()) {
            releaseOnMain()
        } else {
            mainHandler.post(releaseOnMain)
        }
    }

    private fun pruneIdleSessions() {
        val now = System.currentTimeMillis()
        val pendingSessionId = pendingUserRequestHolder?.info?.sessionId
        for (s in sessions.values.toList()) {
            if (s.isHeaded || s.id == pendingSessionId) continue
            if (s.destroyed || s.renderProcessGone || now - s.lastUsedMs > IDLE_TTL_MS) {
                destroySession(s.id)
            }
        }
    }

    private fun buildCspSafeAsyncEvalWrapper(
        bridgeName: String,
        secret: String,
        token: String,
        bodyJs: String,
    ): String {
        val secretJson = JSONObject.quote(secret)
        val tokenJson = JSONObject.quote(token)
        return """
            (() => {
              const __send = (payload) => {
                if (window.$bridgeName && typeof window.$bridgeName.postMessage === 'function') {
                  window.$bridgeName.postMessage(JSON.stringify({ secret: $secretJson, token: $tokenJson, payload }));
                }
              };
              const __serialize = (v) => {
                if (v === undefined) return 'null';
                try {
                  const s = JSON.stringify(v);
                  return s === undefined ? 'null' : s;
                } catch (_) {
                  return JSON.stringify(String(v));
                }
              };
              (async () => {
                try {
                  const __v = await (async () => {
                    $bodyJs
                  })();
                  __send(__serialize(__v));
                } catch (__runErr) {
                  __send(JSON.stringify({ error: String(__runErr && __runErr.message ? __runErr.message : __runErr) }));
                }
              })();
              return '__pi_async_pending__';
            })();
        """.trimIndent()
    }
}
