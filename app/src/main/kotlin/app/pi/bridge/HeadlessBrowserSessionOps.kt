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
import android.net.http.SslError
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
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
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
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

/** Session creation, lifecycle, navigation, viewport & teardown operations for [HeadlessBrowserEngine]. */

/**
 * Interrupt- and teardown-aware wait backed by [BrowserSession.abortLatch].
 * Wakes immediately (0 ms) if the tab is closed, the renderer crashes, or the
 * worker thread is interrupted instead of blocking blindly in `Thread.sleep`.
 */
internal fun HeadlessBrowserEngine.awaitSessionPause(session: BrowserSession, durationMs: Long): Boolean {
    if (durationMs <= 0L) return !session.destroyed && !session.renderProcessGone
    if (session.destroyed || session.renderProcessGone) return false
    return try {
        val aborted = session.abortLatch.await(durationMs, TimeUnit.MILLISECONDS)
        !aborted && !session.destroyed && !session.renderProcessGone
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }
}


/**
 * Synchronizes Chromium User-Agent Client Hints (`Sec-CH-UA-Mobile` / `Sec-CH-UA-Platform`)
 * with the active Desktop/Mobile mode so modern sites that check Client Hints instead of
 * `User-Agent` serve the requested site variant.
 */
internal fun HeadlessBrowserEngine.applyClientHints(settings: WebSettings, desktop: Boolean) {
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
internal fun HeadlessBrowserEngine.applyHeadedViewportOverrideOnMain(session: BrowserSession) {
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


internal fun HeadlessBrowserEngine.resolveOpenTarget(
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

internal fun HeadlessBrowserEngine.buildLocalFileTarget(context: Context, localPath: String, suffix: String): OpenTarget.Url {
    val file = MediaPathResolver.resolveExistingFile(context, localPath)
    val parentDir = file.parentFile ?: file
    val encodedName = Uri.encode(file.name)
    return OpenTarget.Url(
        url = "https://$LOCAL_ASSET_DOMAIN$LOCAL_ASSET_PREFIX$encodedName$suffix",
        localBaseDir = parentDir,
        allowLocalMedia = true,
    )
}

internal fun HeadlessBrowserEngine.resolveActiveSessionOrNull(): BrowserSession? {
    val preferred = lastActiveSessionId?.let { sessions[it] }
        ?.takeUnless { it.destroyed || it.renderProcessGone }
    if (preferred != null) return preferred
    return sessions.values
        .filter { !it.destroyed && !it.renderProcessGone }
        .maxByOrNull { it.lastUsedMs }
}

// -------------------------------------------------------------- Internals ----

internal fun HeadlessBrowserEngine.isMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

internal fun HeadlessBrowserEngine.requireBackgroundThread(operation: String) {
    if (isMainThread()) {
        throw DeviceActionException(
            DeviceDenial(
                DeviceDenial.ERROR,
                "$operation 不可在主线程同步阻塞调用，请在后台线程执行以避免死锁。",
            ),
        )
    }
}

internal fun HeadlessBrowserEngine.publishUiState() {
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
    val nowMs = System.currentTimeMillis()
    val recentlyActive = agentActionLabel != null || (lastAgentActionMs > 0L && nowMs - lastAgentActionMs < 90_000L && tabs.isNotEmpty())
    _uiState.value = BrowserUiState(
        sessions = tabs,
        activeSessionId = resolvedActiveId,
        blankTabActive = blankTabActive && tabs.isNotEmpty(),
        overlayMode = overlayMode,
        userTakeover = userTakeover,
        agentActionLabel = agentActionLabel,
        agentRecentlyActive = recentlyActive,
        pendingUserRequest = pendingUserRequestHolder?.info,
        latestDownload = latestDownloadNotice,
        displayMode = currentDisplayMode,
    )
}

internal fun HeadlessBrowserEngine.syncNavFlagsOnMain(s: BrowserSession) {
    if (s.destroyed || s.renderProcessGone) return
    s.canGoBack = runCatching { s.webView.canGoBack() }.getOrDefault(false)
    s.canGoForward = runCatching { s.webView.canGoForward() }.getOrDefault(false)
    val wvUrl = runCatching { s.webView.url }.getOrNull()
    if (!wvUrl.isNullOrBlank()) s.currentUrl = wvUrl
    val wvTitle = runCatching { s.webView.title }.getOrNull()
    if (!wvTitle.isNullOrBlank()) s.title = wvTitle
    publishUiState()
}

internal fun HeadlessBrowserEngine.cancelPendingUserRequest() {
    val pending = pendingUserRequestHolder ?: return
    pendingUserRequestHolder = null
    pending.cancelled.set(true)
    pending.latch.countDown()
}

internal fun HeadlessBrowserEngine.evictOldestIfAtCapacity() {
    if (sessions.size < MAX_SESSIONS) return
    val pendingSessionId = pendingUserRequestHolder?.info?.sessionId
    val candidate = sessions.values
        .filter { !it.isHeaded && it.id != pendingSessionId }
        .minByOrNull { it.lastUsedMs }
        ?: sessions.values.minByOrNull { it.lastUsedMs }
    if (candidate != null) destroySession(candidate.id)
}

internal fun HeadlessBrowserEngine.cancelIdleFreeze(session: BrowserSession) {
    val r = session.freezeRunnable ?: return
    session.freezeRunnable = null
    mainHandler.removeCallbacks(r)
}

internal fun HeadlessBrowserEngine.scheduleIdleFreeze(session: BrowserSession) {
    if (session.destroyed || session.renderProcessGone || session.isHeaded) return
    cancelIdleFreeze(session)
    val r = Runnable {
        session.freezeRunnable = null
        freezeSessionOnMain(session)
    }
    session.freezeRunnable = r
    mainHandler.postDelayed(r, IDLE_PAUSE_MS)
}

internal fun HeadlessBrowserEngine.freezeSessionOnMain(session: BrowserSession) {
    if (session.destroyed || session.renderProcessGone || session.isHeaded || session.frozen) return
    if (pendingUserRequestHolder?.info?.sessionId == session.id) return
    runCatching { session.webView.onPause() }
    synchronized(session.readerLock) {
        session.lastHardwareFrame.getAndSet(null)?.let { old ->
            runCatching { if (!old.isRecycled) old.recycle() }
        }
    }
    session.frozen = true
    publishUiState()
}

internal fun HeadlessBrowserEngine.resumeSessionOnMain(session: BrowserSession) {
    if (session.destroyed || session.renderProcessGone || !session.frozen) return
    runCatching { session.webView.onResume() }
    session.frozen = false
    publishUiState()
}

internal fun HeadlessBrowserEngine.resumeSessionSync(session: BrowserSession) {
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
        with(HeadlessBrowserEngine) {
            idleReaperScheduled.set(false)
            if (sessions.isEmpty()) return
            pruneIdleSessions()
            if (sessions.isNotEmpty()) {
                scheduleIdleReaper()
            }
        }
    }
}

internal fun HeadlessBrowserEngine.scheduleIdleReaper() {
    if (sessions.isEmpty()) return
    if (idleReaperScheduled.compareAndSet(false, true)) {
        mainHandler.postDelayed(idleReaperRunnable, IDLE_REAPER_INTERVAL_MS)
    }
}

internal fun <T> HeadlessBrowserEngine.withSessionLock(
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
                hint = "请等待用户在浏览器中点击「交还 AI」后再重试。",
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
            lastAgentActionMs = System.currentTimeMillis()
            publishUiState()
        }
        resumeSessionSync(session)
        return block()
    } finally {
        if (actionLabel != null) {
            agentActionLabel = prevLabel
            lastAgentActionMs = System.currentTimeMillis()
            publishUiState()
        }
        session.touch()
        if (!session.isHeaded && !session.destroyed && !session.renderProcessGone) {
            scheduleIdleFreeze(session)
        }
        session.opLock.unlock()
    }
}

