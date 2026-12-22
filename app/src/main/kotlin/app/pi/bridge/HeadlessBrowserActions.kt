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

/** Agent tool command implementations (`open`, `snapshot`, `click`, `fill`, `screenshot`, etc.) for [HeadlessBrowserEngine]. */

@SuppressLint("SetJavaScriptEnabled")
internal fun HeadlessBrowserEngine.openImpl(context: Context, spec: JSONObject): JSONObject {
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
    val stealth = spec.optBoolean("stealth", true)
    val hasIgnoreHttpsErrors = spec.has("ignoreHttpsErrors")
    val ignoreHttpsErrors = spec.optBoolean("ignoreHttpsErrors", false)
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
            if (headers.isNotEmpty()) existing.extraHeaders.putAll(headers)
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
                ignoreHttpsErrors = if (hasIgnoreHttpsErrors) ignoreHttpsErrors else null,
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
            stealth = stealth,
            ignoreHttpsErrors = ignoreHttpsErrors,
        )
        if (headers.isNotEmpty()) created.extraHeaders.putAll(headers)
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

    val meta = withSessionLock(session, actionLabel = "正在读取页面…") {
        readPostActionMeta(session)
    }
    val finalUrl = meta.optString("url").ifEmpty { session.currentUrl }
    val title = meta.optString("title")
    if (finalUrl.isNotEmpty()) {
        session.currentUrl = finalUrl
        session.recordVisitedOrigin(finalUrl)
    }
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
        put("stealth", session.stealth)
        put("ignoreHttpsErrors", session.ignoreHttpsErrors)
        put("offline", session.offline)
        put("darkMode", session.darkMode)
        put("width", session.width)
        put("height", session.height)
        put("url", finalUrl)
        put("title", title.ifEmpty { session.title })
        if (meta.optBoolean("modalActive", false)) put("modalActive", true)
        put("networkCount", synchronized(session.networkLog) { session.networkLog.size })
        session.lastError?.let { put("lastError", it) }
    }
}

