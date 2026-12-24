package app.pi.bridge

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.content.MutableContextWrapper
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.CustomHeader
import androidx.webkit.JavaScriptExecutionWorld
import androidx.webkit.Navigation
import androidx.webkit.NavigationListener
import androidx.webkit.Page
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.ScriptHandler
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewRenderProcess
import androidx.webkit.WebViewRenderProcessClient
import app.pi.PiActivityTracker
import app.pi.ui.render.rich.svg.PiWebViewBootstrap
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.lang.ref.WeakReference
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Session creation, lifecycle, navigation, stealth Client Hints, viewport & teardown for [HeadlessBrowserEngine]. */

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
 * Synchronizes ALL Chromium User-Agent Client Hints (`Sec-CH-UA`, `Sec-CH-UA-Mobile`,
 * `Sec-CH-UA-Platform`, `Sec-CH-UA-Platform-Version`, `Sec-CH-UA-Arch`, `Sec-CH-UA-Bitness`,
 * `Sec-CH-UA-Model`, `Sec-CH-UA-Form-Factors`, and `navigator.userAgentData`) from a fresh
 * [UserAgentMetadata.Builder] so:
 *  - `"Android WebView"` is stripped from `Sec-CH-UA` brand list.
 *  - Desktop mode never leaks phone model or Android platform version.
 *  - Switching Desktop -> Mobile cleanly resets architecture/model/mobile without stale x86 leaks.
 */
internal fun HeadlessBrowserEngine.applyClientHints(
    settings: WebSettings,
    desktop: Boolean,
    defaultAndroidUa: String? = null,
) {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) return
    runCatching {
        val uaSource = defaultAndroidUa ?: settings.userAgentString
        val fullVer = extractChromeFullVersion(uaSource)
        val majorVer = extractChromeMajorVersion(uaSource)
        val brands = listOf(
            UserAgentMetadata.BrandVersion.Builder()
                .setBrand("Not)A;Brand")
                .setMajorVersion("99")
                .setFullVersion("99.0.0.0")
                .build(),
            UserAgentMetadata.BrandVersion.Builder()
                .setBrand("Chromium")
                .setMajorVersion(majorVer)
                .setFullVersion(fullVer)
                .build(),
            UserAgentMetadata.BrandVersion.Builder()
                .setBrand("Google Chrome")
                .setMajorVersion(majorVer)
                .setFullVersion(fullVer)
                .build(),
        )
        val builder = UserAgentMetadata.Builder()
            .setBrandVersionList(brands)
            .setFullVersion(fullVer)
            .setMobile(!desktop)
            .setWow64(false)
        if (desktop) {
            builder
                .setPlatform("Linux")
                .setPlatformVersion("6.8.0")
                .setArchitecture("x86")
                .setBitness(64)
                .setModel("")
        } else {
            val androidVer = Build.VERSION.RELEASE?.takeIf { it.isNotBlank() }?.let {
                if (it.contains('.')) it else "$it.0.0"
            } ?: "15.0.0"
            builder
                .setPlatform("Android")
                .setPlatformVersion(androidVer)
                .setArchitecture("arm")
                .setBitness(64)
                .setModel(Build.MODEL.orEmpty())
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA_FORM_FACTORS)) {
            builder.setFormFactors(listOf(if (desktop) "Desktop" else "Mobile"))
        }
        WebSettingsCompat.setUserAgentMetadata(settings, builder.build())
    }
}

/**
 * Persists session custom HTTP headers natively via `androidx.webkit:1.18.0` [Profile.addCustomHeader]
 * so auth/API headers survive 302 redirects and XHR/subresource requests rather than only the initial `loadUrl`.
 */
internal fun HeadlessBrowserEngine.clearProfileCustomHeadersOnMain(session: BrowserSession) {
    val toRemove = synchronized(session.appliedCustomHeaders) {
        if (session.appliedCustomHeaders.isEmpty()) return
        val copy = session.appliedCustomHeaders.toList()
        session.appliedCustomHeaders.clear()
        copy
    }
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.CUSTOM_REQUEST_HEADERS)) return
    val profile = session.profile ?: return
    for ((k, v) in toRemove) {
        val stillUsedByOther = !session.isolatedProfile && sessions.values.any { other ->
            other !== session && !other.destroyed && !other.renderProcessGone &&
                other.profileName == session.profileName &&
                synchronized(other.appliedCustomHeaders) { (k to v) in other.appliedCustomHeaders }
        }
        if (!stillUsedByOther) {
            runCatching { profile.clearCustomHeader(k, v) }
        }
    }
}

internal fun HeadlessBrowserEngine.applyProfileCustomHeadersOnMain(
    session: BrowserSession,
    headers: Map<String, String>,
    targetUrl: String?,
) {
    if (headers.isEmpty()) return
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.CUSTOM_REQUEST_HEADERS)) return
    val profile = session.profile ?: return
    val originRule = if (session.isolatedProfile) {
        setOf("*")
    } else {
        val parsed = targetUrl?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val scheme = parsed?.scheme?.lowercase()
        val host = parsed?.host?.lowercase()
        if ((scheme == "http" || scheme == "https") && !host.isNullOrBlank()) {
            val port = if (parsed.port > 0) ":${parsed.port}" else ""
            setOf("$scheme://$host$port")
        } else {
            return
        }
    }
    val nextPairs = LinkedHashSet<Pair<String, String>>()
    for ((k, v) in headers) {
        if (k.isBlank() || v.isEmpty()) continue
        if (k.equals("User-Agent", ignoreCase = true) || k.equals("Cookie", ignoreCase = true)) continue
        nextPairs.add(k to v)
    }
    // Revoke stale header values previously attached by this session before registering replacements.
    val stalePairs = synchronized(session.appliedCustomHeaders) {
        session.appliedCustomHeaders.filter { it !in nextPairs }.also { stale ->
            session.appliedCustomHeaders.removeAll(stale.toSet())
        }
    }
    for ((k, v) in stalePairs) {
        val stillUsedByOther = !session.isolatedProfile && sessions.values.any { other ->
            other !== session && !other.destroyed && !other.renderProcessGone &&
                other.profileName == session.profileName &&
                synchronized(other.appliedCustomHeaders) { (k to v) in other.appliedCustomHeaders }
        }
        if (!stillUsedByOther) {
            runCatching { profile.clearCustomHeader(k, v) }
        }
    }
    for ((k, v) in nextPairs) {
        runCatching {
            profile.addCustomHeader(CustomHeader(k, v, originRule))
            synchronized(session.appliedCustomHeaders) { session.appliedCustomHeaders.add(k to v) }
        }
    }
}