internal fun HeadlessBrowserEngine.requireSession(id: String): BrowserSession {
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

internal fun HeadlessBrowserEngine.remainingBudgetMs(deadlineMs: Long?, defaultMs: Long): Long {
    if (deadlineMs == null) return defaultMs
    return (deadlineMs - System.currentTimeMillis()).coerceIn(0L, defaultMs)
}

internal fun HeadlessBrowserEngine.applyDarkModeSetting(webView: WebView, enabled: Boolean): Boolean {
    if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
        WebSettingsCompat.setAlgorithmicDarkeningAllowed(webView.settings, enabled)
        webView.setBackgroundColor(if (enabled) Color.BLACK else Color.WHITE)
        return enabled
    }
    return false
}

internal fun HeadlessBrowserEngine.updateExistingSessionConfig(
    appContext: Context,
    session: BrowserSession,
    darkMode: Boolean?,
    userAgent: String?,
    initScript: String?,
    newWidth: Int?,
    newHeight: Int?,
    deadlineMs: Long?,
    ignoreHttpsErrors: Boolean? = null,
) {
    if (ignoreHttpsErrors != null) session.ignoreHttpsErrors = ignoreHttpsErrors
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

internal fun HeadlessBrowserEngine.ensureActivityDestroyHook() {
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

internal fun HeadlessBrowserEngine.attachImageReaderListener(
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
internal fun HeadlessBrowserEngine.createSession(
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
    stealth: Boolean = true,
    ignoreHttpsErrors: Boolean = false,
    parentSessionId: String? = null,
    userOpened: Boolean = false,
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
        var createdRuntimeInitHandler: androidx.webkit.ScriptHandler? = null
        val densityDpi = 160
        val msgBridge = MsgBridge(UUID.randomUUID().toString().replace("-", ""))
        val supportsWebMsg = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        val supportsDocStart = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        val isDesktop = userAgent.isNullOrBlank() ||
            userAgent.equals("desktop", ignoreCase = true) ||
            (!userAgent.equals("mobile", ignoreCase = true) && !userAgent.equals("default", ignoreCase = true))
        val runtimeInitJs = buildBrowserRuntimeInitScript(WEB_MSG_BRIDGE_NAME, msgBridge.secret, stealth, desktop = isDesktop)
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

            msgBridge.eventHandler = { msg ->
                val kind = msg.optString("kind")
                val s = sessionHolder.get()
                if (s != null && !s.destroyed) {
                    when (kind) {
                        "net_resp" -> {
                            val respUrl = msg.optString("url").trim()
                            val respMethod = msg.optString("method").trim()
                            val nowTs = System.currentTimeMillis()
                            s.lastNetworkEventMs = nowTs
                            synchronized(netLog) {
                                var matched: JSONObject? = null
                                val iter = netLog.descendingIterator()
                                while (iter.hasNext()) {
                                    val entry = iter.next()
                                    val age = nowTs - entry.optLong("ts", 0L)
                                    if (age > 20_000L) break
                                    if (entry.optString("url") == respUrl &&
                                        (respMethod.isEmpty() || entry.optString("method").equals(respMethod, ignoreCase = true)) &&
                                        !entry.has("status")
                                    ) {
                                        matched = entry
                                        break
                                    }
                                }
                                val targetObj = matched ?: JSONObject().also { fresh ->
                                    fresh.put("id", "req_${s.networkReqSeq.incrementAndGet()}")
                                    fresh.put("url", respUrl)
                                    fresh.put("method", respMethod.ifEmpty { "GET" })
                                    fresh.put("isMainFrame", false)
                                    fresh.put("blocked", false)
                                    fresh.put("ts", nowTs)
                                    if (netLog.size >= MAX_NETWORK_LOG) netLog.removeFirst()
                                    netLog.addLast(fresh)
                                }
                                targetObj.put("transport", msg.optString("transport", "fetch"))
                                targetObj.put("status", msg.optInt("status", 0))
                                msg.optString("statusText").takeIf { it.isNotEmpty() }?.let { targetObj.put("statusText", it) }
                                msg.optString("contentType").takeIf { it.isNotEmpty() }?.let { targetObj.put("contentType", it) }
                                targetObj.put("durationMs", msg.optLong("durationMs", 0L))
                                msg.optJSONObject("responseHeaders")?.takeIf { it.length() > 0 }?.let {
                                    targetObj.put("responseHeaders", it)
                                }
                                msg.optString("requestBody").takeIf { it.isNotEmpty() }?.let {
                                    targetObj.put("requestBody", it.take(4096))
                                }
                                msg.optString("body").takeIf { it.isNotEmpty() }?.let {
                                    targetObj.put("body", it.take(65536))
                                    if (msg.optBoolean("bodyTruncated", false)) {
                                        targetObj.put("bodyTruncated", true)
                                    }
                                }
                                msg.optString("bodyPreview").takeIf { it.isNotEmpty() }?.let {
                                    targetObj.put("bodyPreview", it.take(4096))
                                }
                                msg.optString("error").takeIf { it.isNotEmpty() }?.let {
                                    targetObj.put("error", it)
                                }
                            }
                        }
                        "blob_start" -> onBlobStreamStart(appContext, s, msg)
                        "blob_chunk" -> onBlobStreamChunk(s, msg)
                        "blob_end" -> onBlobStreamEnd(appContext, s, msg)
                        "blob_error" -> onBlobStreamError(s, msg)
                        "http_download_intent" -> onHttpDownloadIntent(appContext, s, msg)
                        "data_download" -> onDataDownloadPayload(appContext, s, msg)
                        "blob_download" -> onBlobDownloadPayload(appContext, s, msg)
                    }
                }
            }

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
                if (supportsDocStart) {
                    runCatching { createdRuntimeInitHandler?.remove() }
                    createdRuntimeInitHandler = runCatching {
                        WebViewCompat.addDocumentStartJavaScript(target, runtimeInitJs, setOf("*"))
                    }.getOrNull()
                }
                if (initScript != null && supportsDocStart) {
                    runCatching { createdInitScriptHandler?.remove() }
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
                    setSupportMultipleWindows(true)
                    javaScriptCanOpenWindowsAutomatically = true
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
                target.setDownloadListener { dlUrl, dlUa, contentDisp, mimeType, _ ->
                    sessionHolder.get()?.let { s ->
                        onWebViewDownloadTriggered(appContext, s, dlUrl, dlUa, contentDisp, mimeType)
                    }
                }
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
                                    .put("message", msg.message())
                                    .put("ts", System.currentTimeMillis()),
                            )
                        }
                        return true
                    }

                    private fun recordHeadlessDialog(
                        type: String,
                        message: String?,
                        defaultValue: String? = null,
                        handledAction: String = "accept",
                        promptResponse: String? = null,
                    ) {
                        val s = sessionHolder.get() ?: return
                        synchronized(s.dialogLog) {
                            if (s.dialogLog.size >= MAX_DIALOG_LOG) s.dialogLog.removeFirst()
                            s.dialogLog.addLast(
                                JSONObject().apply {
                                    put("type", type)
                                    put("message", message.orEmpty().take(300))
                                    put("handled", handledAction)
                                    if (defaultValue != null) put("defaultValue", defaultValue.take(120))
                                    if (promptResponse != null) put("promptText", promptResponse.take(120))
                                    put("ts", System.currentTimeMillis())
                                },
                            )
                        }
                    }

                    private fun consumeDialogPolicy(): BrowserDialogPolicy? {
                        val s = sessionHolder.get() ?: return null
                        val current = s.dialogPolicy.get() ?: return null
                        if (!current.persistent) {
                            s.dialogPolicy.compareAndSet(current, null)
                        }
                        return current
                    }

                    private fun shouldLetUserHandleJsDialog(): Boolean {
                        val s = sessionHolder.get() ?: return false
                        if (s.dialogPolicy.get() != null) return false
                        return s.isHeaded && (userTakeover || pendingUserRequestHolder != null)
                    }

                    override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                        if (shouldLetUserHandleJsDialog()) return false
                        val policy = consumeDialogPolicy()
                        val action = policy?.action ?: "accept"
                        recordHeadlessDialog("alert", message, handledAction = action)
                        if (action == "dismiss") result?.cancel() else result?.confirm()
                        return true
                    }

                    override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                        if (shouldLetUserHandleJsDialog()) return false
                        val policy = consumeDialogPolicy()
                        val action = policy?.action ?: "accept"
                        recordHeadlessDialog("confirm", message, handledAction = action)
                        if (action == "dismiss") result?.cancel() else result?.confirm()
                        return true
                    }

                    override fun onJsPrompt(
                        view: WebView?,
                        url: String?,
                        message: String?,
                        defaultValue: String?,
                        result: JsPromptResult?,
                    ): Boolean {
                        if (shouldLetUserHandleJsDialog()) return false
                        val policy = consumeDialogPolicy()
                        val action = policy?.action ?: "accept"
                        val reply = policy?.promptText ?: defaultValue ?: ""
                        recordHeadlessDialog("prompt", message, defaultValue, handledAction = action, promptResponse = if (action == "dismiss") null else reply)
                        if (action == "dismiss") result?.cancel() else result?.confirm(reply)
                        return true
                    }

                    override fun onJsBeforeUnload(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                        if (shouldLetUserHandleJsDialog()) return false
                        val policy = consumeDialogPolicy()
                        val action = policy?.action ?: "accept"
                        recordHeadlessDialog("beforeunload", message, handledAction = action)
                        if (action == "dismiss") result?.cancel() else result?.confirm()
                        return true
                    }

                    override fun onShowFileChooser(
                        webView: WebView?,
                        filePathCallback: ValueCallback<Array<Uri>>?,
                        fileChooserParams: FileChooserParams?,
                    ): Boolean {
                        if (filePathCallback == null) return false
                        val s = sessionHolder.get() ?: return false
                        val staged = s.pendingUploadUris.getAndSet(null)
                        if (staged != null) {
                            runCatching { filePathCallback.onReceiveValue(staged) }
                            s.pendingUploadConsumedLatch.getAndSet(null)?.countDown()
                            return true
                        }
                        if (s.isHeaded) {
                            return BrowserFileChooserBridge.launch(filePathCallback, fileChooserParams)
                        }
                        return false
                    }

                    override fun onCreateWindow(
                        view: WebView?,
                        isDialog: Boolean,
                        isUserGesture: Boolean,
                        resultMsg: Message?,
                    ): Boolean {
                        val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                        val parent = sessionHolder.get() ?: return false
                        if (parent.destroyed || parent.renderProcessGone) return false
                        evictOldestIfAtCapacity()
                        val childId = "br_${UUID.randomUUID().toString().replace("-", "").take(8)}"
                        val childUa = if (parent.desktopMode) "desktop" else "mobile"
                        val child = runCatching {
                            createSession(
                                appContext = appContext,
                                id = childId,
                                width = parent.width,
                                height = parent.height,
                                preferHardware = parent.hardware,
                                isolatedProfile = parent.isolatedProfile,
                                userAgent = childUa,
                                darkMode = parent.darkMode,
                                initScript = null,
                                blockMedia = parent.blockMedia,
                                blockUrls = parent.blockUrls,
                                requestCwd = parent.requestCwd,
                                deadlineMs = null,
                                stealth = parent.stealth,
                                ignoreHttpsErrors = parent.ignoreHttpsErrors,
                                parentSessionId = parent.id,
                                userOpened = parent.userOpened,
                            )
                        }.getOrNull() ?: return false
                        child.desktopMode = parent.desktopMode
                        val prev = sessions.put(childId, child)
                        if (prev != null && prev !== child) teardownSession(prev)
                        synchronized(parent.openedChildSessionIds) {
                            if (parent.openedChildSessionIds.size >= 16) parent.openedChildSessionIds.removeFirst()
                            parent.openedChildSessionIds.addLast(childId)
                        }
                        scheduleIdleReaper()
                        if (parent.isHeaded && activeOverlaySessionId == parent.id) {
                            activeOverlaySessionId = childId
                        }
                        lastActiveSessionId = childId
                        transport.webView = child.webView
                        resultMsg.sendToTarget()
                        publishUiState()
                        return true
                    }

                    override fun onCloseWindow(window: WebView?) {
                        val s = sessionHolder.get() ?: return
                        val parentId = s.parentSessionId
                        destroySession(s.id)
                        if (parentId != null && sessions.containsKey(parentId)) {
                            activeOverlaySessionId = parentId
                            lastActiveSessionId = parentId
                            publishUiState()
                        }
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
                                        .put("message", "Blocked external app link: ${reqUrl.orEmpty().take(160)}")
                                        .put("ts", System.currentTimeMillis()),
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
                        val reqMethod = request.method
                        val nowTs = System.currentTimeMillis()
                        if (sess != null) sess.lastNetworkEventMs = nowTs

                        // 1. User-defined route mock / abort rules
                        val matchedRule = if (sess != null) {
                            synchronized(sess.routeRules) {
                                sess.routeRules.firstOrNull { matchBrowserRouteRule(reqUrl, reqMethod, it) }
                            }
                        } else {
                            null
                        }
                        val reqId = sess?.let { "req_${it.networkReqSeq.incrementAndGet()}" } ?: "req_0"
                        if (matchedRule != null) {
                            synchronized(netLog) {
                                if (netLog.size >= MAX_NETWORK_LOG) netLog.removeFirst()
                                netLog.addLast(
                                    JSONObject().apply {
                                        put("id", reqId)
                                        put("url", reqUrl)
                                        put("method", reqMethod)
                                        put("isMainFrame", request.isForMainFrame)
                                        put("blocked", matchedRule.abort)
                                        put("mocked", true)
                                        put("routeId", matchedRule.id)
                                        put("status", if (matchedRule.abort) 0 else matchedRule.status)
                                        put("ts", nowTs)
                                    },
                                )
                            }
                            return if (matchedRule.abort) {
                                WebResourceResponse("text/plain", "UTF-8", 502, "Aborted", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                            } else {
                                val reason = when (matchedRule.status) {
                                    in 200..299 -> "OK"
                                    in 300..399 -> "Redirect"
                                    404 -> "Not Found"
                                    in 400..499 -> "Client Error"
                                    else -> "Server Error"
                                }
                                val respHeaders = LinkedHashMap<String, String>(matchedRule.headers)
                                if (respHeaders.keys.none { it.equals("Access-Control-Allow-Origin", ignoreCase = true) }) {
                                    respHeaders["Access-Control-Allow-Origin"] = "*"
                                }
                                WebResourceResponse(
                                    matchedRule.contentType,
                                    "UTF-8",
                                    matchedRule.status,
                                    reason,
                                    respHeaders,
                                    ByteArrayInputStream(matchedRule.body.toByteArray(Charsets.UTF_8)),
                                )
                            }
                        }

                        // 2. Offline network simulation
                        if (sess != null && sess.offline && !request.url.host.equals(LOCAL_ASSET_DOMAIN, ignoreCase = true)) {
                            synchronized(netLog) {
                                if (netLog.size >= MAX_NETWORK_LOG) netLog.removeFirst()
                                netLog.addLast(
                                    JSONObject().apply {
                                        put("id", reqId)
                                        put("url", reqUrl)
                                        put("method", reqMethod)
                                        put("isMainFrame", request.isForMainFrame)
                                        put("blocked", true)
                                        put("offlineBlocked", true)
                                        put("status", 503)
                                        put("ts", nowTs)
                                    },
                                )
                            }
                            return WebResourceResponse("text/plain", "UTF-8", 503, "Offline", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                        }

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
                                    put("id", reqId)
                                    put("url", reqUrl)
                                    put("method", reqMethod)
                                    put("isMainFrame", request.isForMainFrame)
                                    put("blocked", blocked)
                                    if (headerObj.length() > 0) put("headers", headerObj)
                                    put("ts", nowTs)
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
                        if (!startedUrl.isNullOrEmpty()) {
                            s.currentUrl = startedUrl
                            s.recordVisitedOrigin(startedUrl)
                        }
                        s.lastError = null
                        s.lastSnapshotTree = null
                        s.lastNetworkEventMs = System.currentTimeMillis()
                        s.loading = true
                        s.progress = 10
                        // Unblock any in-flight async eval immediately when navigation tears down the old JS context.
                        s.msgBridge.cancelAll(
                            JSONObject()
                                .put("navigated", true)
                                .put("url", startedUrl ?: s.currentUrl)
                                .toString(),
                        )
                        if (!supportsDocStart) {
                            runCatching { view.evaluateJavascript(runtimeInitJs, null) }
                        }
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
                            if (!finishedUrl.isNullOrEmpty()) {
                                s.currentUrl = finishedUrl
                                s.recordVisitedOrigin(finishedUrl)
                            }
                            val t = runCatching { view.title }.getOrNull()
                            if (!t.isNullOrBlank()) s.title = t
                            if (s.isHeaded && s.desktopMode) {
                                applyHeadedViewportOverrideOnMain(s)
                            }
                            if (!supportsDocStart) {
                                runCatching { view.evaluateJavascript(runtimeInitJs, null) }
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

                    @SuppressLint("WebViewClientOnReceivedSslError")
                    override fun onReceivedSslError(
                        view: WebView,
                        handler: SslErrorHandler,
                        error: SslError,
                    ) {
                        val s = sessionHolder.get()
                        val host = runCatching { Uri.parse(error.url)?.host }.getOrNull()
                        if (s?.ignoreHttpsErrors == true || isLocalDevHttpsHost(host)) {
                            handler.proceed()
                            return
                        }
                        handler.cancel()
                        val msg = "SSL error (${error.primaryError}) on ${error.url.orEmpty()}"
                        s?.lastError = msg
                        synchronized(conLog) {
                            if (conLog.size >= MAX_CONSOLE_LOG) conLog.removeFirst()
                            conLog.addLast(
                                JSONObject()
                                    .put("level", "error")
                                    .put("message", msg)
                                    .put("ts", System.currentTimeMillis()),
                            )
                        }
                        val waiter = s?.activeNav?.get()
                        if (waiter != null && s != null && waiter.generation == s.navGeneration.get()) {
                            waiter.latch.countDown()
                        }
                    }

                    override fun onRenderProcessGone(
                        view: WebView,
                        detail: RenderProcessGoneDetail,
                    ): Boolean {
                        val s = sessionHolder.get()
                        if (s != null) {
                            s.renderProcessGone = true
                            s.abortLatch.countDown()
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
            val activeVirtualDisplay = vDisplay
            if (activeVirtualDisplay != null && activeActivity != null) {
                val pres = object : Presentation(activeActivity, activeVirtualDisplay.display) {}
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
                parentSessionId = parentSessionId,
                userOpened = userOpened,
                stealth = stealth,
                ignoreHttpsErrors = ignoreHttpsErrors,
                requestCwd = requestCwd,
                blockMedia = blockMedia,
                blockUrls = blockUrls,
                desktopMode = isDesktop,
                darkMode = appliedDarkMode,
                initScriptApplied = initScriptAppliedFlag,
                initScriptHandler = createdInitScriptHandler,
                runtimeInitScriptHandler = createdRuntimeInitHandler,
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
            val orphanProfile = createdProfileName
            if (isolatedProfile && orphanProfile != null && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                runCatching { ProfileStore.getInstance().deleteProfile(orphanProfile) }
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


internal fun HeadlessBrowserEngine.layoutOffscreenWebView(webView: WebView, width: Int, height: Int) {
    val wSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
    val hSpec = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
    webView.measure(wSpec, hSpec)
    webView.layout(0, 0, width, height)
}

internal fun HeadlessBrowserEngine.navigateToTarget(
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
        if (sleepMs > 0L) awaitSessionPause(session, sleepMs)
    }
    if (waitForSelector != null) {
        val selectorBudget = remainingBudgetMs(deadlineMs, 10_000L)
        if (selectorBudget > 0L && !session.destroyed && !session.renderProcessGone) {
            if (session.supportsWebMessageListener) {
                val (token, latch, _) = session.msgBridge.register()
                val secretQ = JSONObject.quote(session.msgBridge.secret)
                val tokenQ = JSONObject.quote(token)
                val observerScript = """
                    (() => {
                      const check = () => {
                        ${buildTargetResolveJs(ref = null, selector = waitForSelector)}
                        return Boolean(el);
                      };
                      const done = (found) => {
                        try {
                          if (typeof $WEB_MSG_BRIDGE_NAME !== 'undefined' && $WEB_MSG_BRIDGE_NAME.postMessage) {
                            $WEB_MSG_BRIDGE_NAME.postMessage(JSON.stringify({ secret: $secretQ, token: $tokenQ, payload: found ? 'true' : 'false' }));
                          }
                        } catch (_) {}
                      };
                      if (check()) { done(true); return; }
                      let finished = false;
                      let timer = null;
                      const finish = (found) => {
                        if (finished) return;
                        finished = true;
                        try { obs.disconnect(); } catch (_) {}
                        if (timer !== null) clearTimeout(timer);
                        done(found);
                      };
                      const obs = new MutationObserver(() => {
                        try { if (check()) finish(true); } catch (_) {}
                      });
                      try {
                        obs.observe(document.documentElement || document, { childList: true, subtree: true, attributes: true });
                      } catch (_) { finish(false); return; }
                      timer = setTimeout(() => finish(check()), $selectorBudget);
                    })()
                """.trimIndent()
                mainHandler.post {
                    if (session.destroyed || session.renderProcessGone) {
                        session.msgBridge.remove(token)
                        latch.countDown()
                        return@post
                    }
                    runCatching { session.webView.evaluateJavascript(observerScript, null) }
                        .onFailure {
                            session.msgBridge.remove(token)
                            latch.countDown()
                        }
                }
                runCatching { latch.await(selectorBudget + 250L, TimeUnit.MILLISECONDS) }
                session.msgBridge.remove(token)
            } else {
                val checkJs = "(() => { ${buildTargetResolveJs(ref = null, selector = waitForSelector)}; return Boolean(el); })()"
                val pollDeadline = System.currentTimeMillis() + selectorBudget
                while (System.currentTimeMillis() < pollDeadline && !session.destroyed && !session.renderProcessGone) {
                    val evalTimeout = (pollDeadline - System.currentTimeMillis()).coerceIn(500L, 3_000L)
                    if (evalJsSync(session, checkJs, evalTimeout) == "true") break
                    val pause = (pollDeadline - System.currentTimeMillis()).coerceIn(0L, 150L)
                    if (pause > 0L && !awaitSessionPause(session, pause)) break
                }
            }
        }
    }
}


internal fun HeadlessBrowserEngine.destroySession(id: String): Boolean {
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

internal fun HeadlessBrowserEngine.teardownSession(s: BrowserSession) {
    s.destroyed = true
    s.abortLatch.countDown()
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
        runCatching { s.initScriptHandler?.remove() }
        runCatching { s.runtimeInitScriptHandler?.remove() }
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

internal fun HeadlessBrowserEngine.pruneIdleSessions() {
    val now = System.currentTimeMillis()
    val pendingSessionId = pendingUserRequestHolder?.info?.sessionId
    for (s in sessions.values.toList()) {
        if (s.isHeaded || s.id == pendingSessionId) continue
        if (s.destroyed || s.renderProcessGone || now - s.lastUsedMs > IDLE_TTL_MS) {
            destroySession(s.id)
        }
    }
}