internal fun HeadlessBrowserEngine.evalImpl(spec: JSONObject): JSONObject {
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
        if (waitMs > 0L) awaitSessionPause(session, waitMs)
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
 * Produces a compact, token-efficient ARIA + interactive snapshot of the live page (deep DOM,
 * open Shadow DOM + `<slot>`, and same-origin iframes) with automatic topmost modal/dialog
 * scoping, full ARIA state flags, keyword filtering (`query`), and optional diff mode (`diff`).
 */
internal fun HeadlessBrowserEngine.snapshotImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val maxElements = spec.optInt("maxElements", 150).coerceIn(10, 400)
    val maxChars = spec.optInt("maxChars", 4_000).coerceIn(400, 40_000)
    val viewportOnly = spec.optBoolean("viewportOnly", false)
    val scope = normalizeSnapshotScope(spec.optString("scope").takeIf { it.isNotBlank() }, viewportOnly)
    val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    val query = spec.optString("query").trim().takeIf { it.isNotEmpty() }
    val roleFilter = spec.optString("role").trim().takeIf { it.isNotEmpty() }
    val includeOccluded = spec.optBoolean("includeOccluded", false)
    val diff = spec.optBoolean("diff", false)
    val includeText = spec.optBoolean("includeText", !diff)
    val includeJsonElements = spec.optString("format").trim().equals("json", ignoreCase = true)
    return withSessionLock(session, actionLabel = "正在分析页面结构…") {
        val res = runInteractiveSnapshot(
            session = session,
            maxElements = maxElements,
            maxChars = if (includeText) maxChars else 0,
            scope = scope,
            selector = selector,
            query = query,
            drawSomBadges = false,
            includeElementsJson = includeJsonElements,
            roleFilter = roleFilter,
            includeOccluded = includeOccluded,
        )
        val liveUrl = res.optString("url")
        val liveTitle = res.optString("title")
        if (liveUrl.isNotEmpty()) {
            session.currentUrl = liveUrl
            session.recordVisitedOrigin(liveUrl)
        }
        if (liveTitle.isNotEmpty()) session.title = liveTitle
        val currentTree = res.optString("tree", "")
        if (diff) {
            val diffRes = computeBrowserSnapshotDiff(session.lastSnapshotTree, currentTree)
            res.put("diff", diffRes.diffText)
            res.put("changed", diffRes.changed)
            res.put("addedCount", diffRes.addedCount)
            res.put("removedCount", diffRes.removedCount)
            res.remove("tree")
        }
        if (query == null && roleFilter == null) {
            session.lastSnapshotTree = currentTree
        }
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

private fun HeadlessBrowserEngine.readPostActionMeta(session: BrowserSession): JSONObject = parseJson(
    evalJsSync(
        session,
        """
        (() => {
          let modal = false;
          try {
            const cands = document.querySelectorAll('dialog[open],[role="dialog"],[role="alertdialog"],[aria-modal="true"]');
            for (let i = 0; i < cands.length; i++) {
              const el = cands[i];
              const r = el.getBoundingClientRect();
              const cs = getComputedStyle(el);
              if (r.width >= 60 && r.height >= 40 && cs.display !== 'none' && cs.visibility !== 'hidden' && parseFloat(cs.opacity || '1') > 0.05) {
                modal = true;
                break;
              }
            }
          } catch (_) {}
          return JSON.stringify({ url: location.href, title: document.title || '', modalActive: modal });
        })()
        """.trimIndent(),
        3_000L,
    ),
)

/**
 * Playwright-style post-action navigation auto-wait: if a click, form submit, or Enter key
 * triggers a top-level navigation (`session.loading == true`), waits cleanly for page load
 * completion (up to [maxWaitMs]) so the next AI step never races into a half-loaded DOM.
 */
internal fun HeadlessBrowserEngine.awaitPostActionNavigationIfStarted(
    session: BrowserSession,
    beforeNavGen: Long,
    initialWaitMs: Long,
    maxWaitMs: Long = 10_000L,
): Boolean {
    val probeWait = initialWaitMs.coerceIn(0L, 120L)
    if (probeWait > 0L) awaitSessionPause(session, probeWait)
    val started = session.loading || session.navGeneration.get() > beforeNavGen
    if (!started) {
        val remInitial = (initialWaitMs - probeWait).coerceAtLeast(0L)
        if (remInitial > 0L) awaitSessionPause(session, remInitial)
        return false
    }
    val deadline = System.currentTimeMillis() + maxWaitMs
    while (session.loading && System.currentTimeMillis() < deadline && !session.destroyed && !session.renderProcessGone) {
        val pause = (deadline - System.currentTimeMillis()).coerceIn(0L, 120L)
        if (pause > 0L && !awaitSessionPause(session, pause)) break
    }
    val settleMs = (initialWaitMs - probeWait).coerceIn(0L, 400L)
    if (settleMs > 0L) awaitSessionPause(session, settleMs)
    return true
}

internal fun HeadlessBrowserEngine.attachPostActionFeedback(
    session: BrowserSession,
    res: JSONObject,
    beforeUrl: String,
    beforeTitle: String,
    beforeDialogCount: Int,
    succeeded: Boolean,
    beforeChildCount: Int = -1,
    beforeDownloadCount: Int = -1,
): JSONObject {
    val meta = readPostActionMeta(session)
    val finalUrl = meta.optString("url").takeIf { it.isNotEmpty() } ?: session.currentUrl
    val finalTitle = meta.optString("title").takeIf { it.isNotEmpty() } ?: session.title
    if (finalUrl.isNotEmpty()) {
        session.currentUrl = finalUrl
        session.recordVisitedOrigin(finalUrl)
    }
    if (finalTitle.isNotEmpty()) session.title = finalTitle
    session.touch()
    publishUiState()
    if (!succeeded) res.put("ok", false)
    res.put("sessionId", session.id)
    res.put("url", finalUrl)
    res.put("title", finalTitle)
    if (beforeUrl.isNotEmpty() && finalUrl != beforeUrl) res.put("urlChanged", true)
    if (beforeTitle.isNotEmpty() && finalTitle != beforeTitle) res.put("titleChanged", true)
    if (meta.optBoolean("modalActive", false)) res.put("modalActive", true)
    val newDialogs = synchronized(session.dialogLog) {
        val list = session.dialogLog.toList()
        if (list.size > beforeDialogCount) JSONArray(list.subList(beforeDialogCount, list.size)) else null
    }
    if (newDialogs != null && newDialogs.length() > 0) res.put("newDialogs", newDialogs)
    if (beforeChildCount >= 0) {
        val openedChild = synchronized(session.openedChildSessionIds) {
            val list = session.openedChildSessionIds.toList()
            if (list.size > beforeChildCount) list.last() else null
        }
        if (openedChild != null) {
            res.put("openedTabId", openedChild)
            sessions[openedChild]?.let { child ->
                if (child.currentUrl.isNotEmpty()) res.put("openedTabUrl", child.currentUrl)
            }
        }
    }
    if (beforeDownloadCount >= 0) {
        val newDownloads = synchronized(session.downloads) {
            val list = session.downloads.toList()
            if (list.size > beforeDownloadCount) {
                val arr = JSONArray()
                for (rec in list.subList(beforeDownloadCount, list.size)) arr.put(rec.toJson())
                arr
            } else {
                null
            }
        }
        if (newDownloads != null && newDownloads.length() > 0) res.put("newDownloads", newDownloads)
    }
    return res
}

internal fun HeadlessBrowserEngine.clickImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val ref = normalizeBrowserRef(spec.optString("ref"))
    val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    val hasCoords = spec.has("x") && spec.has("y")
    if (ref == null && selector == null && !hasCoords) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "click 需要提供 ref、selector 或 (x, y) 坐标。"))
    }
    val waitMs = spec.optLong("waitMs", 220L).coerceIn(0L, 30_000L)
    val explicitNativeTouch = spec.has("nativeTouch")
    val doubleClick = spec.optBoolean("doubleClick", false)
    val force = spec.optBoolean("force", false)
    val wantNativeTouch = spec.optBoolean("nativeTouch", !force && !doubleClick)
    val canAttemptNative = wantNativeTouch && (session.isHeaded || (session.hardware && session.presentation != null))
    val coordSpace = spec.optString("coordSpace").trim().takeIf { it.isNotEmpty() }

    return withSessionLock(session, actionLabel = "正在点击页面元素…") {
        val beforeUrl = session.currentUrl
        val beforeTitle = session.title
        val beforeNavGen = session.navGeneration.get()
        val beforeDialogs = synchronized(session.dialogLog) { session.dialogLog.size }
        val beforeChildren = synchronized(session.openedChildSessionIds) { session.openedChildSessionIds.size }
        val beforeDownloads = synchronized(session.downloads) { session.downloads.size }
        fun hasSideEffect(): Boolean =
            session.loading ||
                session.navGeneration.get() > beforeNavGen ||
                synchronized(session.dialogLog) { session.dialogLog.size > beforeDialogs } ||
                synchronized(session.openedChildSessionIds) { session.openedChildSessionIds.size > beforeChildren } ||
                synchronized(session.downloads) { session.downloads.size > beforeDownloads }

        val res: JSONObject = if (ref != null || selector != null) {
            fun buildRefClickScript(allowNative: Boolean, waitStable: Boolean): String {
                val rectBlock = if (waitStable) {
                    """
                    const rect = typeof elWin.requestAnimationFrame === 'function'
                      ? await new Promise((resolve) => {
                          const deadline = performance.now() + 240;
                          let prev = el.getBoundingClientRect();
                          const step = () => {
                            const cur = el.getBoundingClientRect();
                            const ok = Math.abs(cur.left - prev.left) <= 1 && Math.abs(cur.top - prev.top) <= 1 &&
                              Math.abs(cur.width - prev.width) <= 1 && Math.abs(cur.height - prev.height) <= 1;
                            prev = cur;
                            if (ok || performance.now() >= deadline) resolve(cur);
                            else elWin.requestAnimationFrame(step);
                          };
                          elWin.requestAnimationFrame(step);
                        })
                      : el.getBoundingClientRect();
                    """.trimIndent()
                } else {
                    "const rect = el.getBoundingClientRect();"
                }
                return """
                    (${if (waitStable) "async " else ""}() => {
                      ${buildTargetResolveJs(ref, selector)}
                      if (!el) return JSON.stringify({ clicked: false, reason: __resolveReason, hint: __resolveHint });
                      const elDoc = el.ownerDocument || document;
                      const elWin = elDoc.defaultView || window;
                      const forceClick = ${if (force) "true" else "false"};
                      const isDisabled = Boolean(el.disabled) || el.getAttribute('aria-disabled') === 'true';
                      if (isDisabled && !forceClick) {
                        return JSON.stringify({
                          clicked: false,
                          reason: 'element_disabled',
                          tagName: el.tagName || '',
                          hint: 'Target element is disabled. Fill required fields or enable it first, or pass force=true.'
                        });
                      }
                      if (typeof el.scrollIntoView === 'function') {
                        el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
                      }
                      $rectBlock
                      const cs = elWin.getComputedStyle(el);
                      if ((!rect || rect.width < 1 || rect.height < 1 || cs.display === 'none' || cs.visibility === 'hidden') && !forceClick) {
                        return JSON.stringify({
                          clicked: false,
                          reason: 'element_hidden_or_zero_size',
                          tagName: el.tagName || '',
                          hint: 'Target element is hidden or has zero size. Call snapshot() to inspect visible controls.'
                        });
                      }
                      const samplePoints = [
                        [rect.left + rect.width * 0.5, rect.top + rect.height * 0.5],
                        [rect.left + rect.width * 0.25, rect.top + rect.height * 0.5],
                        [rect.left + rect.width * 0.75, rect.top + rect.height * 0.5],
                        [rect.left + rect.width * 0.5, rect.top + rect.height * 0.25],
                        [rect.left + rect.width * 0.5, rect.top + rect.height * 0.75]
                      ];
                      const relatesTo = (hit, target) => {
                        if (!hit) return false;
                        if (hit === target) return true;
                        if (target.contains && target.contains(hit)) return true;
                        if (hit.contains && hit.contains(target)) return true;
                        const lbl = hit.closest ? hit.closest('label') : null;
                        if (lbl && lbl.control === target) return true;
                        return false;
                      };
                      let hitX = samplePoints[0][0];
                      let hitY = samplePoints[0][1];
                      let unobstructed = forceClick;
                      let topBlocker = null;
                      if (!forceClick && typeof elDoc.elementFromPoint === 'function') {
                        for (let i = 0; i < samplePoints.length; i++) {
                          const px = samplePoints[i][0];
                          const py = samplePoints[i][1];
                          if (px < 0 || py < 0 || px > (elWin.innerWidth || 1280) || py > (elWin.innerHeight || 800)) continue;
                          let hit = elDoc.elementFromPoint(px, py);
                          while (hit && hit.shadowRoot && hit.shadowRoot.elementFromPoint) {
                            const inner = hit.shadowRoot.elementFromPoint(px, py);
                            if (!inner || inner === hit) break;
                            hit = inner;
                          }
                          if (relatesTo(hit, el)) {
                            hitX = px;
                            hitY = py;
                            unobstructed = true;
                            break;
                          }
                          if (!topBlocker && hit) topBlocker = hit;
                        }
                      } else {
                        unobstructed = true;
                      }
                      if (!unobstructed && topBlocker) {
                        const bTag = (topBlocker.tagName || '').toLowerCase();
                        const bId = topBlocker.id ? ('#' + topBlocker.id) : '';
                        const bCls = typeof topBlocker.className === 'string' && topBlocker.className.trim()
                          ? ('.' + topBlocker.className.trim().split(/\s+/).slice(0, 2).join('.'))
                          : '';
                        const bTxt = (topBlocker.innerText || topBlocker.getAttribute?.('aria-label') || '').replace(/\s+/g, ' ').trim().slice(0, 60);
                        return JSON.stringify({
                          clicked: false,
                          reason: 'element_occluded',
                          occludedBy: '<' + bTag + bId + bCls + '>' + (bTxt ? (' "' + bTxt + '"') : ''),
                          tagName: el.tagName || '',
                          hint: 'Target is covered by another element (modal, cookie banner, dropdown, or sticky header). Call snapshot() to interact with the topmost overlay first, or pass force=true.'
                        });
                      }
                      const topCx = __ox + hitX;
                      const topCy = __oy + hitY;
                      const vw = window.innerWidth || document.documentElement.clientWidth || 1280;
                      const vh = window.innerHeight || document.documentElement.clientHeight || 800;
                      const vvp = window.visualViewport;
                      if (${if (allowNative) "true" else "false"}) {
                        window.__piNativeTapHit = false;
                        const __onHit = () => { window.__piNativeTapHit = true; };
                        const __evts = ['pointerdown', 'mousedown', 'touchstart', 'click'];
                        for (const ev of __evts) {
                          elWin.addEventListener(ev, __onHit, { capture: true, once: true });
                          if (elWin !== window) window.addEventListener(ev, __onHit, { capture: true, once: true });
                        }
                        setTimeout(() => {
                          for (const ev of __evts) {
                            elWin.removeEventListener(ev, __onHit, true);
                            if (elWin !== window) window.removeEventListener(ev, __onHit, true);
                          }
                        }, 500);
                        return JSON.stringify({
                          needNativeTouch: true,
                          topX: topCx,
                          topY: topCy,
                          vw,
                          vh,
                          vpOffsetX: vvp ? (vvp.offsetLeft || 0) : 0,
                          vpOffsetY: vvp ? (vvp.offsetTop || 0) : 0,
                          vpScale: vvp ? (vvp.scale || 1) : 1,
                          rebound: __rebound,
                          tagName: el.tagName || '',
                          frame: __frame || '',
                          text: (el.innerText || el.value || el.getAttribute?.('aria-label') || '').replace(/\s+/g, ' ').trim().slice(0, 120)
                        });
                      }
                      const PtrEvt = elWin.PointerEvent || elWin.MouseEvent || MouseEvent;
                      const MouseEvt = elWin.MouseEvent || MouseEvent;
                      const fireSingle = (detailCount) => {
                        const baseInit = { bubbles: true, cancelable: true, composed: true, view: elWin, clientX: hitX, clientY: hitY, button: 0, buttons: 1, detail: detailCount };
                        el.dispatchEvent(new PtrEvt('pointerover', { ...baseInit, pointerId: 1, pointerType: 'mouse' }));
                        el.dispatchEvent(new MouseEvt('mouseover', baseInit));
                        el.dispatchEvent(new PtrEvt('pointerenter', { ...baseInit, bubbles: false, pointerId: 1, pointerType: 'mouse' }));
                        el.dispatchEvent(new MouseEvt('mouseenter', { ...baseInit, bubbles: false }));
                        el.dispatchEvent(new MouseEvt('mousemove', baseInit));
                        el.dispatchEvent(new PtrEvt('pointerdown', { ...baseInit, pointerId: 1, pointerType: 'mouse' }));
                        el.dispatchEvent(new MouseEvt('mousedown', baseInit));
                        if (typeof el.focus === 'function') {
                          try { el.focus({ preventScroll: true }); } catch (_) { el.focus(); }
                        }
                        el.dispatchEvent(new PtrEvt('pointerup', { ...baseInit, buttons: 0, pointerId: 1, pointerType: 'mouse' }));
                        el.dispatchEvent(new MouseEvt('mouseup', { ...baseInit, buttons: 0 }));
                        if (detailCount === 1 && typeof el.click === 'function') {
                          el.click();
                        } else {
                          el.dispatchEvent(new MouseEvt('click', { ...baseInit, buttons: 0 }));
                        }
                      };
                      fireSingle(1);
                      if (${if (doubleClick) "true" else "false"}) {
                        fireSingle(2);
                        el.dispatchEvent(new MouseEvt('dblclick', { bubbles: true, cancelable: true, composed: true, view: elWin, clientX: hitX, clientY: hitY, button: 0, detail: 2 }));
                      }
                      return JSON.stringify({
                        clicked: true,
                        doubleClick: ${if (doubleClick) "true" else "false"},
                        rebound: __rebound,
                        tagName: el.tagName || '',
                        frame: __frame || '',
                        text: (el.innerText || el.value || el.getAttribute?.('aria-label') || '').replace(/\s+/g, ' ').trim().slice(0, 120)
                      });
                    })()
                """.trimIndent()
            }

            val runAsyncStable = !force && session.supportsWebMessageListener
            val firstScript = buildRefClickScript(allowNative = canAttemptNative, waitStable = runAsyncStable)
            val raw = parseJson(
                if (runAsyncStable) evalJsAsyncAware(session, firstScript, 6_000L)
                else evalJsSync(session, firstScript, 5_000L),
            )
            if (raw.optBoolean("needNativeTouch", false)) {
                val vw = raw.optDouble("vw", session.width.toDouble()).coerceAtLeast(1.0)
                val vh = raw.optDouble("vh", session.height.toDouble()).coerceAtLeast(1.0)
                val offX = raw.optDouble("vpOffsetX", 0.0)
                val offY = raw.optDouble("vpOffsetY", 0.0)
                val vpScale = raw.optDouble("vpScale", 1.0)
                dispatchNativeWebViewTap(session, raw.optDouble("topX", 0.0), raw.optDouble("topY", 0.0), vw, vh, offX, offY, vpScale)
                if (doubleClick) {
                    if (!awaitSessionPause(session, 60L)) return@withSessionLock raw
                    dispatchNativeWebViewTap(session, raw.optDouble("topX", 0.0), raw.optDouble("topY", 0.0), vw, vh, offX, offY, vpScale)
                }
                val delivered = if (explicitNativeTouch) {
                    true
                } else {
                    awaitSessionPause(session, 45L)
                    hasSideEffect() || evalJsSync(session, "Boolean(window.__piNativeTapHit)", 1_500L) == "true"
                }
                if (delivered) {
                    raw.remove("needNativeTouch")
                    raw.remove("vpOffsetX"); raw.remove("vpOffsetY"); raw.remove("vpScale")
                    raw.put("clicked", true).put("nativeTouch", true)
                } else {
                    parseJson(evalJsSync(session, buildRefClickScript(allowNative = false, waitStable = false), 5_000L))
                }
            } else {
                raw
            }
        } else {
            val rawX = spec.optDouble("x", 0.0)
            val rawY = spec.optDouble("y", 0.0)
            val vpMeta = parseJson(
                evalJsSync(
                    session,
                    "(() => { const vvp = window.visualViewport; return JSON.stringify({ vw: window.innerWidth || document.documentElement.clientWidth || ${session.width}, vh: window.innerHeight || document.documentElement.clientHeight || ${session.height}, offX: vvp ? (vvp.offsetLeft || 0) : 0, offY: vvp ? (vvp.offsetTop || 0) : 0, scale: vvp ? (vvp.scale || 1) : 1 }); })()",
                    2_000L,
                ),
            )
            val liveVw = vpMeta.optInt("vw", session.lastViewportWidth.takeIf { it > 0 } ?: session.width)
            val liveVh = vpMeta.optInt("vh", session.lastViewportHeight.takeIf { it > 0 } ?: session.height)
            val offX = vpMeta.optDouble("offX", 0.0)
            val offY = vpMeta.optDouble("offY", 0.0)
            val vpScale = vpMeta.optDouble("scale", 1.0)
            val (vx, vy) = mapBrowserClickCoords(
                x = rawX,
                y = rawY,
                coordSpace = coordSpace,
                lastImageWidth = session.lastScreenshotWidth,
                lastImageHeight = session.lastScreenshotHeight,
                viewportWidth = liveVw,
                viewportHeight = liveVh,
            )
            var nativeCoordRes: JSONObject? = null
            if (canAttemptNative) {
                val probe = if (explicitNativeTouch) {
                    JSONObject()
                } else {
                    parseJson(
                        evalJsSync(
                            session,
                            "(() => { window.__piNativeTapHit = false; const onH = () => { window.__piNativeTapHit = true; }; const evs = ['pointerdown','mousedown','touchstart','click']; for (const e of evs) window.addEventListener(e, onH, { capture: true, once: true }); setTimeout(() => { for (const e of evs) window.removeEventListener(e, onH, true); }, 500); const el = document.elementFromPoint ? document.elementFromPoint($vx, $vy) : null; return JSON.stringify({ isIframe: Boolean(el && (el.tagName === 'IFRAME' || el.tagName === 'FRAME')), tagName: el ? (el.tagName || '') : '', text: el ? (el.innerText || el.value || el.getAttribute?.('aria-label') || '').replace(/\\s+/g, ' ').trim().slice(0, 120) : '' }); })()",
                            2_000L,
                        ),
                    )
                }
                dispatchNativeWebViewTap(session, vx, vy, liveVw.toDouble(), liveVh.toDouble(), offX, offY, vpScale)
                if (doubleClick) {
                    awaitSessionPause(session, 60L)
                    dispatchNativeWebViewTap(session, vx, vy, liveVw.toDouble(), liveVh.toDouble(), offX, offY, vpScale)
                }
                val delivered = explicitNativeTouch ||
                    probe.optBoolean("isIframe", false) ||
                    run {
                        awaitSessionPause(session, 45L)
                        hasSideEffect() || evalJsSync(session, "Boolean(window.__piNativeTapHit)", 1_500L) == "true"
                    }
                if (delivered) {
                    nativeCoordRes = JSONObject()
                        .put("clicked", true)
                        .put("nativeTouch", true)
                        .put("x", Math.round(vx))
                        .put("y", Math.round(vy))
                        .apply {
                            val tag = probe.optString("tagName")
                            if (tag.isNotEmpty()) put("tagName", tag)
                            val txt = probe.optString("text")
                            if (txt.isNotEmpty()) put("text", txt)
                        }
                }
            }
            if (nativeCoordRes != null) {
                nativeCoordRes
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
                      const PtrEvt = win.PointerEvent || win.MouseEvent || MouseEvent;
                      const MouseEvt = win.MouseEvent || MouseEvent;
                      const init = { bubbles: true, cancelable: true, composed: true, view: win, clientX: lx, clientY: ly, button: 0, buttons: 1, detail: 1 };
                      el.dispatchEvent(new PtrEvt('pointerover', { ...init, pointerId: 1, pointerType: 'mouse' }));
                      el.dispatchEvent(new MouseEvt('mouseover', init));
                      el.dispatchEvent(new PtrEvt('pointerdown', { ...init, pointerId: 1, pointerType: 'mouse' }));
                      el.dispatchEvent(new MouseEvt('mousedown', init));
                      if (typeof el.focus === 'function') {
                        try { el.focus({ preventScroll: true }); } catch (_) { el.focus(); }
                      }
                      el.dispatchEvent(new PtrEvt('pointerup', { ...init, buttons: 0, pointerId: 1, pointerType: 'mouse' }));
                      el.dispatchEvent(new MouseEvt('mouseup', { ...init, buttons: 0 }));
                      if (typeof el.click === 'function') {
                        el.click();
                      } else {
                        el.dispatchEvent(new MouseEvt('click', { ...init, buttons: 0 }));
                      }
                      if (${if (doubleClick) "true" else "false"}) {
                        el.dispatchEvent(new MouseEvt('dblclick', { ...init, buttons: 0, detail: 2 }));
                      }
                      return JSON.stringify({
                        clicked: true,
                        tagName: el.tagName || '',
                        frame: frameLabel,
                        x: Math.round($vx),
                        y: Math.round($vy),
                        text: (el.innerText || el.value || el.getAttribute?.('aria-label') || '').replace(/\s+/g, ' ').trim().slice(0, 120)
                      });
                    })()
                """.trimIndent()
                val raw = parseJson(evalJsSync(session, pointScript, 5_000L))
                if (raw.optBoolean("needNativeTouch", false)) {
                    dispatchNativeWebViewTap(session, vx, vy, liveVw.toDouble(), liveVh.toDouble(), offX, offY, vpScale)
                    raw.remove("needNativeTouch")
                    raw.put("clicked", true).put("nativeTouch", true).put("x", Math.round(vx)).put("y", Math.round(vy))
                } else {
                    raw
                }
            }
        }
        val clickedOk = res.optBoolean("clicked", false)
        if (clickedOk) {
            val waitedNav = awaitPostActionNavigationIfStarted(session, beforeNavGen, waitMs)
            if (waitedNav) res.put("waitedForNavigation", true)
        } else if (waitMs > 0L) {
            awaitSessionPause(session, waitMs)
        }
        waitRafSettle(session)
        attachPostActionFeedback(
            session = session,
            res = res,
            beforeUrl = beforeUrl,
            beforeTitle = beforeTitle,
            beforeDialogCount = beforeDialogs,
            succeeded = clickedOk,
            beforeChildCount = beforeChildren,
            beforeDownloadCount = beforeDownloads,
        )
    }
}

/**
 * Dispatches realistic hover pointer/mouse events (`pointerover`/`pointerenter`/`mouseover`/
 * `mouseenter`/`mousemove`) on a target element to reveal dropdown menus, tooltips, or
 * hover-only action buttons.
 */
internal fun HeadlessBrowserEngine.hoverImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val ref = normalizeBrowserRef(spec.optString("ref"))
    val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    if (ref == null && selector == null) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "hover 需要提供 ref 或 selector 参数。"))
    }
    val waitMs = spec.optLong("waitMs", 180L).coerceIn(0L, 15_000L)
    val script = """
        (() => {
          ${buildTargetResolveJs(ref, selector)}
          if (!el) return JSON.stringify({ hovered: false, reason: __resolveReason, hint: __resolveHint });
          if (typeof el.scrollIntoView === 'function') el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
          const elWin = (el.ownerDocument && el.ownerDocument.defaultView) || window;
          const r = el.getBoundingClientRect();
          const cx = r.left + r.width * 0.5;
          const cy = r.top + r.height * 0.5;
          const PtrEvt = elWin.PointerEvent || elWin.MouseEvent || MouseEvent;
          const MouseEvt = elWin.MouseEvent || MouseEvent;
          const init = { bubbles: true, cancelable: true, composed: true, view: elWin, clientX: cx, clientY: cy };
          el.dispatchEvent(new PtrEvt('pointerover', { ...init, pointerId: 1, pointerType: 'mouse' }));
          el.dispatchEvent(new MouseEvt('mouseover', init));
          el.dispatchEvent(new PtrEvt('pointerenter', { ...init, bubbles: false, pointerId: 1, pointerType: 'mouse' }));
          el.dispatchEvent(new MouseEvt('mouseenter', { ...init, bubbles: false }));
          el.dispatchEvent(new MouseEvt('mousemove', init));
          return JSON.stringify({
            hovered: true,
            rebound: __rebound,
            tagName: el.tagName || '',
            frame: __frame || '',
            text: (el.innerText || el.getAttribute?.('aria-label') || '').replace(/\s+/g, ' ').trim().slice(0, 120)
          });
        })()
    """.trimIndent()
    return withSessionLock(session, actionLabel = "正在悬停元素…") {
        val beforeUrl = session.currentUrl
        val beforeTitle = session.title
        val beforeDialogs = synchronized(session.dialogLog) { session.dialogLog.size }
        val res = parseJson(evalJsSync(session, script, 5_000L))
        if (waitMs > 0L) awaitSessionPause(session, waitMs)
        waitRafSettle(session)
        attachPostActionFeedback(session, res, beforeUrl, beforeTitle, beforeDialogs, res.optBoolean("hovered", false))
    }
}

/**
 * Idempotent checkbox / switch / radio setter (`check` or `uncheck`): inspects live state first
 * and only clicks if the current state differs from [wantChecked], preventing accidental
 * double-toggles.
 */
internal fun HeadlessBrowserEngine.checkUncheckImpl(spec: JSONObject, wantChecked: Boolean): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val ref = normalizeBrowserRef(spec.optString("ref"))
    val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    if (ref == null && selector == null) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "${if (wantChecked) "check" else "uncheck"} 需要提供 ref 或 selector 参数。"))
    }
    val waitMs = spec.optLong("waitMs", 150L).coerceIn(0L, 15_000L)
    val wantJs = if (wantChecked) "true" else "false"
    val script = """
        (() => {
          ${buildTargetResolveJs(ref, selector)}
          if (!el) return JSON.stringify({ ok: false, reason: __resolveReason, hint: __resolveHint });
          if (Boolean(el.disabled) || el.getAttribute('aria-disabled') === 'true') {
            return JSON.stringify({ ok: false, reason: 'element_disabled', tagName: el.tagName || '' });
          }
          const tag = (el.tagName || '').toLowerCase();
          const inputType = (el.type || '').toLowerCase();
          const role = (el.getAttribute('role') || '').toLowerCase();
          const readState = () => {
            if (tag === 'input' && (inputType === 'checkbox' || inputType === 'radio')) return Boolean(el.checked);
            if (role === 'checkbox' || role === 'switch' || role === 'radio' || el.hasAttribute('aria-checked')) {
              return el.getAttribute('aria-checked') === 'true';
            }
            return null;
          };
          const before = readState();
          if (before === null) {
            return JSON.stringify({ ok: false, reason: 'not_checkable', tagName: el.tagName || '', role });
          }
          const want = $wantJs;
          if (before === want) {
            return JSON.stringify({ ok: true, checked: before, changed: false, rebound: __rebound, frame: __frame || '' });
          }
          if (typeof el.scrollIntoView === 'function') el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
          const elWin = (el.ownerDocument && el.ownerDocument.defaultView) || window;
          const Evt = elWin.Event || Event;
          if (typeof el.click === 'function') el.click();
          let after = readState();
          if (after !== want && tag === 'input' && (inputType === 'checkbox' || inputType === 'radio')) {
            const InputCtor = elWin.HTMLInputElement || HTMLInputElement;
            const setter = Object.getOwnPropertyDescriptor(InputCtor.prototype, 'checked')?.set;
            if (setter) setter.call(el, want); else el.checked = want;
            el.dispatchEvent(new Evt('input', { bubbles: true }));
            el.dispatchEvent(new Evt('change', { bubbles: true }));
            after = readState();
          }
          return JSON.stringify({ ok: after === want, checked: after, changed: before !== after, rebound: __rebound, frame: __frame || '' });
        })()
    """.trimIndent()
    return withSessionLock(session, actionLabel = if (wantChecked) "正在勾选选项…" else "正在取消勾选…") {
        val beforeUrl = session.currentUrl
        val beforeTitle = session.title
        val beforeDialogs = synchronized(session.dialogLog) { session.dialogLog.size }
        val res = parseJson(evalJsSync(session, script, 5_000L))
        if (waitMs > 0L) awaitSessionPause(session, waitMs)
        waitRafSettle(session)
        attachPostActionFeedback(session, res, beforeUrl, beforeTitle, beforeDialogs, res.optBoolean("ok", false))
    }
}

internal fun HeadlessBrowserEngine.typeImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val ref = normalizeBrowserRef(spec.optString("ref"))
    val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    if (ref == null && selector == null) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "type 需要提供 ref 或 selector 参数。"))
    }
    val text = spec.optString("text", "")
    val clear = spec.optBoolean("clear", true)
    val submit = spec.optBoolean("submit", false)
    val slowly = spec.optBoolean("slowly", false)
    val waitMs = spec.optLong("waitMs", 150L).coerceIn(0L, 30_000L)
    val canAttemptNativeIme = text.isNotEmpty() && (session.isHeaded || (session.hardware && session.presentation != null))
    val useAsyncType = slowly || (canAttemptNativeIme && session.supportsWebMessageListener)
    val qText = JSONObject.quote(text)
    val script = """
        (${if (useAsyncType) "async " else ""}() => {
          ${buildTargetResolveJs(ref, selector)}
          if (!el) return JSON.stringify({ typed: false, reason: __resolveReason, hint: __resolveHint });
          if (Boolean(el.disabled) || el.getAttribute('aria-disabled') === 'true') {
            return JSON.stringify({ typed: false, reason: 'element_disabled', tagName: el.tagName || '' });
          }
          if (Boolean(el.readOnly) || el.getAttribute('aria-readonly') === 'true') {
            return JSON.stringify({ typed: false, reason: 'element_readonly', tagName: el.tagName || '' });
          }
          if (typeof el.scrollIntoView === 'function') el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
          const elDoc = el.ownerDocument || document;
          const elWin = elDoc.defaultView || window;
          const MouseEvt = elWin.MouseEvent || MouseEvent;
          const r = el.getBoundingClientRect();
          const cx = r.left + r.width * 0.5;
          const cy = r.top + r.height * 0.5;
          el.dispatchEvent(new MouseEvt('mousedown', { bubbles: true, cancelable: true, view: elWin, clientX: cx, clientY: cy }));
          if (typeof el.focus === 'function') {
            try { el.focus({ preventScroll: true }); } catch (_) { el.focus(); }
          }
          el.dispatchEvent(new MouseEvt('mouseup', { bubbles: true, cancelable: true, view: elWin, clientX: cx, clientY: cy }));
          const Evt = elWin.Event || Event;
          const InputEvt = elWin.InputEvent || Evt;
          const KbdEvt = elWin.KeyboardEvent || KeyboardEvent;
          const isPassword = (el.type || '').toLowerCase() === 'password';
          const wantClear = ${if (clear) "true" else "false"};
          const wantSlowly = ${if (slowly) "true" else "false"};
          const textStr = $qText;
          let actualVal = '';

          const setNativeValue = (node, val) => {
            const TextAreaCtor = elWin.HTMLTextAreaElement || HTMLTextAreaElement;
            const InputCtor = elWin.HTMLInputElement || HTMLInputElement;
            const proto = node instanceof TextAreaCtor
              ? TextAreaCtor.prototype
              : (node instanceof InputCtor ? InputCtor.prototype : null);
            const setter = proto ? Object.getOwnPropertyDescriptor(proto, 'value')?.set : null;
            if (setter) setter.call(node, val);
            else if ('value' in node) node.value = val;
          };

          if (el.isContentEditable) {
            const sel = elWin.getSelection ? elWin.getSelection() : null;
            if (sel && elDoc.createRange) {
              const range = elDoc.createRange();
              range.selectNodeContents(el);
              if (!wantClear) range.collapse(false);
              sel.removeAllRanges();
              sel.addRange(range);
            }
            if (wantClear) {
              try { el.dispatchEvent(new InputEvt('beforeinput', { bubbles: true, cancelable: true, composed: true, inputType: 'deleteContentBackward' })); } catch (_) {}
              try { elDoc.execCommand('delete', false); } catch (_) {}
            }
            if (wantSlowly && textStr.length > 0 && textStr.length <= 200) {
              for (let i = 0; i < textStr.length; i++) {
                const ch = textStr[i];
                el.dispatchEvent(new KbdEvt('keydown', { key: ch, bubbles: true, cancelable: true, composed: true }));
                try { el.dispatchEvent(new InputEvt('beforeinput', { bubbles: true, cancelable: true, composed: true, inputType: 'insertText', data: ch })); } catch (_) {}
                let ok = false;
                try { ok = Boolean(elDoc.execCommand('insertText', false, ch)); } catch (_) {}
                if (!ok) {
                  el.dispatchEvent(new InputEvt('input', { bubbles: true, composed: true, inputType: 'insertText', data: ch }));
                }
                el.dispatchEvent(new KbdEvt('keyup', { key: ch, bubbles: true, cancelable: true, composed: true }));
                await new Promise(res => setTimeout(res, 15));
              }
            } else if (textStr.length > 0) {
              let inserted = false;
              try { el.dispatchEvent(new InputEvt('beforeinput', { bubbles: true, cancelable: true, composed: true, inputType: 'insertText', data: textStr })); } catch (_) {}
              try { inserted = Boolean(elDoc.execCommand('insertText', false, textStr)); } catch (_) {}
              if (!inserted) {
                // Modern Lexical/Slate/ProseMirror editors listen to beforeinput/input without destructive textContent wipes.
                if (sel && sel.rangeCount > 0) {
                  try {
                    const rng = sel.getRangeAt(0);
                    rng.deleteContents();
                    const tn = elDoc.createTextNode(textStr);
                    rng.insertNode(tn);
                    rng.setStartAfter(tn);
                    rng.collapse(true);
                    sel.removeAllRanges();
                    sel.addRange(rng);
                    inserted = true;
                  } catch (_) {}
                }
                if (!inserted) el.textContent = wantClear ? textStr : ((el.innerText || el.textContent || '') + textStr);
                el.dispatchEvent(new InputEvt('input', { bubbles: true, composed: true, inputType: 'insertText', data: textStr }));
              }
            }
            ${if (useAsyncType) "if (textStr.length > 0) await new Promise(res => (elWin.requestAnimationFrame || setTimeout)(res, 16));" else ""}
            actualVal = (el.innerText || el.textContent || '');
            const __norm = (s) => String(s || '').replace(/[\u200B\uFEFF]/g, '').replace(/\s+/g, ' ').trim();
            const __wantNorm = __norm(textStr);
            if (${if (canAttemptNativeIme) "true" else "false"} && __wantNorm.length > 0 && !__norm(actualVal).includes(__wantNorm)) {
              const rr = el.getBoundingClientRect();
              const vvp = window.visualViewport;
              return JSON.stringify({
                needNativeIme: true,
                topX: __ox + rr.left + rr.width * 0.5,
                topY: __oy + rr.top + rr.height * 0.5,
                vw: window.innerWidth || document.documentElement.clientWidth || 1280,
                vh: window.innerHeight || document.documentElement.clientHeight || 800,
                vpOffsetX: vvp ? (vvp.offsetLeft || 0) : 0,
                vpOffsetY: vvp ? (vvp.offsetTop || 0) : 0,
                vpScale: vvp ? (vvp.scale || 1) : 1,
                rebound: __rebound,
                frame: __frame || '',
                isPassword
              });
            }
          } else if (wantSlowly && textStr.length > 0 && textStr.length <= 200) {
            if (wantClear) {
              setNativeValue(el, '');
              el.dispatchEvent(new InputEvt('input', { bubbles: true, composed: true, inputType: 'deleteContentBackward' }));
            }
            let cur = String(el.value || '');
            for (let i = 0; i < textStr.length; i++) {
              const ch = textStr[i];
              const upper = ch.toUpperCase();
              const kInit = { key: ch, keyCode: upper.charCodeAt(0), which: upper.charCodeAt(0), bubbles: true, cancelable: true, composed: true };
              el.dispatchEvent(new KbdEvt('keydown', kInit));
              try { el.dispatchEvent(new InputEvt('beforeinput', { bubbles: true, cancelable: true, composed: true, inputType: 'insertText', data: ch })); } catch (_) {}
              cur += ch;
              setNativeValue(el, cur);
              try { el.dispatchEvent(new InputEvt('input', { bubbles: true, composed: true, inputType: 'insertText', data: ch })); } catch (_) { el.dispatchEvent(new Evt('input', { bubbles: true })); }
              el.dispatchEvent(new KbdEvt('keyup', kInit));
              await new Promise(res => setTimeout(res, 15));
            }
            el.dispatchEvent(new Evt('change', { bubbles: true }));
            actualVal = typeof el.value === 'string' ? el.value : '';
          } else {
            const nextVal = wantClear ? textStr : ((el.value || '') + textStr);
            try {
              el.dispatchEvent(new InputEvt('beforeinput', { bubbles: true, cancelable: true, composed: true, inputType: 'insertText', data: textStr }));
            } catch (_) {}
            setNativeValue(el, nextVal);
            try {
              el.dispatchEvent(new InputEvt('input', { bubbles: true, composed: true, inputType: 'insertText', data: textStr }));
            } catch (_) {
              el.dispatchEvent(new Evt('input', { bubbles: true }));
            }
            el.dispatchEvent(new Evt('change', { bubbles: true }));
            actualVal = typeof el.value === 'string' ? el.value : '';
          }

          if (${if (submit) "true" else "false"}) {
            const enterInit = { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true };
            const notCanceled = el.dispatchEvent(new KbdEvt('keydown', enterInit));
            el.dispatchEvent(new KbdEvt('keypress', enterInit));
            el.dispatchEvent(new KbdEvt('keyup', enterInit));
            if (notCanceled && el.form) {
              if (typeof el.form.requestSubmit === 'function') el.form.requestSubmit();
              else if (typeof el.form.submit === 'function') el.form.submit();
            }
          }
          const out = {
            typed: true,
            slowly: wantSlowly,
            rebound: __rebound,
            frame: __frame || '',
            valueLength: actualVal.length
          };
          if (!isPassword) out.value = actualVal.slice(0, 120);
          return JSON.stringify(out);
        })()
    """.trimIndent()
    return withSessionLock(session, actionLabel = "正在输入内容…") {
        val beforeUrl = session.currentUrl
        val beforeTitle = session.title
        val beforeNavGen = session.navGeneration.get()
        val beforeDialogs = synchronized(session.dialogLog) { session.dialogLog.size }
        val raw = if (useAsyncType) {
            evalJsAsyncAware(session, script, (5_000L + if (slowly) text.length * 25L else 0L).coerceAtMost(20_000L))
        } else {
            evalJsSync(session, script.replace("await new Promise(res => setTimeout(res, 15));", ""), 5_000L)
        }
        val res = parseJson(raw)
        if (res.optBoolean("needNativeIme", false)) {
            val vw = res.optDouble("vw", session.width.toDouble()).coerceAtLeast(1.0)
            val vh = res.optDouble("vh", session.height.toDouble()).coerceAtLeast(1.0)
            dispatchNativeWebViewTap(
                session,
                res.optDouble("topX", 0.0),
                res.optDouble("topY", 0.0),
                vw,
                vh,
                res.optDouble("vpOffsetX", 0.0),
                res.optDouble("vpOffsetY", 0.0),
                res.optDouble("vpScale", 1.0),
            )
            awaitSessionPause(session, 50L)
            evalJsSync(
                session,
                """(() => { ${buildTargetResolveJs(ref, selector)} if (!el || !el.isContentEditable) return '0'; const elDoc = el.ownerDocument || document; const elWin = elDoc.defaultView || window; const sel = elWin.getSelection ? elWin.getSelection() : null; if (sel && elDoc.createRange) { const r = elDoc.createRange(); r.selectNodeContents(el); if (!${if (clear) "true" else "false"}) r.collapse(false); sel.removeAllRanges(); sel.addRange(r); } return '1'; })()""",
                2_000L,
            )
            val imeOk = dispatchNativeWebViewImeText(session, text)
            awaitSessionPause(session, 50L)
            if (submit) {
                dispatchNativeWebViewKeyEvent(session, parseBrowserKeyCombo("Enter"))
            }
            val verify = parseJson(
                evalJsSync(
                    session,
                    """(() => { ${buildTargetResolveJs(ref, selector)} const v = el ? (el.innerText || el.textContent || '') : ''; return JSON.stringify({ valueLength: v.length, value: v.slice(0, 120) }); })()""",
                    2_000L,
                ),
            )
            val isPwd = res.optBoolean("isPassword", false)
            res.remove("needNativeIme"); res.remove("topX"); res.remove("topY"); res.remove("vw"); res.remove("vh")
            res.remove("vpOffsetX"); res.remove("vpOffsetY"); res.remove("vpScale"); res.remove("isPassword")
            res.put("typed", true).put("nativeIme", imeOk).put("slowly", slowly)
                .put("valueLength", verify.optInt("valueLength", 0))
            if (!isPwd) res.put("value", verify.optString("value", ""))
        }
        val typedOk = res.optBoolean("typed", false)
        if (typedOk && submit) {
            val waitedNav = awaitPostActionNavigationIfStarted(session, beforeNavGen, waitMs)
            if (waitedNav) res.put("waitedForNavigation", true)
        } else if (waitMs > 0L) {
            awaitSessionPause(session, waitMs)
        }
        waitRafSettle(session)
        attachPostActionFeedback(session, res, beforeUrl, beforeTitle, beforeDialogs, typedOk)
    }
}

internal fun HeadlessBrowserEngine.selectImpl(spec: JSONObject): JSONObject {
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
          if (!el) return JSON.stringify({ selected: false, reason: __resolveReason, hint: __resolveHint });
          if (el.tagName !== 'SELECT') {
            return JSON.stringify({
              selected: false,
              reason: 'not_a_select_element',
              tagName: el.tagName || '',
              hint: 'This is a custom dropdown rather than a native <select>. Click it to open options, then call snapshot(diff=true) and click the desired option ref.'
            });
          }
          if (el.disabled) return JSON.stringify({ selected: false, reason: 'element_disabled' });
          el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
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
          const SelectCtor = elWin.HTMLSelectElement || HTMLSelectElement;
          const setter = Object.getOwnPropertyDescriptor(SelectCtor.prototype, 'value')?.set;
          if (setter) setter.call(el, match.value); else el.value = match.value;
          match.selected = true;
          el.dispatchEvent(new Evt('input', { bubbles: true }));
          el.dispatchEvent(new Evt('change', { bubbles: true }));
          return JSON.stringify({ selected: true, rebound: __rebound, frame: __frame || '', value: match.value, label: (match.text || '').trim() });
        })()
    """.trimIndent()
    return withSessionLock(session, actionLabel = "正在选择下拉项…") {
        val beforeUrl = session.currentUrl
        val beforeTitle = session.title
        val beforeDialogs = synchronized(session.dialogLog) { session.dialogLog.size }
        val res = parseJson(evalJsSync(session, script, 5_000L))
        if (waitMs > 0L) awaitSessionPause(session, waitMs)
        waitRafSettle(session)
        attachPostActionFeedback(session, res, beforeUrl, beforeTitle, beforeDialogs, res.optBoolean("selected", false))
    }
}