/**
 * Reversibly enforces a 1280px desktop layout viewport when a Desktop-mode tab is displayed inside
 * the headed phone overlay, saving the page's original `<meta name="viewport">` so
 * [restoreHeadedViewportOverrideOnMain] restores it intact when returning to headless or mobile mode.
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
        (() => {
          try {
            const head = document.head || document.documentElement;
            if (!head) return;
            const content = 'width=1280, initial-scale=$scaleStr, minimum-scale=0.2, maximum-scale=5.0, user-scalable=yes';
            const metas = document.querySelectorAll('meta[name="viewport"]');
            if (metas.length > 0) {
              const primary = metas[0];
              if (!primary.hasAttribute('data-pi-orig-vp')) {
                primary.setAttribute('data-pi-orig-vp', primary.getAttribute('content') || '');
              }
              primary.setAttribute('content', content);
            } else {
              const m = document.createElement('meta');
              m.setAttribute('name', 'viewport');
              m.setAttribute('data-pi-added-vp', '1');
              m.setAttribute('content', content);
              head.appendChild(m);
            }
          } catch (_) {}
        })();
    """.trimIndent()
    runCatching { wv.evaluateJavascript(js, null) }
}

/**
 * Restores the page's original `<meta name="viewport">` mutated by [applyHeadedViewportOverrideOnMain].
 */
internal fun HeadlessBrowserEngine.restoreHeadedViewportOverrideOnMain(session: BrowserSession) {
    if (session.destroyed || session.renderProcessGone) return
    val js = """
        (() => {
          try {
            const added = document.querySelectorAll('meta[data-pi-added-vp="1"]');
            for (const m of added) m.remove();
            const patched = document.querySelectorAll('meta[data-pi-orig-vp]');
            for (const m of patched) {
              const orig = m.getAttribute('data-pi-orig-vp');
              if (orig !== null) m.setAttribute('content', orig);
              m.removeAttribute('data-pi-orig-vp');
            }
          } catch (_) {}
        })();
    """.trimIndent()
    runCatching { session.webView.evaluateJavascript(js, null) }
}

/**
 * Hot-reinstalls the `document_start` runtime script after toggling Desktop/Mobile mode or stealth
 * so `navigator.platform` & `maxTouchPoints` stay 100% consistent on subsequent loads/reloads.
 */
