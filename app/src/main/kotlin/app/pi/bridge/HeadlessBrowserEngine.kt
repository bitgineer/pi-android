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
import android.widget.ImageView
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
    internal val visualStateSeq = AtomicLong(1L)

    internal val mainHandler = Handler(Looper.getMainLooper())
    internal val sessions = ConcurrentHashMap<String, BrowserSession>()
    @Volatile internal var lastActiveSessionId: String? = null
    @Volatile internal var activeOverlaySessionId: String? = null
    @Volatile internal var blankTabActive: Boolean = false
    @Volatile internal var overlayMode: BrowserOverlayMode = BrowserOverlayMode.Hidden
    @Volatile internal var restoreFloatingOnChatReturn: Boolean = false
    @Volatile internal var userTakeover: Boolean = false
    @Volatile internal var agentActionLabel: String? = null
    @Volatile internal var lastAgentActionMs: Long = 0L
    @Volatile internal var pendingUserRequestHolder: PendingUserRequestHolder? = null
    @Volatile internal var chatForeground: Boolean = true
    @Volatile internal var currentDisplayMode: BrowserDisplayMode = BrowserDisplayMode.Background
    internal val destroyHookRegistered = AtomicBoolean(false)
    internal val idleReaperScheduled = AtomicBoolean(false)
    internal val _uiState = MutableStateFlow(BrowserUiState())
    val uiState: StateFlow<BrowserUiState> = _uiState.asStateFlow()

    internal val recentDownloads = ArrayDeque<BrowserDownloadRecord>(MAX_GLOBAL_DOWNLOAD_LOG)
    @Volatile internal var latestDownloadNotice: BrowserDownloadNotice? = null

    internal val isOverlayVisible: Boolean get() = overlayMode != BrowserOverlayMode.Hidden

    internal const val MAX_SESSIONS = 6
    internal const val IDLE_TTL_MS = 3 * 60 * 1000L
    internal const val IDLE_PAUSE_MS = 10_000L
    internal const val IDLE_REAPER_INTERVAL_MS = 30_000L
    internal const val PERSISTENT_PROFILE_NAME = "pi_agent_browser"
    internal const val DEFAULT_USER_REQUEST_TIMEOUT_MS = 180_000L
    internal const val MAX_USER_REQUEST_TIMEOUT_MS = 300_000L
    internal const val MAX_NETWORK_LOG = 500
    internal const val MAX_CONSOLE_LOG = 100
    internal const val MAX_DIALOG_LOG = 40
    internal const val MAX_DOWNLOAD_LOG = 40
    internal const val MAX_GLOBAL_DOWNLOAD_LOG = 100
    internal const val OPEN_BUDGET_MS = 50_000L
    internal const val DEFAULT_FULL_PAGE_MAX_HEIGHT = 8192
    internal const val HARD_FULL_PAGE_MAX_HEIGHT = 12288
    internal const val FILE_BUFFER_BYTES = 64 * 1024
    internal const val WEB_MSG_BRIDGE_NAME = "__piBrowserMsg"
    internal const val LOCAL_ASSET_DOMAIN = WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN
    internal const val LOCAL_ASSET_PREFIX = WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX

    internal val BLOCKABLE_MEDIA_EXTS = setOf(
        "png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "bmp", "avif",
        "woff", "woff2", "ttf", "otf", "eot",
        "mp4", "webm", "m4v", "mov", "mp3", "m4a", "ogg", "wav", "flac",
    )


    // ------------------------------------------------------------------ Agent tool commands

    fun open(context: Context, spec: JSONObject): JSONObject = openImpl(context, spec)

    fun eval(spec: JSONObject): JSONObject = evalImpl(spec)

    fun snapshot(spec: JSONObject): JSONObject = snapshotImpl(spec)

    fun click(spec: JSONObject): JSONObject = clickImpl(spec)

    fun hover(spec: JSONObject): JSONObject = hoverImpl(spec)

    fun checkUncheck(spec: JSONObject, wantChecked: Boolean): JSONObject = checkUncheckImpl(spec, wantChecked)

    fun type(spec: JSONObject): JSONObject = typeImpl(spec)

    fun select(spec: JSONObject): JSONObject = selectImpl(spec)

    fun pressKey(spec: JSONObject): JSONObject = pressKeyImpl(spec)

    fun wait(spec: JSONObject): JSONObject = waitImpl(spec)

    fun navigateHistory(spec: JSONObject, action: String): JSONObject = navigateHistoryImpl(spec, action)

    fun scroll(spec: JSONObject): JSONObject = scrollImpl(spec)

    fun pdf(context: Context, spec: JSONObject): JSONObject = pdfImpl(context, spec)

    fun extract(spec: JSONObject): JSONObject = extractImpl(spec)

    fun screenshot(context: Context, spec: JSONObject): JSONObject = screenshotImpl(context, spec)

    fun network(spec: JSONObject): JSONObject = networkImpl(spec)

    fun cookies(spec: JSONObject): JSONObject = cookiesImpl(spec)

    fun requestUser(context: Context, spec: JSONObject): JSONObject = requestUserImpl(context, spec)

    fun download(context: Context, spec: JSONObject): JSONObject = downloadImpl(context, spec)

    fun downloads(context: Context, spec: JSONObject): JSONObject = downloadsImpl(context, spec)

    fun upload(context: Context, spec: JSONObject): JSONObject = uploadImpl(context, spec)

    fun drag(spec: JSONObject): JSONObject = dragImpl(spec)

    fun fillForm(spec: JSONObject): JSONObject = fillFormImpl(spec)

    fun handleDialog(spec: JSONObject): JSONObject = handleDialogImpl(spec)

    fun storage(spec: JSONObject): JSONObject = storageImpl(spec)

    fun state(context: Context, spec: JSONObject): JSONObject = stateImpl(context, spec)

    fun route(spec: JSONObject): JSONObject = routeImpl(spec)

    fun console(spec: JSONObject): JSONObject = consoleImpl(spec)

    fun offline(spec: JSONObject): JSONObject = offlineImpl(spec)

    fun batch(context: Context, spec: JSONObject): JSONObject = batchImpl(context, spec)

    fun tab(context: Context, spec: JSONObject): JSONObject = tabImpl(context, spec)

    fun dismissDownloadNotice() {
        latestDownloadNotice = null
        publishUiState()
    }

    fun cancelDownload(downloadId: String): Boolean = cancelDownloadImpl(downloadId)

    fun exportDownloadToPublic(context: Context, downloadId: String): Boolean =
        exportDownloadToPublicImpl(context, downloadId)

    fun openLatestDownload(context: Context): Boolean {
        val notice = latestDownloadNotice ?: return false
        return openDownloadedNotice(context, notice)
    }

    fun shareLatestDownload(context: Context): Boolean {
        val notice = latestDownloadNotice ?: return false
        return shareDownloadedNotice(context, notice)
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
     * Called when the user switches Pi chat sessions: closes AI-created background tabs cleanly so
     * previous chat pages never leak or drain CPU, while preserving user-opened manual tabs and
     * persistent logins intact.
     */
    fun onChatSessionSwitched(): Int {
        cancelPendingUserRequest()
        userTakeover = false
        blankTabActive = false
        var closed = 0
        for (s in sessions.values.toList()) {
            if (!s.userOpened) {
                if (destroySession(s.id)) closed++
            }
        }
        val activeUserTab = activeOverlaySessionId?.let { sessions[it] }
            ?.takeIf { !it.destroyed && !it.renderProcessGone && it.userOpened }
        if (activeUserTab == null) {
            overlayMode = BrowserOverlayMode.Hidden
            restoreFloatingOnChatReturn = false
        }
        freezeAllHeadlessSessions()
        publishUiState()
        return closed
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
                    userOpened = true,
                )
            }.getOrNull() ?: return@post
            created.desktopMode = false
            created.userOpened = true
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
                    put("offline", s.offline)
                    put("userOpened", s.userOpened)
                    s.parentSessionId?.let { put("parentSessionId", it) }
                    put("downloadCount", synchronized(s.downloads) { s.downloads.size })
                    put("routeCount", synchronized(s.routeRules) { s.routeRules.size })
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

}