internal fun HeadlessBrowserEngine.pressKeyImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val rawKey = spec.optString("key").trim()
    if (rawKey.isEmpty()) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "press_key 需要提供 key 参数（如 Enter / Escape / Tab / Control+a / Shift+Enter）。"))
    }
    val combo = parseBrowserKeyCombo(rawKey)
    val ref = normalizeBrowserRef(spec.optString("ref"))
    val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    val wantNativeKey = spec.optBoolean("nativeKey", true)
    val waitMs = spec.optLong("waitMs", 150L).coerceIn(0L, 30_000L)
    val qKey = JSONObject.quote(combo.key)
    val qCode = JSONObject.quote(combo.code)
    val targetBlock = if (ref != null || selector != null) {
        """
            ${buildTargetResolveJs(ref, selector)}
            if (!el) return JSON.stringify({ pressed: false, reason: __resolveReason, hint: __resolveHint });
            if (typeof el.focus === 'function') {
              try { el.focus({ preventScroll: true }); } catch (_) { el.focus(); }
            }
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
    val syntheticScript = """
        (() => {
          $targetBlock
          const elDoc = (el && el.ownerDocument) || document;
          const elWin = (elDoc && elDoc.defaultView) || window;
          const KbdEvt = elWin.KeyboardEvent || KeyboardEvent;
          const Evt = elWin.Event || Event;
          const init = {
            key: $qKey,
            code: $qCode,
            keyCode: ${combo.keyCode},
            which: ${combo.keyCode},
            ctrlKey: ${combo.ctrlKey},
            altKey: ${combo.altKey},
            shiftKey: ${combo.shiftKey},
            metaKey: ${combo.metaKey},
            bubbles: true,
            cancelable: true,
            composed: true
          };
          const downNotCanceled = el.dispatchEvent(new KbdEvt('keydown', init));
          el.dispatchEvent(new KbdEvt('keypress', init));
          if (downNotCanceled && el) {
            const lk = String(init.key || '').toLowerCase();
            if ((init.ctrlKey || init.metaKey) && !init.altKey && lk === 'a') {
              if (typeof el.select === 'function') {
                el.select();
              } else if (el.isContentEditable && elWin.getSelection && elDoc.createRange) {
                const rng = elDoc.createRange();
                rng.selectNodeContents(el);
                const sel = elWin.getSelection();
                sel.removeAllRanges();
                sel.addRange(rng);
              }
            } else if (init.key === 'Tab' && !init.ctrlKey && !init.metaKey && !init.altKey) {
              const focusables = Array.from(elDoc.querySelectorAll('a[href],button:not([disabled]),input:not([disabled]):not([type="hidden"]),select:not([disabled]),textarea:not([disabled]),[tabindex]:not([tabindex="-1"])'))
                .filter(n => { const r = n.getBoundingClientRect(); return r.width > 0 && r.height > 0; });
              if (focusables.length > 0) {
                const idx = focusables.indexOf(el);
                const nextIdx = init.shiftKey
                  ? (idx <= 0 ? focusables.length - 1 : idx - 1)
                  : (idx < 0 || idx >= focusables.length - 1 ? 0 : idx + 1);
                try { focusables[nextIdx].focus(); } catch (_) {}
              }
            } else if (init.key === 'Backspace' && !init.ctrlKey && !init.metaKey && !init.altKey && (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA') && !el.readOnly && !el.disabled) {
              const v = el.value || '';
              const s = typeof el.selectionStart === 'number' ? el.selectionStart : v.length;
              const e = typeof el.selectionEnd === 'number' ? el.selectionEnd : v.length;
              const nextVal = s !== e ? (v.slice(0, s) + v.slice(e)) : (s > 0 ? (v.slice(0, s - 1) + v.slice(s)) : v);
              const proto = el.tagName === 'TEXTAREA' ? (elWin.HTMLTextAreaElement || HTMLTextAreaElement).prototype : (elWin.HTMLInputElement || HTMLInputElement).prototype;
              const setter = Object.getOwnPropertyDescriptor(proto, 'value')?.set;
              if (setter) setter.call(el, nextVal); else el.value = nextVal;
              el.dispatchEvent(new Evt('input', { bubbles: true }));
            } else if (init.key === 'Enter' && init.shiftKey && !init.ctrlKey && !init.metaKey) {
              if (el.tagName === 'TEXTAREA' && !el.readOnly && !el.disabled) {
                const v = el.value || '';
                const s = typeof el.selectionStart === 'number' ? el.selectionStart : v.length;
                const e = typeof el.selectionEnd === 'number' ? el.selectionEnd : v.length;
                const nextVal = v.slice(0, s) + '\n' + v.slice(e);
                const setter = Object.getOwnPropertyDescriptor((elWin.HTMLTextAreaElement || HTMLTextAreaElement).prototype, 'value')?.set;
                if (setter) setter.call(el, nextVal); else el.value = nextVal;
                el.dispatchEvent(new Evt('input', { bubbles: true }));
              } else if (el.isContentEditable) {
                try { elDoc.execCommand('insertLineBreak', false); } catch (_) {}
              }
            } else if (init.key === 'Enter' && !init.shiftKey && !init.ctrlKey && !init.metaKey && el.form) {
              if (typeof el.form.requestSubmit === 'function') el.form.requestSubmit();
              else if (typeof el.form.submit === 'function') el.form.submit();
            }
          }
          el.dispatchEvent(new KbdEvt('keyup', init));
          return JSON.stringify({
            pressed: true,
            nativeKey: false,
            key: init.key,
            code: init.code,
            modifiers: { ctrl: init.ctrlKey, alt: init.altKey, shift: init.shiftKey, meta: init.metaKey },
            targetTag: el ? (el.tagName || '') : ''
          });
        })()
    """.trimIndent()
    return withSessionLock(session, actionLabel = "正在发送按键…") {
        val beforeUrl = session.currentUrl
        val beforeTitle = session.title
        val beforeNavGen = session.navGeneration.get()
        val beforeDialogs = synchronized(session.dialogLog) { session.dialogLog.size }
        val beforeChildren = synchronized(session.openedChildSessionIds) { session.openedChildSessionIds.size }
        val beforeDownloads = synchronized(session.downloads) { session.downloads.size }

        val canAttemptNative = wantNativeKey &&
            (session.isHeaded || (session.hardware && session.presentation != null)) &&
            mapBrowserKeyToAndroidKeyCode(combo.key) != null

        var res: JSONObject? = null
        if (canAttemptNative) {
            // Focus requested target + arm one-shot probe to verify Chromium delivered the real KeyEvent.
            val prepScript = """
                (() => {
                  $targetBlock
                  window.__piNativeKeyHit = false;
                  const onK = () => { window.__piNativeKeyHit = true; };
                  window.addEventListener('keydown', onK, { capture: true, once: true });
                  setTimeout(() => window.removeEventListener('keydown', onK, true), 500);
                  return JSON.stringify({ ready: true, targetTag: el ? (el.tagName || '') : '' });
                })()
            """.trimIndent()
            val prep = parseJson(evalJsSync(session, prepScript, 3_000L))
            if (!prep.optBoolean("ready", false) && (ref != null || selector != null)) {
                res = prep
            } else if (dispatchNativeWebViewKeyEvent(session, combo)) {
                awaitSessionPause(session, 45L)
                val delivered = evalJsSync(session, "Boolean(window.__piNativeKeyHit)", 1_500L) == "true"
                if (delivered || session.loading || session.navGeneration.get() > beforeNavGen) {
                    res = JSONObject().apply {
                        put("pressed", true)
                        put("nativeKey", true)
                        put("key", combo.key)
                        put("code", combo.code)
                        put(
                            "modifiers",
                            JSONObject()
                                .put("ctrl", combo.ctrlKey)
                                .put("alt", combo.altKey)
                                .put("shift", combo.shiftKey)
                                .put("meta", combo.metaKey),
                        )
                        put("targetTag", prep.optString("targetTag"))
                    }
                }
            }
        }
        val finalRes = res ?: parseJson(evalJsSync(session, syntheticScript, 5_000L))
        val pressedOk = finalRes.optBoolean("pressed", false)
        if (pressedOk) {
            val waitedNav = awaitPostActionNavigationIfStarted(session, beforeNavGen, waitMs)
            if (waitedNav) finalRes.put("waitedForNavigation", true)
        } else if (waitMs > 0L) {
            awaitSessionPause(session, waitMs)
        }
        waitRafSettle(session)
        attachPostActionFeedback(
            session = session,
            res = finalRes,
            beforeUrl = beforeUrl,
            beforeTitle = beforeTitle,
            beforeDialogCount = beforeDialogs,
            succeeded = pressedOk,
            beforeChildCount = beforeChildren,
            beforeDownloadCount = beforeDownloads,
        )
    }
}

internal fun HeadlessBrowserEngine.waitImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val waitForSelector = spec.optString("waitForSelector").trim().ifEmpty { spec.optString("selector").trim() }.takeIf { it.isNotEmpty() }
    val waitForSelectorGone = spec.optString("waitForSelectorGone").trim().takeIf { it.isNotEmpty() }
    val waitForText = spec.optString("waitForText").trim().ifEmpty { spec.optString("text").trim() }.takeIf { it.isNotEmpty() }
    val waitForTextGone = spec.optString("waitForTextGone").trim().takeIf { it.isNotEmpty() }
    val waitForUrl = spec.optString("waitForUrl").trim().ifEmpty { spec.optString("url").trim() }.takeIf { it.isNotEmpty() }
    val networkIdleMs = spec.optLong("networkIdleMs", 0L).coerceIn(0L, 10_000L)
    val waitMs = spec.optLong("waitMs", 0L).coerceIn(0L, 30_000L)
    val timeoutMs = spec.optLong("timeoutMs", 10_000L).coerceIn(500L, 30_000L)
    val startMs = System.currentTimeMillis()
    val hasDomCondition = waitForSelector != null || waitForSelectorGone != null ||
        waitForText != null || waitForTextGone != null || waitForUrl != null
    return withSessionLock(session, actionLabel = "正在等待页面就绪…") {
        if (!hasDomCondition && networkIdleMs <= 0L) {
            val sleepMs = if (waitMs > 0L) waitMs else 1_000L
            awaitSessionPause(session, sleepMs)
            val meta = readPostActionMeta(session)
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
        val qSelGone = waitForSelectorGone?.let { JSONObject.quote(it) } ?: "null"
        val qText = waitForText?.let { JSONObject.quote(it) } ?: "null"
        val qTextGone = waitForTextGone?.let { JSONObject.quote(it) } ?: "null"
        val qUrl = waitForUrl?.let { JSONObject.quote(it) } ?: "null"
        val checkJs = """
            (() => {
              const sel = $qSel;
              const selGone = $qSelGone;
              const txt = $qText;
              const txtGone = $qTextGone;
              const u = $qUrl;
              const collectRoots = (rootNode, depth, out) => {
                if (!rootNode || depth > 5 || out.length > 48) return;
                out.push(rootNode);
                const nodes = rootNode.querySelectorAll ? rootNode.querySelectorAll('*') : [];
                for (let i = 0; i < nodes.length && out.length <= 48; i++) {
                  const n = nodes[i];
                  if (n.shadowRoot) collectRoots(n.shadowRoot, depth + 1, out);
                  if (n.tagName === 'IFRAME' || n.tagName === 'FRAME') {
                    let cd = null;
                    try { cd = n.contentDocument; } catch (_) {}
                    if (cd) collectRoots(cd, depth + 1, out);
                  }
                }
              };
              const roots = [];
              collectRoots(document, 0, roots);
              const isVis = (el) => {
                if (!el) return false;
                const r = el.getBoundingClientRect();
                const w = (el.ownerDocument && el.ownerDocument.defaultView) || window;
                const cs = w.getComputedStyle(el);
                return r.width > 0 && r.height > 0 && cs.display !== 'none' && cs.visibility !== 'hidden';
              };
              const rootText = (r) => {
                if (r.body) return r.body.innerText || r.body.textContent || '';
                return r.textContent || '';
              };
              let ok = true;
              if (sel !== null) {
                ok = roots.some(r => { try { return Boolean(r.querySelector && r.querySelector(sel)); } catch (_) { return false; } });
              }
              if (ok && selGone !== null) {
                ok = !roots.some(r => { try { return Boolean(r.querySelector && isVis(r.querySelector(selGone))); } catch (_) { return false; } });
              }
              if (ok && txt !== null) {
                ok = roots.some(r => rootText(r).includes(txt));
              }
              if (ok && txtGone !== null) {
                ok = !roots.some(r => rootText(r).includes(txtGone));
              }
              if (ok && u !== null && !location.href.includes(u)) ok = false;
              return JSON.stringify({ matched: ok, url: location.href, title: document.title || '' });
            })()
        """.trimIndent()
        var lastMeta = JSONObject()
        var matched = false
        while (System.currentTimeMillis() < deadline && !session.destroyed && !session.renderProcessGone) {
            val now = System.currentTimeMillis()
            val netQuiet = networkIdleMs <= 0L || (!session.loading && (now - session.lastNetworkEventMs) >= networkIdleMs)
            if (hasDomCondition) {
                val rem = (deadline - now).coerceIn(300L, 2_500L)
                lastMeta = parseJson(evalJsSync(session, checkJs, rem))
                if (lastMeta.optBoolean("matched", false) && netQuiet) {
                    matched = true
                    break
                }
            } else if (netQuiet) {
                lastMeta = readPostActionMeta(session)
                matched = true
                break
            }
            val pause = (deadline - System.currentTimeMillis()).coerceIn(0L, 120L)
            if (pause > 0L && !awaitSessionPause(session, pause)) break
        }
        if (matched && waitMs > 0L) {
            awaitSessionPause(session, waitMs.coerceAtMost(5_000L))
        }
        if (lastMeta.length() == 0) lastMeta = readPostActionMeta(session)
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

internal fun HeadlessBrowserEngine.navigateHistoryImpl(spec: JSONObject, action: String): JSONObject {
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
                if (waitMs > 0L) awaitSessionPause(session, waitMs)
            }
        } finally {
            session.activeNav.compareAndSet(waiter, null)
        }
        val meta = readPostActionMeta(session)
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

internal fun HeadlessBrowserEngine.scrollImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val ref = normalizeBrowserRef(spec.optString("ref"))
    val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    val position = spec.optString("position").trim().lowercase()
    val hasDelta = spec.has("deltaX") || spec.has("deltaY")
    val dx = spec.optInt("deltaX", 0)
    val dy = spec.optInt("deltaY", 0)
    val script = when {
        (ref != null || selector != null) && (hasDelta || position == "top" || position == "bottom") -> {
            """
                (() => {
                  ${buildTargetResolveJs(ref, selector)}
                  if (!el) return JSON.stringify({ found: false, reason: __resolveReason, hint: __resolveHint });
                  let box = el;
                  while (box && box !== document.body && box !== document.documentElement) {
                    const cs = getComputedStyle(box);
                    const canY = (cs.overflowY === 'auto' || cs.overflowY === 'scroll') && box.scrollHeight > box.clientHeight + 2;
                    const canX = (cs.overflowX === 'auto' || cs.overflowX === 'scroll') && box.scrollWidth > box.clientWidth + 2;
                    if (canY || canX) break;
                    box = box.parentElement;
                  }
                  const target = (box && box !== document.body && box !== document.documentElement) ? box : null;
                  if (target) {
                    if (${JSONObject.quote(position)} === 'bottom') target.scrollTop = target.scrollHeight;
                    else if (${JSONObject.quote(position)} === 'top') target.scrollTop = 0;
                    else target.scrollBy({ left: $dx, top: $dy, behavior: 'instant' });
                    return JSON.stringify({
                      found: true,
                      container: true,
                      scrollX: Math.round(target.scrollLeft || 0),
                      scrollY: Math.round(target.scrollTop || 0),
                      scrollHeight: Math.round(target.scrollHeight || 0),
                      pixelsAbove: Math.round(target.scrollTop || 0),
                      pixelsBelow: Math.max(0, Math.round((target.scrollHeight || 0) - (target.scrollTop || 0) - (target.clientHeight || 0)))
                    });
                  }
                  if (${JSONObject.quote(position)} === 'bottom') window.scrollTo({ left: 0, top: document.documentElement.scrollHeight, behavior: 'instant' });
                  else if (${JSONObject.quote(position)} === 'top') window.scrollTo({ left: 0, top: 0, behavior: 'instant' });
                  else window.scrollBy({ left: $dx, top: $dy, behavior: 'instant' });
                  const h = Math.max(document.documentElement.scrollHeight||0, document.body?document.body.scrollHeight:0);
                  const sy = Math.round(window.scrollY||0);
                  const vh = window.innerHeight || 800;
                  return JSON.stringify({ found: true, container: false, scrollX: Math.round(window.scrollX||0), scrollY: sy, scrollHeight: h, pixelsAbove: sy, pixelsBelow: Math.max(0, h - sy - vh) });
                })()
            """.trimIndent()
        }
        ref != null || selector != null -> {
            """
                (() => {
                  ${buildTargetResolveJs(ref, selector)}
                  if (!el) return JSON.stringify({ found: false, reason: __resolveReason, hint: __resolveHint });
                  el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
                  const h = Math.max(document.documentElement.scrollHeight||0, document.body?document.body.scrollHeight:0);
                  const sy = Math.round(window.scrollY||0);
                  const vh = window.innerHeight || 800;
                  return JSON.stringify({ found: true, scrollX: Math.round(window.scrollX||0), scrollY: sy, scrollHeight: h, pixelsAbove: sy, pixelsBelow: Math.max(0, h - sy - vh) });
                })()
            """.trimIndent()
        }
        else -> {
            val x = spec.optInt("x", 0)
            val y = spec.optInt("y", 0)
            val mode = when {
                position == "bottom" -> "bottom"
                position == "top" -> "top"
                hasDelta -> "delta"
                else -> "to"
            }
            """
                (() => {
                  const isScrollable = (el) => {
                    if (!el || el === document.body || el === document.documentElement) return false;
                    const cs = getComputedStyle(el);
                    if (cs.display === 'none' || cs.visibility === 'hidden') return false;
                    const canY = /(auto|scroll|overlay)/.test(cs.overflowY) && el.scrollHeight > el.clientHeight + 4;
                    const canX = /(auto|scroll|overlay)/.test(cs.overflowX) && el.scrollWidth > el.clientWidth + 4;
                    return canY || canX;
                  };
                  const findInnerScroller = () => {
                    const vw = window.innerWidth || 1280, vh = window.innerHeight || 800;
                    for (const pt of [[vw * 0.5, vh * 0.5], [vw * 0.5, vh * 0.35], [vw * 0.65, vh * 0.5]]) {
                      let n = document.elementFromPoint(pt[0], pt[1]);
                      while (n && n !== document.body && n !== document.documentElement) {
                        if (isScrollable(n)) return n;
                        n = n.parentElement;
                      }
                    }
                    let best = null, bestArea = 0;
                    const all = document.querySelectorAll('*');
                    for (let i = 0; i < all.length && i < 1500; i++) {
                      const el = all[i];
                      if (!isScrollable(el)) continue;
                      const r = el.getBoundingClientRect();
                      const area = r.width * r.height;
                      if (area > bestArea && r.width >= 160 && r.height >= 160) { best = el; bestArea = area; }
                    }
                    return best;
                  };
                  const mode = ${JSONObject.quote(mode)};
                  const docEl = document.scrollingElement || document.documentElement;
                  const winCanScroll = (docEl.scrollHeight > (window.innerHeight || 800) + 4) || (docEl.scrollWidth > (window.innerWidth || 1280) + 4);
                  const beforeWinX = window.scrollX || 0, beforeWinY = window.scrollY || 0;
                  let box = winCanScroll ? null : findInnerScroller();
                  if (!box) {
                    if (mode === 'bottom') window.scrollTo({ left: 0, top: docEl.scrollHeight, behavior: 'instant' });
                    else if (mode === 'top') window.scrollTo({ left: 0, top: 0, behavior: 'instant' });
                    else if (mode === 'delta') window.scrollBy({ left: $dx, top: $dy, behavior: 'instant' });
                    else window.scrollTo({ left: $x, top: $y, behavior: 'instant' });
                    if (Math.abs((window.scrollY || 0) - beforeWinY) < 1 && Math.abs((window.scrollX || 0) - beforeWinX) < 1) {
                      box = findInnerScroller();
                    }
                  }
                  if (box) {
                    if (mode === 'bottom') box.scrollTop = box.scrollHeight;
                    else if (mode === 'top') box.scrollTop = 0;
                    else if (mode === 'delta') box.scrollBy({ left: $dx, top: $dy, behavior: 'instant' });
                    else box.scrollTo({ left: $x, top: $y, behavior: 'instant' });
                    return JSON.stringify({
                      container: true,
                      scrollX: Math.round(box.scrollLeft || 0),
                      scrollY: Math.round(box.scrollTop || 0),
                      scrollHeight: Math.round(box.scrollHeight || 0),
                      pixelsAbove: Math.round(box.scrollTop || 0),
                      pixelsBelow: Math.max(0, Math.round((box.scrollHeight || 0) - (box.scrollTop || 0) - (box.clientHeight || 0)))
                    });
                  }
                  const h = Math.max(docEl.scrollHeight || 0, document.body ? document.body.scrollHeight : 0);
                  const sy = Math.round(window.scrollY || 0);
                  const vh = window.innerHeight || 800;
                  return JSON.stringify({ container: false, scrollX: Math.round(window.scrollX || 0), scrollY: sy, scrollHeight: h, pixelsAbove: sy, pixelsBelow: Math.max(0, h - sy - vh) });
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

internal fun HeadlessBrowserEngine.pdfImpl(context: Context, spec: JSONObject): JSONObject {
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

internal fun HeadlessBrowserEngine.extractImpl(spec: JSONObject): JSONObject {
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

internal fun HeadlessBrowserEngine.screenshotImpl(context: Context, spec: JSONObject): JSONObject {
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
    var annotatedTree: String? = null
    var annotatedCount = 0
    var viewportW = session.width
    var viewportH = session.height
    var captureMethod = "software_canvas"
    val bmp = withSessionLock(session, actionLabel = if (annotate) "正在标注并截取网页…" else "正在截取网页…") {
        withFullViewportCaptureScope(session) { useOffscreen ->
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
                    maxChars = 0,
                    scope = "viewport",
                    selector = null,
                    query = null,
                    drawSomBadges = true,
                    includeElementsJson = false,
                )
                annotatedTree = snap.optString("tree").takeIf { it.isNotBlank() }
                annotatedCount = snap.optInt("elementCount", 0)
                waitRafSettle(session)
            }
            try {
                if (fullPage) {
                    val res = captureFullPageBitmap(session, maxHeight, forceOffscreen = useOffscreen)
                    truncated = res.truncated
                    fullScrollHeightPx = res.scrollHeightPx
                    captureMethod = res.captureMethod
                    res.bitmap
                } else {
                    val res = captureSessionBitmap(session, forceOffscreen = useOffscreen)
                    captureMethod = res.method
                    res.bitmap
                }
            } finally {
                if (annotate && !fullPage) {
                    clearSomBadges(session)
                }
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
            put("elementCount", annotatedCount)
            annotatedTree?.let { put("tree", it) }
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

internal fun HeadlessBrowserEngine.networkImpl(spec: JSONObject): JSONObject {
    val session = requireSession(spec.optString("sessionId"))
    val requestId = spec.optString("requestId").trim()
    val filter = spec.optString("filter").trim().lowercase()
    val clear = spec.optBoolean("clear", false)
    val includeBodies = spec.optBoolean("includeBodies", false)
    val limit = spec.optInt("limit", 100).coerceIn(1, 500)

    // Stage 2: Full single-request inspection (headers + requestBody + up to 64 KB responseBody).
    if (requestId.isNotEmpty()) {
        val found = synchronized(session.networkLog) {
            session.networkLog.lastOrNull { it.optString("id") == requestId }?.let { JSONObject(it.toString()) }
        }
        session.touch()
        if (found == null) {
            return JSONObject().apply {
                put("sessionId", session.id)
                put("ok", false)
                put("requestId", requestId)
                put("error", "未找到编号为 $requestId 的网络请求记录。")
            }
        }
        return JSONObject().apply {
            put("sessionId", session.id)
            put("request", found)
        }
    }

    // Stage 1: Compact list summary (saves LLM tokens; call network(requestId="req_N") for full body).
    val items = synchronized(session.networkLog) {
        val snapshot = session.networkLog.toList()
        val filtered = if (filter.isEmpty()) {
            snapshot
        } else {
            snapshot.filter {
                it.optString("url").lowercase().contains(filter) ||
                    it.optString("method").lowercase().contains(filter)
            }
        }
        if (clear) session.networkLog.clear()
        filtered.takeLast(limit).map { entry ->
            JSONObject().apply {
                entry.optString("id").takeIf { it.isNotEmpty() }?.let { put("id", it) }
                put("url", entry.optString("url"))
                put("method", entry.optString("method", "GET"))
                if (entry.has("status")) put("status", entry.optInt("status"))
                entry.optString("statusText").takeIf { it.isNotEmpty() }?.let { put("statusText", it) }
                entry.optString("contentType").takeIf { it.isNotEmpty() }?.let { put("contentType", it) }
                entry.optString("transport").takeIf { it.isNotEmpty() }?.let { put("transport", it) }
                if (entry.has("durationMs")) put("durationMs", entry.optLong("durationMs"))
                if (entry.optBoolean("isMainFrame", false)) put("isMainFrame", true)
                if (entry.optBoolean("blocked", false)) put("blocked", true)
                if (entry.optBoolean("mocked", false)) put("mocked", true)
                entry.optString("error").takeIf { it.isNotEmpty() }?.let { put("error", it) }
                val reqBody = entry.optString("requestBody")
                if (reqBody.isNotEmpty()) put("requestBodyBytes", reqBody.length)
                val fullBody = entry.optString("body").ifEmpty { entry.optString("bodyPreview") }
                if (fullBody.isNotEmpty()) {
                    put("responseBodyBytes", fullBody.length)
                    if (includeBodies) put("bodyPreview", fullBody.take(1024))
                }
                put("ts", entry.optLong("ts", 0L))
            }
        }
    }
    session.touch()
    return JSONObject().apply {
        put("sessionId", session.id)
        put("count", items.size)
        put("requests", JSONArray(items))
    }
}

internal fun HeadlessBrowserEngine.cookiesImpl(spec: JSONObject): JSONObject {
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
internal fun HeadlessBrowserEngine.requestUserImpl(context: Context, spec: JSONObject): JSONObject {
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