internal fun HeadlessBrowserEngine.reinstallRuntimeInitScriptOnMain(session: BrowserSession) {
    if (session.destroyed || session.renderProcessGone) return
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
    runCatching { session.runtimeInitScriptHandler?.remove() }
    session.runtimeInitScriptHandler = null
    val runtimeJs = buildBrowserRuntimeInitScript(
        bridgeName = WEB_MSG_BRIDGE_NAME,
        secret = session.msgBridge.secret,
        stealth = session.stealth,
        desktop = session.desktopMode,
        eventChannel = if (session.supportsIsolatedWorld) session.customEventChannel else null,
        binary = session.supportsBinaryWebMessage,
        guardKey = session.runtimeGuardKey,
    )
    session.runtimeInitScriptHandler = runCatching {
        WebViewCompat.addDocumentStartJavaScript(session.webView, runtimeJs, setOf("*"))
    }.getOrNull()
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

internal fun HeadlessBrowserEngine.denyPendingPermission(forSessionId: String? = null) {
    val holder = pendingPermissionHolder ?: return
    if (forSessionId != null && holder.prompt.sessionId != forSessionId) return
    pendingPermissionHolder = null
    mainHandler.post {
        runCatching { holder.webPermissionRequest?.deny() }
        runCatching {
            val origin = holder.geoOrigin
            if (origin != null) holder.geoCallback?.invoke(origin, false, false)
        }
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
            userOpened = s.userOpened,
            audioMuted = s.audioMuted,
            httpStatus = s.lastHttpStatus,
            fcpMs = s.fcpMs,
            lcpMs = s.lcpMs,
            faviconVersion = s.faviconVersion.get(),
            agentActionLabel = s.activeActionLabel,
            lastError = s.lastError,
        )
    }
    val resolvedActiveId = activeOverlaySessionId?.takeIf { id -> alive.any { it.id == id } }
        ?: lastActiveSessionId?.takeIf { id -> alive.any { it.id == id } }
        ?: alive.lastOrNull()?.id
    activeOverlaySessionId = resolvedActiveId
    // Derive active action label from the focused tab first, falling back to any busy session (no cross-tab clobbering).
    val effectiveActionLabel = tabs.firstOrNull { it.id == resolvedActiveId }?.agentActionLabel
        ?: tabs.firstOrNull { it.agentActionLabel != null }?.agentActionLabel
    val nowMs = System.currentTimeMillis()
    val recentlyActive = effectiveActionLabel != null || (lastAgentActionMs > 0L && nowMs - lastAgentActionMs < 90_000L && tabs.isNotEmpty())
    val timelineSnap = synchronized(recentTimeline) { recentTimeline.toList() }
    val dlCount = synchronized(recentDownloads) { recentDownloads.size }
    _uiState.value = BrowserUiState(
        sessions = tabs,
        activeSessionId = resolvedActiveId,
        blankTabActive = blankTabActive && tabs.isNotEmpty(),
        overlayMode = overlayMode,
        userTakeover = userTakeover,
        touchToTakeover = touchToTakeoverEnabled,
        searchEngine = currentSearchEngine,
        agentActionLabel = effectiveActionLabel,
        agentRecentlyActive = recentlyActive,
        agentVisualEvent = latestVisualEvent?.takeIf { nowMs - it.ts < 2_400L },
        timeline = timelineSnap,
        pendingUserRequest = pendingUserRequestHolder?.info,
        pendingPermission = pendingPermissionHolder?.prompt,
        hasFullScreenVideo = fullScreenCustomViewHolder != null,
        latestDownload = latestDownloadNotice,
        recentDownloadCount = dlCount,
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
    runCatching { session.presentation?.hide() }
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
    if (!session.isHeaded && session.hardware) {
        runCatching {
            if (session.presentation?.isShowing == false) {
                session.presentation.show()
            }
        }
    }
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
    fun assertNotTakenOver() {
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
    }
    assertNotTakenOver()
    session.opLock.lock()
    val prevLabel = session.activeActionLabel
    try {
        // Re-check takeover inside opLock to close the TOCTOU window.
        assertNotTakenOver()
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
            session.activeActionLabel = actionLabel
            lastAgentActionMs = System.currentTimeMillis()
            publishUiState()
        }
        resumeSessionSync(session)
        return block()
    } finally {
        if (actionLabel != null) {
            session.activeActionLabel = prevLabel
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
                applyClientHints(session.webView.settings, isDesktop, defaultUa)
                val modeChanged = session.desktopMode != isDesktop
                session.desktopMode = isDesktop
                if (modeChanged) {
                    reinstallRuntimeInitScriptOnMain(session)
                    if (!isDesktop) restoreHeadedViewportOverrideOnMain(session)
                }
            }
            if (initScript != null && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                runCatching { session.initScriptHandler?.remove() }
                session.initScriptHandler = null
                session.userInitScriptSource = initScript
                val h = runCatching { WebViewCompat.addDocumentStartJavaScript(session.webView, initScript, setOf("*")) }.getOrNull()
                if (h != null) {
                    session.initScriptHandler = h
                    session.initScriptApplied = true
                }
            }
            if (needsResize) {
                val w = newWidth ?: session.width
                val h = newHeight ?: session.height
                if (session.hardware && session.virtualDisplay != null) {
                    runCatching {
                        val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
                        attachImageReaderListener(
                            reader = newReader,
                            handler = sharedReaderHandler(),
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
            val wantCapture = captureRequested.get()
            synchronized(readerLock) {
                val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@synchronized
                try {
                    // On-demand decode ONLY during an active screenshot request (saves ~4.1 MB RAM per idle tab).
                    if (wantCapture) {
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
            if (wantCapture) {
                frameWaitLatch.getAndSet(null)?.countDown()
            }
        }
    }, handler)
}

@androidx.annotation.OptIn(markerClass = [Profile.ExperimentalWarmUpRendererProcess::class])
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
    BrowserScriptLoader.init(appContext)
    ensureActivityDestroyHook()
    val buildOnMain: () -> BrowserSession = {
        PiWebViewBootstrap.ensureWholeDocumentDraw()
        val netLog = ArrayDeque<NetworkLogEntry>(MAX_NETWORK_LOG)
        val conLog = ArrayDeque<JSONObject>(MAX_CONSOLE_LOG)
        var vDisplay: VirtualDisplay? = null
        var presentation: Presentation? = null
        var reader: ImageReader? = null
        val readerLock = Any()
        val lastHardwareFrame = AtomicReference<Bitmap?>(null)
        val frameWaitLatch = AtomicReference<CountDownLatch?>(null)
        val captureRequested = AtomicBoolean(false)
        var wv: WebView? = null
        var createdProfileName: String? = null
        var createdProfile: Profile? = null
        var initScriptAppliedFlag = false
        var createdInitScriptHandler: ScriptHandler? = null
        var createdRuntimeInitHandler: ScriptHandler? = null
        var createdIsolatedWorld: JavaScriptExecutionWorld? = null
        var createdIsolatedScriptHandler: ScriptHandler? = null
        var createdNavListener: NavigationListener? = null
        val densityDpi = 160
        val msgBridge = MsgBridge(UUID.randomUUID().toString().replace("-", ""))
        val customEventChannel = "pi_ev_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val runtimeGuardKey = "__g_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val supportsWebMsg = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        val supportsDocStart = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        val supportsIsolatedWorld = supportsWebMsg && WebViewFeature.isFeatureSupported(WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD)
        val supportsBinaryWebMessage = supportsWebMsg && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER)
        val isDesktop = userAgent.isNullOrBlank() ||
            userAgent.equals("desktop", ignoreCase = true) ||
            (!userAgent.equals("mobile", ignoreCase = true) && !userAgent.equals("default", ignoreCase = true))
        val runtimeInitJs = buildBrowserRuntimeInitScript(
            bridgeName = WEB_MSG_BRIDGE_NAME,
            secret = msgBridge.secret,
            stealth = stealth,
            desktop = isDesktop,
            eventChannel = if (supportsIsolatedWorld) customEventChannel else null,
            binary = supportsBinaryWebMessage,
            guardKey = runtimeGuardKey,
        )
        val isolatedInitJs = if (supportsIsolatedWorld) {
            buildBrowserIsolatedWorldInitScript(
                bridgeName = WEB_MSG_BRIDGE_NAME,
                secret = msgBridge.secret,
                eventChannel = customEventChannel,
                binary = supportsBinaryWebMessage,
            )
        } else {
            ""
        }
        val activeActivity = PiActivityTracker.currentActivity()
        var hostContext: Context = appContext

        try {
            if (preferHardware && activeActivity != null) {
                var tmpReader: ImageReader? = null
                var tmpDisplay: VirtualDisplay? = null
                val hwOk = runCatching {
                    val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                    val imgReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
                    tmpReader = imgReader
                    attachImageReaderListener(
                        reader = imgReader,
                        handler = sharedReaderHandler(),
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
                } else {
                    runCatching { tmpDisplay?.release() }
                    runCatching { tmpReader?.setOnImageAvailableListener(null, null) }
                    runCatching { tmpReader?.close() }
                    hostContext = appContext
                }
            }

            val sessionHolder = AtomicReference<BrowserSession?>()
            val contextWrapper = MutableContextWrapper(hostContext)
            var headlessContext: Context = hostContext
            var headlessContainer: FrameLayout? = null

            msgBridge.binaryHandler = { bytes ->
                sessionHolder.get()?.let { s ->
                    if (!s.destroyed) onBlobBinaryChunk(s, bytes)
                }
            }

            msgBridge.eventHandler = { msg, replyProxy, isMainFrame ->
                val kind = msg.optString("kind")
                val s = sessionHolder.get()
                if (s != null && !s.destroyed) {
                    when (kind) {
                        "world_ready" -> {
                            if (isMainFrame && replyProxy != null) {
                                s.isolatedReplyProxy.set(replyProxy)
                                s.isolatedWorldReadyLatch.getAndSet(null)?.countDown()
                            }
                        }
                        "net_resp" -> {
                            val respUrl = msg.optString("url").trim()
                            val respMethod = msg.optString("method").trim().uppercase()
                            val nowTs = System.currentTimeMillis()
                            s.lastNetworkEventMs = nowTs
                            val key = "${respMethod.ifEmpty { "GET" }}|$respUrl"
                            var matched = s.pendingNetByKey.remove(key)
                            if (matched == null && respMethod.isEmpty()) {
                                matched = s.pendingNetByKey.remove("GET|$respUrl")
                            }
                            synchronized(netLog) {
                                if (matched == null) {
                                    var scanned = 0
                                    val iter = netLog.descendingIterator()
                                    while (iter.hasNext() && scanned < 32) {
                                        scanned++
                                        val entry = iter.next()
                                        if (nowTs - entry.ts > 20_000L) break
                                        if (!entry.hasStatus && entry.url == respUrl &&
                                            (respMethod.isEmpty() || entry.method.equals(respMethod, ignoreCase = true))
                                        ) {
                                            matched = entry
                                            break
                                        }
                                    }
                                }
                                val targetEntry = matched ?: NetworkLogEntry(
                                    id = "req_${s.networkReqSeq.incrementAndGet()}",
                                    url = respUrl,
                                    method = respMethod.ifEmpty { "GET" },
                                    isMainFrame = false,
                                    ts = nowTs,
                                ).also { fresh ->
                                    if (netLog.size >= MAX_NETWORK_LOG) {
                                        val evicted = netLog.removeFirst()
                                        s.pendingNetByKey.remove("${evicted.method}|${evicted.url}", evicted)
                                    }
                                    netLog.addLast(fresh)
                                }
                                targetEntry.transport = msg.optString("transport", "fetch")
                                targetEntry.hasStatus = true
                                targetEntry.status = msg.optInt("status", 0)
                                msg.optString("statusText").takeIf { it.isNotEmpty() }?.let { targetEntry.statusText = it }
                                msg.optString("contentType").takeIf { it.isNotEmpty() }?.let { targetEntry.contentType = it }
                                targetEntry.hasDuration = true
                                targetEntry.durationMs = msg.optLong("durationMs", 0L)
                                msg.optJSONObject("responseHeaders")?.takeIf { it.length() > 0 }?.let {
                                    targetEntry.responseHeaders = it
                                }
                                msg.optString("requestBody").takeIf { it.isNotEmpty() }?.let {
                                    targetEntry.requestBody = it.take(4096)
                                }
                                msg.optString("body").takeIf { it.isNotEmpty() }?.let {
                                    targetEntry.body = it.take(65536)
                                    if (msg.optBoolean("bodyTruncated", false)) {
                                        targetEntry.bodyTruncated = true
                                    }
                                }
                                msg.optString("bodyPreview").takeIf { it.isNotEmpty() }?.let {
                                    targetEntry.bodyPreview = it.take(4096)
                                }
                                msg.optString("error").takeIf { it.isNotEmpty() }?.let {
                                    targetEntry.error = it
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
                        if (WebViewFeature.isFeatureSupported(WebViewFeature.WARM_UP_RENDERER_PROCESS)) {
                            runCatching { p.warmUpRendererProcess() }
                        }
                    }
                }
                val cm = createdProfile?.cookieManager ?: CookieManager.getInstance()
                cm.setAcceptCookie(true)
                cm.setAcceptThirdPartyCookies(target, true)

                // Isolated JS Execution World (androidx.webkit 1.18.0): zero window.__pi* leak into page main world!
                var isolatedWired = false
                if (supportsIsolatedWorld) {
                    runCatching {
                        val world = WebViewCompat.getExecutionWorld(target, ISOLATED_WORLD_NAME)
                        WebViewCompat.addWebMessageListener(
                            target,
                            WEB_MSG_BRIDGE_NAME,
                            setOf("*"),
                            world,
                        ) { _, message, _, isMainFrame, replyProxy ->
                            if (message.type == WebMessageCompat.TYPE_ARRAY_BUFFER) {
                                msgBridge.onBinaryMessage(message.arrayBuffer)
                            } else {
                                msgBridge.onMessage(message.data, replyProxy, isMainFrame)
                            }
                        }
                        val isoHandler = WebViewCompat.addJavaScriptOnEvent(
                            target,
                            isolatedInitJs,
                            WebViewCompat.INJECTION_EVENT_DOCUMENT_START,
                            setOf("*"),
                            world,
                        )
                        createdIsolatedWorld = world
                        createdIsolatedScriptHandler = isoHandler
                        isolatedWired = true
                    }
                }
                if (!isolatedWired && supportsWebMsg) {
                    runCatching {
                        WebViewCompat.addWebMessageListener(
                            target,
                            WEB_MSG_BRIDGE_NAME,
                            setOf("*"),
                        ) { _, message, _, isMainFrame, replyProxy ->
                            if (message.type == WebMessageCompat.TYPE_ARRAY_BUFFER) {
                                msgBridge.onBinaryMessage(message.arrayBuffer)
                            } else {
                                msgBridge.onMessage(message.data, replyProxy, isMainFrame)
                            }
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

                // Official Chromium NavigationListener (androidx.webkit 1.18.0): accurate redirects, commit, DCL, status, FCP/LCP.
                if (WebViewFeature.isFeatureSupported(WebViewFeature.NAVIGATION_LISTENER)) {
                    runCatching {
                        val navListener = object : NavigationListener {
                            override fun onNavigationStarted(navigation: Navigation) {
                                val s = sessionHolder.get() ?: return
                                if (!navigation.isSameDocument) {
                                    s.isolatedReplyProxy.set(null)
                                    s.pageNavSeq.incrementAndGet()
                                    s.loading = true
                                    s.progress = 10
                                }
                                s.lastNetworkEventMs = System.currentTimeMillis()
                                publishUiState()
                            }

                            override fun onNavigationRedirected(navigation: Navigation) {
                                val s = sessionHolder.get() ?: return
                                val navUrl = navigation.url
                                if (navUrl.isNotBlank()) {
                                    s.currentUrl = navUrl
                                    s.recordVisitedOrigin(navUrl)
                                }
                                s.loading = true
                                s.lastNetworkEventMs = System.currentTimeMillis()
                                publishUiState()
                            }

                            override fun onNavigationCompleted(navigation: Navigation) {
                                val s = sessionHolder.get() ?: return
                                val navUrl = navigation.url
                                if (navUrl.isNotBlank()) {
                                    s.currentUrl = navUrl
                                    s.recordVisitedOrigin(navUrl)
                                }
                                val status = navigation.statusCode
                                if (status > 0) s.lastHttpStatus = status
                                if (navigation.didCommitErrorPage()) {
                                    val err = runCatching { navigation.webResourceError }.getOrNull()
                                    if (err != null && s.lastError == null) {
                                        s.lastError = "Load error ${err.errorCode}: ${err.description} ($navUrl)"
                                    }
                                    s.loading = false
                                    val waiter = s.activeNav.get()
                                    if (waiter != null && waiter.generation == s.navGeneration.get()) {
                                        waiter.dclLatch.countDown()
                                        waiter.latch.countDown()
                                    }
                                } else if (!navigation.didCommit()) {
                                    // Non-committed nav (e.g. HTTP 204 or download response): unblock immediately.
                                    s.loading = false
                                    val waiter = s.activeNav.get()
                                    if (waiter != null && waiter.generation == s.navGeneration.get()) {
                                        waiter.dclLatch.countDown()
                                        waiter.latch.countDown()
                                    }
                                } else if (navigation.isSameDocument) {
                                    s.loading = false
                                    s.progress = 100
                                    val waiter = s.activeNav.get()
                                    if (waiter != null && waiter.generation == s.navGeneration.get()) {
                                        waiter.dclLatch.countDown()
                                        waiter.latch.countDown()
                                    }
                                } else {
                                    val waiter = s.activeNav.get()
                                    if (waiter != null && waiter.generation == s.navGeneration.get() && waiter.waitUntil == "commit") {
                                        waiter.dclLatch.countDown()
                                        waiter.latch.countDown()
                                    }
                                }
                                publishUiState()
                            }

                            override fun onPageDomContentLoadedEvent(page: Page) {
                                val s = sessionHolder.get() ?: return
                                val waiter = s.activeNav.get()
                                if (waiter != null && waiter.generation == s.navGeneration.get()) {
                                    waiter.dclLatch.countDown()
                                    if (waiter.waitUntil == "domcontentloaded") {
                                        waiter.latch.countDown()
                                    }
                                }
                            }

                            override fun onPageLoadEvent(page: Page) {
                                val s = sessionHolder.get() ?: return
                                s.loading = false
                                s.progress = 100
                                val waiter = s.activeNav.get()
                                if (waiter != null && waiter.generation == s.navGeneration.get()) {
                                    waiter.dclLatch.countDown()
                                    waiter.latch.countDown()
                                }
                                publishUiState()
                            }

                            override fun onFirstContentfulPaintMillis(page: Page, durationMillis: Long) {
                                sessionHolder.get()?.let { it.fcpMs = durationMillis }
                            }

                            override fun onLargestContentfulPaintMillis(page: Page, durationMillis: Long) {
                                sessionHolder.get()?.let { it.lcpMs = durationMillis }
                            }
                        }
                        WebViewCompat.addNavigationListener(target, navListener)
                        createdNavListener = navListener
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
                    offscreenPreRaster = true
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
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.BACK_FORWARD_CACHE)) {
                        runCatching { WebSettingsCompat.setBackForwardCacheEnabled(this, true) }
                    }
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.DOWNLOAD_FAVICONS_ENABLED)) {
                        runCatching { WebSettingsCompat.setDownloadFaviconsEnabled(this, true) }
                    }
                    @Suppress("DEPRECATION")
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                        runCatching { WebSettingsCompat.setRequestedWithHeaderOriginAllowList(this, emptySet()) }
                    }
                    val stockUa = userAgentString
                    val resolvedUa = resolveUserAgent(userAgent, stockUa)
                    if (resolvedUa != null) userAgentString = resolvedUa
                    val initialDesktop = userAgent.isNullOrBlank() ||
                        userAgent.equals("desktop", ignoreCase = true) ||
                        (!userAgent.equals("mobile", ignoreCase = true) && !userAgent.equals("default", ignoreCase = true))
                    applyClientHints(this, initialDesktop, stockUa)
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
                                        s.activeNav.get()?.let { w ->
                                            w.dclLatch.countDown()
                                            w.latch.countDown()
                                        }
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

                    override fun onReceivedIcon(view: WebView?, icon: Bitmap?) {
                        val s = sessionHolder.get() ?: return
                        if (icon == null || icon.isRecycled) return
                        runCatching {
                            val maxDim = 64
                            val scaled = if (icon.width > maxDim || icon.height > maxDim) {
                                Bitmap.createScaledBitmap(icon, maxDim, maxDim, true)
                            } else {
                                icon.copy(Bitmap.Config.ARGB_8888, false)
                            }
                            s.favicon = scaled
                            s.faviconVersion.incrementAndGet()
                            publishUiState()
                        }
                    }

                    override fun onPermissionRequest(request: PermissionRequest?) {
                        if (request == null) return
                        val s = sessionHolder.get()
                        if (s == null || s.destroyed || !s.isHeaded) {
                            runCatching { request.deny() }
                            return
                        }
                        denyPendingPermission()
                        val origin = request.origin?.host?.ifBlank { request.origin.toString() } ?: s.currentUrl
                        val labels = request.resources.map { res ->
                            when (res) {
                                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> "camera"
                                PermissionRequest.RESOURCE_AUDIO_CAPTURE -> "microphone"
                                PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> "drm"
                                PermissionRequest.RESOURCE_MIDI_SYSEX -> "midi"
                                else -> res.substringAfterLast('.')
                            }
                        }.distinct()
                        val prompt = BrowserPermissionPrompt(
                            id = "perm_${UUID.randomUUID().toString().replace("-", "").take(6)}",
                            sessionId = s.id,
                            origin = origin,
                            resources = labels,
                            isGeolocation = false,
                        )
                        pendingPermissionHolder = PendingPermissionHolder(prompt = prompt, webPermissionRequest = request)
                        publishUiState()
                    }

                    override fun onPermissionRequestCanceled(request: PermissionRequest?) {
                        if (pendingPermissionHolder?.webPermissionRequest === request) {
                            pendingPermissionHolder = null
                            publishUiState()
                        }
                    }

                    override fun onGeolocationPermissionsShowPrompt(
                        origin: String?,
                        callback: GeolocationPermissions.Callback?,
                    ) {
                        if (callback == null || origin.isNullOrBlank()) return
                        val s = sessionHolder.get()
                        if (s == null || s.destroyed || !s.isHeaded) {
                            callback.invoke(origin, false, false)
                            return
                        }
                        denyPendingPermission()
                        val prompt = BrowserPermissionPrompt(
                            id = "geo_${UUID.randomUUID().toString().replace("-", "").take(6)}",
                            sessionId = s.id,
                            origin = origin,
                            resources = listOf("location"),
                            isGeolocation = true,
                        )
                        pendingPermissionHolder = PendingPermissionHolder(
                            prompt = prompt,
                            geoOrigin = origin,
                            geoCallback = callback,
                        )
                        publishUiState()
                    }

                    override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                        if (view == null || callback == null) return
                        val s = sessionHolder.get()
                        if (s == null || s.destroyed || !s.isHeaded) {
                            runCatching { callback.onCustomViewHidden() }
                            return
                        }
                        fullScreenCustomViewHolder?.let { prev ->
                            runCatching { prev.callback.onCustomViewHidden() }
                        }
                        fullScreenCustomViewHolder = FullScreenCustomViewHolder(s.id, view, callback)
                        publishUiState()
                    }

                    override fun onHideCustomView() {
                        fullScreenCustomViewHolder = null
                        publishUiState()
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
                        // Block unsolicited background ad popup storms when user is manually browsing.
                        if (!isUserGesture && parent.userOpened && parent.activeActionLabel == null) {
                            synchronized(conLog) {
                                if (conLog.size >= MAX_CONSOLE_LOG) conLog.removeFirst()
                                conLog.addLast(
                                    JSONObject()
                                        .put("level", "warning")
                                        .put("message", "Blocked unsolicited popup window (no user gesture)")
                                        .put("ts", System.currentTimeMillis()),
                                )
                            }
                            return false
                        }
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
                                initScript = parent.userInitScriptSource,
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
                        // Inherit parent route rules & extra headers cleanly.
                        synchronized(parent.routeRules) {
                            synchronized(child.routeRules) {
                                child.routeRules.addAll(parent.routeRules)
                                child.hasRouteRules = child.routeRules.isNotEmpty()
                            }
                        }
                        if (parent.extraHeaders.isNotEmpty()) {
                            child.extraHeaders.putAll(parent.extraHeaders)
                        }
                        val prev = sessions.put(childId, child)
                        if (prev != null && prev !== child) teardownSession(prev)
                        synchronized(parent.openedChildSessionIds) {
                            if (parent.openedChildSessionIds.size >= 16) parent.openedChildSessionIds.removeFirst()
                            parent.openedChildSessionIds.addLast(childId)
                        }
                        scheduleIdleReaper()
                        // Only steal active foreground focus for genuine user gestures or active AI interaction.
                        val shouldFocusChild = isUserGesture || parent.activeActionLabel != null
                        if (shouldFocusChild && parent.isHeaded && activeOverlaySessionId == parent.id) {
                            activeOverlaySessionId = childId
                        }
                        if (shouldFocusChild) {
                            lastActiveSessionId = childId
                        }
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
                        val reqMethod = request.method?.uppercase() ?: "GET"
                        val nowTs = System.currentTimeMillis()
                        if (sess != null) sess.lastNetworkEventMs = nowTs

                        val matchedRule = if (sess != null && sess.hasRouteRules) {
                            synchronized(sess.routeRules) {
                                sess.routeRules.firstOrNull { matchBrowserRouteRule(reqUrl, reqMethod, it) }
                            }
                        } else {
                            null
                        }
                        val reqId = sess?.let { "req_${it.networkReqSeq.incrementAndGet()}" } ?: "req_0"
                        if (matchedRule != null) {
                            val mockedEntry = NetworkLogEntry(
                                id = reqId,
                                url = reqUrl,
                                method = reqMethod,
                                isMainFrame = request.isForMainFrame,
                                ts = nowTs,
                                blocked = matchedRule.abort,
                                mocked = true,
                                routeId = matchedRule.id,
                                hasStatus = true,
                                status = if (matchedRule.abort) 0 else matchedRule.status,
                            )
                            synchronized(netLog) {
                                if (netLog.size >= MAX_NETWORK_LOG) {
                                    val evicted = netLog.removeFirst()
                                    sess?.pendingNetByKey?.remove("${evicted.method}|${evicted.url}", evicted)
                                }
                                netLog.addLast(mockedEntry)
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

                        if (sess != null && sess.offline && !request.url.host.equals(LOCAL_ASSET_DOMAIN, ignoreCase = true)) {
                            val offlineEntry = NetworkLogEntry(
                                id = reqId,
                                url = reqUrl,
                                method = reqMethod,
                                isMainFrame = request.isForMainFrame,
                                ts = nowTs,
                                blocked = true,
                                offlineBlocked = true,
                                hasStatus = true,
                                status = 503,
                            )
                            synchronized(netLog) {
                                if (netLog.size >= MAX_NETWORK_LOG) {
                                    val evicted = netLog.removeFirst()
                                    sess.pendingNetByKey.remove("${evicted.method}|${evicted.url}", evicted)
                                }
                                netLog.addLast(offlineEntry)
                            }
                            return WebResourceResponse("text/plain", "UTF-8", 503, "Offline", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                        }

                        val blocked = if (!request.isForMainFrame && sess != null) {
                            shouldBlockRequest(reqUrl, sess.blockMedia, sess.blockUrls)
                        } else {
                            false
                        }
                        val rawHeaders = request.requestHeaders
                        val safeHeaders: Map<String, String>? = if (!rawHeaders.isNullOrEmpty()) {
                            LinkedHashMap<String, String>(rawHeaders.size).apply {
                                rawHeaders.forEach { (k, v) ->
                                    val lower = k.lowercase()
                                    put(k, if (lower == "authorization" || lower == "cookie") "<redacted>" else v.take(256))
                                }
                            }
                        } else {
                            null
                        }
                        val entry = NetworkLogEntry(
                            id = reqId,
                            url = reqUrl,
                            method = reqMethod,
                            isMainFrame = request.isForMainFrame,
                            ts = nowTs,
                            blocked = blocked,
                            requestHeaders = safeHeaders,
                        )
                        synchronized(netLog) {
                            if (netLog.size >= MAX_NETWORK_LOG) {
                                val evicted = netLog.removeFirst()
                                sess?.pendingNetByKey?.remove("${evicted.method}|${evicted.url}", evicted)
                            }
                            netLog.addLast(entry)
                        }
                        if (!blocked && sess != null) {
                            sess.pendingNetByKey["$reqMethod|$reqUrl"] = entry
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
                        if (s.navigationListener == null) {
                            s.isolatedReplyProxy.set(null)
                            s.pageNavSeq.incrementAndGet()
                        }
                        s.lastError = null
                        s.lastSnapshotTree = null
                        s.snapshotEpoch.incrementAndGet()
                        s.clearActionFingerprints()
                        s.lastNetworkEventMs = System.currentTimeMillis()
                        s.loading = true
                        s.progress = 10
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
                            // When NavigationListener is unavailable, fall back to onPageFinished to release nav waiter.
                            if (s.navigationListener == null) {
                                val waiter = s.activeNav.get()
                                if (waiter != null && waiter.generation == s.navGeneration.get()) {
                                    waiter.dclLatch.countDown()
                                    waiter.latch.countDown()
                                }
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
                                val waiter = s.activeNav.get()
                                if (waiter != null && waiter.generation == s.navGeneration.get()) {
                                    waiter.dclLatch.countDown()
                                    waiter.latch.countDown()
                                }
                                publishUiState()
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
                                s.lastHttpStatus = errorResponse.statusCode
                                val reason = errorResponse.reasonPhrase?.takeIf { it.isNotBlank() } ?: ""
                                s.lastError = "HTTP ${errorResponse.statusCode} $reason (${request.url})".trim()
                                publishUiState()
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
                        if (waiter != null && waiter.generation == s.navGeneration.get()) {
                            waiter.dclLatch.countDown()
                            waiter.latch.countDown()
                        }
                        publishUiState()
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
                    runCatching { pres.dismiss() }
                    runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
                    runCatching { webView.destroy() }
                    runCatching { vDisplay?.release() }
                    synchronized(readerLock) {
                        runCatching { reader?.setOnImageAvailableListener(null, null) }
                        runCatching { reader?.close() }
                        lastHardwareFrame.getAndSet(null)?.let { runCatching { if (!it.isRecycled) it.recycle() } }
                    }
                    vDisplay = null
                    reader = null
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
                supportsIsolatedWorld = createdIsolatedWorld != null,
                supportsBinaryWebMessage = supportsBinaryWebMessage,
                customEventChannel = customEventChannel,
                runtimeGuardKey = runtimeGuardKey,
                isolatedWorld = createdIsolatedWorld,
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
                userInitScriptSource = initScript,
                initScriptApplied = initScriptAppliedFlag,
                initScriptHandler = createdInitScriptHandler,
                runtimeInitScriptHandler = createdRuntimeInitHandler,
                isolatedWorldScriptHandler = createdIsolatedScriptHandler,
                navigationListener = createdNavListener,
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

@androidx.annotation.OptIn(markerClass = [Profile.ExperimentalPreconnect::class])
internal fun HeadlessBrowserEngine.navigateToTarget(
    session: BrowserSession,
    target: OpenTarget,
    headers: Map<String, String>,
    waitMs: Long,
    waitForSelector: String?,
    deadlineMs: Long?,
    waitUntil: String = "interactive",
) {
    requireBackgroundThread("navigateToTarget")
    val resolvedWaitUntil = when (waitUntil.trim().lowercase()) {
        "commit", "domcontentloaded", "load", "interactive" -> waitUntil.trim().lowercase()
        else -> "interactive"
    }
    val gen = session.navGeneration.incrementAndGet()
    val waiter = NavWaiter(gen, CountDownLatch(1), waitUntil = resolvedWaitUntil)
    session.activeNav.getAndSet(waiter)?.let { prev ->
        prev.dclLatch.countDown()
        prev.latch.countDown()
    }
    session.lastError = null
    session.lastHttpStatus = 0
    val targetUrl = when (target) {
        is OpenTarget.Url -> {
            session.localMediaBaseDir = target.localBaseDir
            session.allowLocalMedia = target.allowLocalMedia
            session.currentUrl = target.url
            target.url
        }
        is OpenTarget.InlineHtml -> {
            session.localMediaBaseDir = target.localBaseDir
            session.allowLocalMedia = true
            session.currentUrl = target.baseUrl
            target.baseUrl
        }
    }

    try {
        mainHandler.post {
            if (session.destroyed || session.renderProcessGone) {
                waiter.dclLatch.countDown()
                waiter.latch.countDown()
                return@post
            }
            if (headers.isNotEmpty()) {
                applyProfileCustomHeadersOnMain(session, headers, targetUrl)
            }
            if (target is OpenTarget.Url &&
                (target.url.startsWith("http://", true) || target.url.startsWith("https://", true)) &&
                WebViewFeature.isFeatureSupported(WebViewFeature.PRECONNECT)
            ) {
                session.profile?.let { p -> runCatching { p.preconnect(target.url) } }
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
            if (resolvedWaitUntil == "interactive") {
                val dclReady = waiter.dclLatch.await(loadBudgetMs, TimeUnit.MILLISECONDS)
                if (dclReady && !session.destroyed && !session.renderProcessGone && session.lastError == null) {
                    val quickLoadBudget = remainingBudgetMs(deadlineMs, 250L)
                    val loadedQuickly = if (quickLoadBudget > 0L) {
                        waiter.latch.await(quickLoadBudget, TimeUnit.MILLISECONDS)
                    } else {
                        false
                    }
                    if (!loadedQuickly && !session.destroyed && !session.renderProcessGone) {
                        val settleBudget = remainingBudgetMs(deadlineMs, 450L)
                        if (settleBudget > 40L) {
                            waitSmartSettle(session, maxSettleMs = settleBudget, quietMs = 110L, deadlineMs = deadlineMs)
                        }
                    }
                }
            } else {
                waiter.latch.await(loadBudgetMs, TimeUnit.MILLISECONDS)
            }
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
            callAgentOpAsync(
                session = session,
                op = "wait",
                args = JSONObject()
                    .put("waitForSelector", waitForSelector)
                    .put("timeoutMs", selectorBudget),
                timeoutMs = selectorBudget + 300L,
            )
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
    s.activeActionLabel = null
    cancelIdleFreeze(s)
    denyPendingPermission(s.id)
    if (fullScreenCustomViewHolder?.sessionId == s.id) {
        exitFullScreenVideo()
    }
    val pending = pendingUserRequestHolder
    if (pending != null && pending.info.sessionId == s.id) {
        pendingUserRequestHolder = null
        pending.cancelled.set(true)
        pending.latch.countDown()
    }
    s.cancelPendingNavigation()
    s.pendingNetByKey.clear()
    s.favicon = null
    val releaseOnMain: () -> Unit = {
        clearProfileCustomHeadersOnMain(s)
        runCatching { s.webView.stopLoading() }
        runCatching { s.initScriptHandler?.remove() }
        runCatching { s.runtimeInitScriptHandler?.remove() }
        runCatching { s.isolatedWorldScriptHandler?.remove() }
        s.navigationListener?.let { nl ->
            if (WebViewFeature.isFeatureSupported(WebViewFeature.NAVIGATION_LISTENER)) {
                runCatching { WebViewCompat.removeNavigationListener(s.webView, nl) }
            }
        }
        s.isolatedReplyProxy.set(null)
        if (s.isolatedWorld != null && WebViewFeature.isFeatureSupported(WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD)) {
            runCatching { WebViewCompat.removeWebMessageListener(s.webView, s.isolatedWorld, WEB_MSG_BRIDGE_NAME) }
        } else if (s.supportsWebMessageListener) {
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
