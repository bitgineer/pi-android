package app.pi.bridge

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.media.Image
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.webkit.JavaScriptExecutionException
import androidx.webkit.WebViewOutcomeReceiver
import app.pi.PiActivityTracker
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Resident isolated-world JS invocation (`assets/browser/agent_world.js` + `page_runtime.js`),
 * native touch/IME dispatch, full-page & PixelCopy capture, and cookie management for
 * [HeadlessBrowserEngine].
 */

internal object BrowserScriptLoader {
    private const val PAGE_RUNTIME_ASSET = "browser/page_runtime.js"
    private const val AGENT_WORLD_ASSET = "browser/agent_world.js"

    @Volatile private var appContextRef: Context? = null
    @Volatile private var pageRuntimeSource: String? = null
    @Volatile private var agentWorldSource: String? = null

    fun init(context: Context) {
        if (appContextRef == null) {
            appContextRef = context.applicationContext
        }
    }

    fun pageRuntimeBody(): String {
        pageRuntimeSource?.let { return it }
        return synchronized(this) {
            pageRuntimeSource?.let { return@synchronized it }
            loadAsset(PAGE_RUNTIME_ASSET).also { pageRuntimeSource = it }
        }
    }

    fun agentWorldBody(): String {
        agentWorldSource?.let { return it }
        return synchronized(this) {
            agentWorldSource?.let { return@synchronized it }
            loadAsset(AGENT_WORLD_ASSET).also { agentWorldSource = it }
        }
    }

    private fun loadAsset(assetPath: String): String {
        val ctx = appContextRef
        if (ctx != null) {
            runCatching {
                return ctx.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
        }
        // Fallback for JVM unit tests running outside Android AssetManager.
        val candidates = listOf(
            File("src/main/assets/$assetPath"),
            File("app/src/main/assets/$assetPath"),
        )
        for (file in candidates) {
            if (file.isFile) {
                return file.readText(Charsets.UTF_8)
            }
        }
        error("Missing browser script asset: $assetPath")
    }
}

// ------------------------------------------------ Native Touch & IME Input ----

/**
 * Dispatches a real native Android touch tap (`ACTION_DOWN` -> `ACTION_UP`) directly to
 * [BrowserSession.webView] mapped from CSS viewport coordinates `(vpX, vpY)`. Works across
 * cross-origin `<iframe>`s, WebGL canvases, and `isTrusted`-checked controls.
 */
internal fun HeadlessBrowserEngine.dispatchNativeWebViewTap(
    session: BrowserSession,
    vpX: Double,
    vpY: Double,
    viewportWidth: Double,
    viewportHeight: Double,
    vpOffsetX: Double = 0.0,
    vpOffsetY: Double = 0.0,
    vpScale: Double = 1.0,
) {
    if (session.destroyed || session.renderProcessGone) return
    val latch = CountDownLatch(1)
    mainHandler.post {
        try {
            if (session.destroyed || session.renderProcessGone) {
                latch.countDown()
                return@post
            }
            val wv = session.webView
            val viewW = (if (session.isHeaded) wv.width.takeIf { it > 0 } else null) ?: session.width
            val viewH = (if (session.isHeaded) wv.height.takeIf { it > 0 } else null) ?: session.height
            val scale = vpScale.takeIf { it.isFinite() && it > 0.05 } ?: 1.0
            val adjX = (vpX - vpOffsetX) * scale
            val adjY = (vpY - vpOffsetY) * scale
            val px = (adjX * viewW.toDouble() / viewportWidth.coerceAtLeast(1.0)).toFloat().coerceIn(0f, (viewW - 1).coerceAtLeast(0).toFloat())
            val py = (adjY * viewH.toDouble() / viewportHeight.coerceAtLeast(1.0)).toFloat().coerceIn(0f, (viewH - 1).coerceAtLeast(0).toFloat())
            val downTime = SystemClock.uptimeMillis()
            val props = arrayOf(
                MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                },
            )
            val coords = arrayOf(
                MotionEvent.PointerCoords().apply {
                    x = px
                    y = py
                    pressure = 1.0f
                    size = 1.0f
                },
            )
            if (!wv.hasFocus()) runCatching { wv.requestFocus() }
            val down = MotionEvent.obtain(
                downTime, downTime, MotionEvent.ACTION_DOWN, 1, props, coords,
                0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
            )
            session.syntheticTouchInFlight = true
            try {
                wv.dispatchTouchEvent(down)
            } finally {
                session.syntheticTouchInFlight = false
                down.recycle()
            }
            mainHandler.postDelayed({
                try {
                    if (!session.destroyed && !session.renderProcessGone) {
                        val up = MotionEvent.obtain(
                            downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 1, props, coords,
                            0, 0, 1.0f, 1.0f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
                        )
                        session.syntheticTouchInFlight = true
                        try {
                            wv.dispatchTouchEvent(up)
                        } finally {
                            session.syntheticTouchInFlight = false
                            up.recycle()
                        }
                    }
                } finally {
                    latch.countDown()
                }
            }, 18L)
            return@post
        } catch (_: Throwable) {
            latch.countDown()
        }
    }
    latch.await(2_000L, TimeUnit.MILLISECONDS)
}

/**
 * Commits text directly through Chromium WebView's Android `InputConnection.commitText`,
 * giving `contenteditable` editors (Lexical/Slate/ProseMirror/Draft.js/Quill) genuine
 * platform IME input when synthetic JS `execCommand`/`InputEvent` is ignored or reverted.
 */
internal fun HeadlessBrowserEngine.dispatchNativeWebViewImeText(
    session: BrowserSession,
    text: String,
): Boolean {
    if (session.destroyed || session.renderProcessGone || text.isEmpty()) return false
    val latch = CountDownLatch(1)
    val ok = AtomicBoolean(false)
    mainHandler.post {
        try {
            if (!session.destroyed && !session.renderProcessGone) {
                val wv = session.webView
                if (!wv.hasFocus()) runCatching { wv.requestFocus() }
                val ic = wv.onCreateInputConnection(EditorInfo())
                if (ic != null) ok.set(ic.commitText(text, 1))
            }
        } catch (_: Throwable) {
        } finally {
            latch.countDown()
        }
    }
    latch.await(1_500L, TimeUnit.MILLISECONDS)
    return ok.get()
}

// ------------------------------------------------ Resident Isolated-World Engine Bridge ----

internal fun buildBrowserIsolatedWorldInitScript(
    bridgeName: String,
    secret: String,
    eventChannel: String?,
    binary: Boolean = false,
): String {
    val cfg = JSONObject().apply {
        put("bridgeName", bridgeName)
        put("secret", secret)
        if (!eventChannel.isNullOrEmpty()) put("eventChannel", eventChannel)
        put("binary", binary)
    }
    return "const __PI_AGENT_CFG = $cfg;\n${BrowserScriptLoader.agentWorldBody()}"
}

private fun HeadlessBrowserEngine.awaitIsolatedReplyProxy(
    session: BrowserSession,
    maxWaitMs: Long = 400L,
): androidx.webkit.JavaScriptReplyProxy? {
    if (!session.supportsIsolatedWorld) return null
    session.isolatedReplyProxy.get()?.let { return it }
    if (isMainThread()) return null
    val url = session.currentUrl
    if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return null
    val latch = CountDownLatch(1)
    session.isolatedWorldReadyLatch.set(latch)
    session.isolatedReplyProxy.get()?.let {
        session.isolatedWorldReadyLatch.compareAndSet(latch, null)
        return it
    }
    runCatching { latch.await(maxWaitMs, TimeUnit.MILLISECONDS) }
    session.isolatedWorldReadyLatch.compareAndSet(latch, null)
    return session.isolatedReplyProxy.get()
}

internal fun HeadlessBrowserEngine.evalInternalJsSync(
    session: BrowserSession,
    script: String,
    timeoutMs: Long,
): String {
    requireBackgroundThread("evalInternalJsSync")
    if (timeoutMs <= 0L || session.destroyed || session.renderProcessGone) return "null"
    val deadlineMs = System.currentTimeMillis() + timeoutMs
    for (attempt in 0..1) {
        val rem = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)
        if (rem <= 0L || session.destroyed || session.renderProcessGone) return "null"
        val proxy = awaitIsolatedReplyProxy(session, if (attempt == 0) 400L else 500L)
        if (proxy == null) return evalJsSync(session, script, rem)
        val latch = CountDownLatch(1)
        val out = AtomicReference("null")
        val failed = AtomicBoolean(false)
        val frameDestroyed = AtomicBoolean(false)
        mainHandler.post {
            if (session.destroyed || session.renderProcessGone) {
                latch.countDown()
                return@post
            }
            runCatching {
                proxy.executeJavaScript(
                    script,
                    object : WebViewOutcomeReceiver<String, JavaScriptExecutionException> {
                        override fun onResult(result: String?) {
                            out.set(result ?: "null")
                            latch.countDown()
                        }

                        override fun onError(error: JavaScriptExecutionException) {
                            if (error.errorType == JavaScriptExecutionException.ERROR_FRAME_DESTROYED) {
                                session.isolatedReplyProxy.compareAndSet(proxy, null)
                                frameDestroyed.set(true)
                            }
                            failed.set(true)
                            latch.countDown()
                        }
                    },
                )
            }.onFailure {
                failed.set(true)
                latch.countDown()
            }
        }
        latch.await(rem, TimeUnit.MILLISECONDS)
        if (!failed.get()) return out.get()
        if (frameDestroyed.get() && attempt == 0 && !session.destroyed && !session.renderProcessGone) {
            continue
        }
        if (!session.destroyed && !session.renderProcessGone) {
            val fallbackRem = (deadlineMs - System.currentTimeMillis()).coerceIn(500L, 3_000L)
            return evalJsSync(session, script, fallbackRem)
        }
        return "null"
    }
    return "null"
}

internal fun HeadlessBrowserEngine.evalInternalJsFireAndForget(
    session: BrowserSession,
    script: String,
    onFailure: (() -> Unit)? = null,
) {
    val proxy = awaitIsolatedReplyProxy(session)
    mainHandler.post {
        if (session.destroyed || session.renderProcessGone) {
            onFailure?.invoke()
            return@post
        }
        if (proxy != null) {
            val res = runCatching {
                proxy.executeJavaScript(
                    script,
                    object : WebViewOutcomeReceiver<String, JavaScriptExecutionException> {
                        override fun onResult(result: String?) = Unit
                        override fun onError(error: JavaScriptExecutionException) {
                            if (error.errorType == JavaScriptExecutionException.ERROR_FRAME_DESTROYED) {
                                session.isolatedReplyProxy.compareAndSet(proxy, null)
                            }
                            runCatching { session.webView.evaluateJavascript(script, null) }
                                .onFailure { onFailure?.invoke() }
                        }
                    },
                )
            }
            if (res.isFailure) {
                runCatching { session.webView.evaluateJavascript(script, null) }
                    .onFailure { onFailure?.invoke() }
            }
        } else {
            runCatching { session.webView.evaluateJavascript(script, null) }
                .onFailure { onFailure?.invoke() }
        }
    }
}

private fun buildResidentBootJs(session: BrowserSession): String =
    buildBrowserIsolatedWorldInitScript(
        bridgeName = HeadlessBrowserEngine.WEB_MSG_BRIDGE_NAME,
        secret = session.msgBridge.secret,
        eventChannel = if (session.supportsIsolatedWorld) session.customEventChannel else null,
        binary = session.supportsBinaryWebMessage,
    )

/**
 * Invokes a synchronous operation on the pre-compiled resident `__piAgent` engine (~60B IPC).
 * Automatically bootstraps `agent_world.js` once if running on `about:blank`, `data:`, or an older
 * WebView that does not support `INJECTION_EVENT_DOCUMENT_START` in an isolated world.
 */
internal fun HeadlessBrowserEngine.callAgentOp(
    session: BrowserSession,
    op: String,
    args: JSONObject = JSONObject(),
    timeoutMs: Long = 8_000L,
): JSONObject {
    requireBackgroundThread("callAgentOp:$op")
    if (timeoutMs <= 0L || session.destroyed || session.renderProcessGone) return JSONObject()
    val opQ = JSONObject.quote(op)
    val argsJson = args.toString()
    val fastCall = "globalThis.__piAgent ? __piAgent.exec($opQ, $argsJson) : '\"__NO_AGENT__\"'"
    var raw = evalInternalJsSync(session, fastCall, timeoutMs)
    if (raw == "\"__NO_AGENT__\"" || raw == "\"\\\"__NO_AGENT__\\\"\"" || raw == "null") {
        // Lazy one-time resident injection (about:blank, data:, or early race before document_start).
        val bootScript = "(() => {\n${buildResidentBootJs(session)}\nreturn globalThis.__piAgent ? __piAgent.exec($opQ, $argsJson) : '{}';\n})()"
        raw = evalInternalJsSync(session, bootScript, timeoutMs)
    }
    return parseJson(raw)
}

/**
 * Invokes an async (Promise-returning) operation on the pre-compiled resident `__piAgent` engine
 * (`click`, `type`, `drag`, `wait`, `smartSettle`), returning the settled result via [MsgBridge]
 * with zero polling and zero `eval`/`new Function`.
 */
private fun HeadlessBrowserEngine.callAgentOpAsyncViaPoll(
    session: BrowserSession,
    op: String,
    args: JSONObject,
    timeoutMs: Long,
): JSONObject {
    val deadlineMs = System.currentTimeMillis() + timeoutMs
    val token = "slot_${System.nanoTime()}"
    val opQ = JSONObject.quote(op)
    val tokQ = JSONObject.quote(token)
    val argsJson = args.toString()
    val startJs = "globalThis.__piAgent ? __piAgent.execAsyncSlot($tokQ, $opQ, $argsJson) : '__NO_AGENT__'"
    var started = evalJsSync(session, startJs, timeoutMs.coerceAtMost(3_000L))
    if (started == "\"__NO_AGENT__\"" || started == "__NO_AGENT__" || started == "null") {
        val bootJs = "(() => {\n${buildResidentBootJs(session)}\nreturn globalThis.__piAgent ? __piAgent.execAsyncSlot($tokQ, $opQ, $argsJson) : '{}';\n})()"
        started = evalJsSync(session, bootJs, timeoutMs.coerceAtMost(3_000L))
    }
    if (started != "\"__pi_slot_started__\"" && started != "__pi_slot_started__") {
        return parseJson(started)
    }
    val pollJs = "globalThis.__piAgent ? __piAgent.pollAsyncSlot($tokQ) : '__pi_slot_missing__'"
    while (System.currentTimeMillis() < deadlineMs && !session.destroyed && !session.renderProcessGone) {
        val rem = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(100L)
        val polled = evalJsSync(session, pollJs, rem.coerceAtMost(2_000L))
        when (polled) {
            "\"__pi_slot_pending__\"", "__pi_slot_pending__" -> {
                if (!awaitSessionPause(session, 25L)) return JSONObject()
            }
            "\"__pi_slot_missing__\"", "__pi_slot_missing__", "null" -> {
                return JSONObject().put("navigated", true)
            }
            else -> return parseJson(polled)
        }
    }
    return JSONObject().put("error", "浏览器操作执行超时（${timeoutMs}ms）。")
}

internal fun HeadlessBrowserEngine.callAgentOpAsync(
    session: BrowserSession,
    op: String,
    args: JSONObject = JSONObject(),
    timeoutMs: Long = 10_000L,
): JSONObject {
    requireBackgroundThread("callAgentOpAsync:$op")
    if (timeoutMs <= 0L || session.destroyed || session.renderProcessGone) return JSONObject()
    if (!session.supportsWebMessageForCurrentOrigin()) {
        return callAgentOpAsyncViaPoll(session, op, args, timeoutMs)
    }
    val deadlineMs = System.currentTimeMillis() + timeoutMs
    val opQ = JSONObject.quote(op)
    val argsJson = args.toString()

    for (attempt in 0..1) {
        val rem = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)
        if (rem <= 0L || session.destroyed || session.renderProcessGone) break
        val proxy = awaitIsolatedReplyProxy(session, if (attempt == 0) 400L else 500L)
        // If isolated world is configured (WebMessageListener bound ONLY to isolated world) and proxy
        // is still unavailable after waiting, fall back to promise-slot polling so we never hang!
        if (session.supportsIsolatedWorld && proxy == null) {
            return callAgentOpAsyncViaPoll(session, op, args, rem)
        }
        val (token, latch, valueRef) = session.msgBridge.register()
        val tokQ = JSONObject.quote(token)
        val fastCall = "globalThis.__piAgent ? __piAgent.execAsync($tokQ, $opQ, $argsJson) : '__NO_AGENT__'"
        val frameDestroyed = AtomicBoolean(false)
        try {
            mainHandler.post {
                if (session.destroyed || session.renderProcessGone) {
                    latch.countDown()
                    return@post
                }
                val handleResult: (String?) -> Unit = { rv ->
                    when {
                        rv == "\"__pi_async_pending__\"" || rv == "__pi_async_pending__" -> Unit
                        rv == "\"__NO_AGENT__\"" || rv == "__NO_AGENT__" || rv == "null" -> {
                            val bootJs = "(() => {\n${buildResidentBootJs(session)}\nreturn globalThis.__piAgent ? __piAgent.execAsync($tokQ, $opQ, $argsJson) : '{}';\n})()"
                            if (proxy != null) {
                                runCatching {
                                    proxy.executeJavaScript(
                                        bootJs,
                                        object : WebViewOutcomeReceiver<String, JavaScriptExecutionException> {
                                            override fun onResult(r2: String?) {
                                                if (r2 != "\"__pi_async_pending__\"" && r2 != "__pi_async_pending__") {
                                                    valueRef.set(r2 ?: "{}")
                                                    latch.countDown()
                                                }
                                            }
                                            override fun onError(e: JavaScriptExecutionException) {
                                                if (e.errorType == JavaScriptExecutionException.ERROR_FRAME_DESTROYED) {
                                                    session.isolatedReplyProxy.compareAndSet(proxy, null)
                                                    frameDestroyed.set(true)
                                                }
                                                latch.countDown()
                                            }
                                        },
                                    )
                                }.onFailure { latch.countDown() }
                            } else {
                                runCatching {
                                    session.webView.evaluateJavascript(bootJs) { r2 ->
                                        if (r2 != "\"__pi_async_pending__\"" && r2 != "__pi_async_pending__") {
                                            valueRef.set(r2 ?: "{}")
                                            latch.countDown()
                                        }
                                    }
                                }.onFailure { latch.countDown() }
                            }
                        }
                        else -> {
                            valueRef.set(rv ?: "{}")
                            latch.countDown()
                        }
                    }
                }
                if (proxy != null) {
                    runCatching {
                        proxy.executeJavaScript(
                            fastCall,
                            object : WebViewOutcomeReceiver<String, JavaScriptExecutionException> {
                                override fun onResult(result: String?) = handleResult(result)
                                override fun onError(error: JavaScriptExecutionException) {
                                    if (error.errorType == JavaScriptExecutionException.ERROR_FRAME_DESTROYED) {
                                        session.isolatedReplyProxy.compareAndSet(proxy, null)
                                        frameDestroyed.set(true)
                                        latch.countDown()
                                        return
                                    }
                                    // Non-navigation execution failure: relay via main world with CustomEvent fallback.
                                    val bootJs = "(() => {\n${buildResidentBootJs(session)}\nreturn globalThis.__piAgent ? __piAgent.execAsync($tokQ, $opQ, $argsJson) : '{}';\n})()"
                                    runCatching {
                                        session.webView.evaluateJavascript(bootJs) { r2 ->
                                            if (r2 != "\"__pi_async_pending__\"" && r2 != "__pi_async_pending__") {
                                                valueRef.set(r2 ?: "{}")
                                                latch.countDown()
                                            }
                                        }
                                    }.onFailure { latch.countDown() }
                                }
                            },
                        )
                    }.onFailure { latch.countDown() }
                } else {
                    runCatching {
                        session.webView.evaluateJavascript(fastCall) { rv -> handleResult(rv) }
                    }.onFailure { latch.countDown() }
                }
            }
            val done = latch.await(rem, TimeUnit.MILLISECONDS)
            if (frameDestroyed.get() && attempt == 0 && !session.destroyed && !session.renderProcessGone) {
                continue
            }
            return if (!done) {
                JSONObject().put("error", "浏览器操作执行超时（${timeoutMs}ms）。")
            } else {
                parseJson(valueRef.get())
            }
        } finally {
            session.msgBridge.remove(token)
        }
    }
    return JSONObject().put("error", "浏览器操作执行超时（${timeoutMs}ms）。")
}

internal fun HeadlessBrowserEngine.callAgentOpFireAndForget(
    session: BrowserSession,
    op: String,
    args: JSONObject = JSONObject(),
) {
    val opQ = JSONObject.quote(op)
    val argsJson = args.toString()
    val js = if (session.supportsIsolatedWorld && session.isolatedReplyProxy.get() != null) {
        "if (globalThis.__piAgent) { __piAgent.exec($opQ, $argsJson); }"
    } else {
        "(() => { if (!globalThis.__piAgent) { ${buildResidentBootJs(session)} } if (globalThis.__piAgent) { __piAgent.exec($opQ, $argsJson); } })()"
    }
    evalInternalJsFireAndForget(session, js)
}

// ------------------------------------------------ High-Level Engine Operations ----

internal fun HeadlessBrowserEngine.runInteractiveSnapshot(
    session: BrowserSession,
    maxElements: Int,
    maxChars: Int,
    scope: String,
    selector: String?,
    query: String?,
    drawSomBadges: Boolean,
    includeElementsJson: Boolean,
    roleFilter: String? = null,
    includeOccluded: Boolean = false,
): JSONObject {
    val nextEpoch = session.snapshotEpoch.incrementAndGet()
    val args = JSONObject().apply {
        put("snapshotEpoch", nextEpoch)
        put("maxElements", maxElements)
        put("maxChars", maxChars)
        put("scope", scope)
        if (selector != null) put("selector", selector)
        if (query != null) put("query", query)
        if (!roleFilter.isNullOrBlank()) put("role", roleFilter)
        put("drawSomBadges", drawSomBadges)
        put("includeElementsJson", includeElementsJson)
        put("includeOccluded", includeOccluded)
    }
    return callAgentOp(session, "snapshot", args, timeoutMs = 10_000L)
}

internal fun HeadlessBrowserEngine.clearSomBadges(session: BrowserSession) {
    runCatching { callAgentOp(session, "clearSom", timeoutMs = 1_500L) }
}

internal fun HeadlessBrowserEngine.readPageMeta(session: BrowserSession): JSONObject =
    callAgentOp(session, "meta", timeoutMs = 3_000L)

internal fun HeadlessBrowserEngine.extractDom(
    session: BrowserSession,
    includeHtml: Boolean,
    maxLinks: Int,
    selector: String? = null,
    deadlineMs: Long? = null,
    mode: String = "markdown",
    maxChars: Int = 24_000,
): JSONObject {
    val timeoutMs = remainingBudgetMs(deadlineMs, 10_000L).coerceAtLeast(if (deadlineMs == null) 10_000L else 0L)
    if (timeoutMs <= 0L) return JSONObject()
    val args = JSONObject().apply {
        put("mode", mode.trim().lowercase().ifEmpty { "markdown" })
        put("includeHtml", includeHtml)
        put("maxLinks", maxLinks)
        put("maxChars", maxChars)
        if (selector != null) put("selector", selector)
    }
    return callAgentOp(session, "extract", args, timeoutMs = timeoutMs)
}

internal fun HeadlessBrowserEngine.waitSmartSettle(
    session: BrowserSession,
    maxSettleMs: Long = 280L,
    quietMs: Long = 75L,
    deadlineMs: Long? = null,
) {
    if (session.destroyed || session.renderProcessGone) return
    val cappedMax = if (deadlineMs != null) {
        remainingBudgetMs(deadlineMs, maxSettleMs)
    } else {
        maxSettleMs
    }
    if (cappedMax <= 0L) return
    if (!session.supportsWebMessageListener) {
        awaitSessionPause(session, cappedMax.coerceAtMost(40L))
        return
    }
    callAgentOpAsync(
        session = session,
        op = "smartSettle",
        args = JSONObject().put("maxSettleMs", cappedMax).put("quietMs", quietMs.coerceAtMost(cappedMax)),
        timeoutMs = cappedMax + 220L,
    )
}

internal fun HeadlessBrowserEngine.waitRafSettle(session: BrowserSession) {
    waitSmartSettle(session, maxSettleMs = 120L, quietMs = 34L)
}

internal fun HeadlessBrowserEngine.recentConsoleIssues(session: BrowserSession): JSONArray = synchronized(session.consoleLog) {
    val issues = session.consoleLog
        .filter {
            val lvl = it.optString("level").lowercase()
            lvl == "error" || lvl == "warning"
        }
        .takeLast(20)
    JSONArray(issues)
}

internal fun HeadlessBrowserEngine.recentDialogs(session: BrowserSession): JSONArray = synchronized(session.dialogLog) {
    JSONArray(session.dialogLog.toList().takeLast(10))
}

// ------------------------------------------------ Capture & Visual State Sync ----

internal fun <T> HeadlessBrowserEngine.withFullViewportCaptureScope(
    session: BrowserSession,
    block: (useOffscreenCapture: Boolean) -> T,
): T {
    if (isMainThread() || session.destroyed || session.renderProcessGone) {
        return block(false)
    }
    val sizeRef = AtomicReference(0 to 0)
    val probeLatch = CountDownLatch(1)
    mainHandler.post {
        try {
            if (!session.destroyed && !session.renderProcessGone) {
                sizeRef.set(session.webView.width to session.webView.height)
            }
        } finally {
            probeLatch.countDown()
        }
    }
    probeLatch.await(1_000L, TimeUnit.MILLISECONDS)
    val (wvW, wvH) = sizeRef.get()
    val hasVd = session.hardware &&
        session.virtualDisplay != null &&
        session.headlessContainer != null &&
        session.presentation != null &&
        session.imageReader != null
    val useOffscreen = shouldUseOffscreenFullViewportCapture(
        isHeaded = session.isHeaded,
        hasVirtualDisplay = hasVd,
        userTakeover = userTakeover,
        hasPendingUserRequest = pendingUserRequestHolder != null,
        overlayMode = overlayMode,
        currentViewWidth = wvW,
        currentViewHeight = wvH,
        targetWidth = session.width,
        targetHeight = session.height,
    )
    if (!useOffscreen) return block(false)

    val freezeBmp = captureHeadedPixelCopy(session)
    val savedHostRef = AtomicReference<FrameLayout?>(null)
    val placeholderRef = AtomicReference<ImageView?>(null)
    val movedToOffscreen = AtomicBoolean(false)
    val moveLatch = CountDownLatch(1)
    mainHandler.post {
        try {
            val headlessBox = session.headlessContainer
            val presentation = session.presentation
            if (!session.destroyed && !session.renderProcessGone && session.isHeaded && headlessBox != null && presentation != null) {
                val wv = session.webView
                val host = session.attachedHostContainer?.get()
                savedHostRef.set(host)
                if (session.desktopMode) restoreHeadedViewportOverrideOnMain(session)
                (wv.parent as? ViewGroup)?.removeView(wv)
                if (host != null && freezeBmp != null && !freezeBmp.isRecycled) {
                    val iv = ImageView(host.context).apply {
                        setImageBitmap(freezeBmp)
                        scaleType = ImageView.ScaleType.FIT_XY
                    }
                    host.removeAllViews()
                    host.addView(
                        iv,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )
                    placeholderRef.set(iv)
                }
                synchronized(session.readerLock) {
                    session.lastHardwareFrame.getAndSet(null)?.let { old ->
                        runCatching { if (!old.isRecycled) old.recycle() }
                    }
                }
                session.contextWrapper.baseContext = session.headlessContext
                wv.settings.apply {
                    useWideViewPort = false
                    loadWithOverviewMode = false
                }
                wv.setInitialScale(0)
                headlessBox.removeAllViews()
                headlessBox.addView(wv, FrameLayout.LayoutParams(session.width, session.height))
                runCatching { presentation.show() }
                runCatching {
                    wv.onResume()
                    wv.resumeTimers()
                    wv.invalidate()
                }
                movedToOffscreen.set(true)
            }
        } finally {
            moveLatch.countDown()
        }
    }
    moveLatch.await(2_000L, TimeUnit.MILLISECONDS)
    if (!movedToOffscreen.get()) {
        freezeBmp?.let { if (!it.isRecycled) runCatching { it.recycle() } }
        return block(false)
    }

    return try {
        waitRafSettle(session)
        awaitVisualStateCommit(session, 900L)
        block(true)
    } finally {
        val restoreLatch = CountDownLatch(1)
        mainHandler.post {
            try {
                runCatching { session.presentation?.hide() }
                val wv = session.webView
                val placeholder = placeholderRef.get()
                if (!session.destroyed && !session.renderProcessGone && session.isHeaded) {
                    val restoreHost = session.attachedHostContainer?.get() ?: savedHostRef.get()
                    if (restoreHost != null && restoreHost.isAttachedToWindow) {
                        (wv.parent as? ViewGroup)?.removeView(wv)
                        val activity = PiActivityTracker.currentActivity()
                        if (activity != null) {
                            session.contextWrapper.baseContext = activity
                        }
                        wv.settings.apply {
                            useWideViewPort = true
                            loadWithOverviewMode = true
                        }
                        wv.setInitialScale(0)
                        restoreHost.removeAllViews()
                        restoreHost.addView(
                            wv,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            ),
                        )
                        runCatching {
                            wv.onResume()
                            wv.resumeTimers()
                            wv.invalidate()
                        }
                        if (session.desktopMode) {
                            applyHeadedViewportOverrideOnMain(session)
                        }
                    } else if (placeholder != null) {
                        (placeholder.parent as? ViewGroup)?.removeView(placeholder)
                    }
                } else if (placeholder != null) {
                    (placeholder.parent as? ViewGroup)?.removeView(placeholder)
                }
            } finally {
                freezeBmp?.let { if (!it.isRecycled) runCatching { it.recycle() } }
                restoreLatch.countDown()
            }
        }
        restoreLatch.await(2_000L, TimeUnit.MILLISECONDS)
    }
}

internal fun HeadlessBrowserEngine.captureFullPageBitmap(
    session: BrowserSession,
    maxHeightPx: Int,
    forceOffscreen: Boolean = false,
): FullPageCapture {
    requireBackgroundThread("captureFullPageBitmap")
    val metrics = readPageMeta(session)
    val scrollH = metrics.optDouble("scrollH", session.height.toDouble())
    val viewH = metrics.optDouble("vh", session.height.toDouble()).coerceAtLeast(1.0)
    val origScrollY = metrics.optInt("scrollY", 0)
    val useHeadedDims = session.isHeaded && !forceOffscreen
    val tileW = if (useHeadedDims) session.webView.width.takeIf { it > 0 } ?: session.width else session.width
    val tileH = if (useHeadedDims) session.webView.height.takeIf { it > 0 } ?: session.height else session.height
    val scale = tileH.toDouble() / viewH
    val fullScrollHeightPx = Math.round(scrollH * scale).toInt().coerceAtLeast(tileH)
    val targetHeightPx = fullScrollHeightPx.coerceIn(tileH, maxHeightPx.coerceAtLeast(tileH))
    val truncated = fullScrollHeightPx > targetHeightPx
    if (targetHeightPx <= tileH) {
        val single = captureSessionBitmap(session, forceOffscreen = forceOffscreen)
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
            val scrolled = callAgentOp(session, "scrollToY", JSONObject().put("y", targetCssY), timeoutMs = 3_000L)
            val actualCssY = scrolled.optDouble("scrollY", targetCssY.toDouble())
            val actualYPx = Math.round(actualCssY * scale).toInt().coerceIn(0, (targetHeightPx - 1).coerceAtLeast(0))
            waitRafSettle(session)
            val tileRes = captureSessionBitmap(session, softwareScrollOffsetY = actualYPx, forceOffscreen = forceOffscreen)
            lastMethod = tileRes.method
            val tile = tileRes.bitmap
            try {
                val remainingPx = targetHeightPx - yPx
                val drawW = minOf(tile.width, tileW)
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
        runCatching { callAgentOp(session, "scrollToY", JSONObject().put("y", origScrollY), timeoutMs = 2_000L) }
        if (!succeeded) fullBmp.recycle()
    }
}

internal fun HeadlessBrowserEngine.awaitVisualStateCommit(session: BrowserSession, timeoutMs: Long = 1_500L) {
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
                object : android.webkit.WebView.VisualStateCallback() {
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

internal fun HeadlessBrowserEngine.captureHeadedPixelCopy(session: BrowserSession): Bitmap? {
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

internal fun HeadlessBrowserEngine.captureSessionBitmap(
    session: BrowserSession,
    softwareScrollOffsetY: Int? = null,
    forceOffscreen: Boolean = false,
): CaptureBitmapResult {
    if (session.isHeaded && !forceOffscreen && !isMainThread()) {
        waitRafSettle(session)
        awaitVisualStateCommit(session, 1_000L)
        captureHeadedPixelCopy(session)?.let { gpuBmp ->
            return CaptureBitmapResult(gpuBmp, "pixel_copy")
        }
    }

    if ((!session.isHeaded || forceOffscreen) && session.hardware && session.virtualDisplay != null && session.imageReader != null) {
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
            val captured = session.lastHardwareFrame.getAndSet(null)
            if (captured != null && !captured.isRecycled && !session.destroyed && !session.renderProcessGone) {
                if (captured.width == session.width && captured.height == session.height) {
                    return CaptureBitmapResult(captured, "virtual_display")
                }
                val copy = Bitmap.createBitmap(session.width, session.height, Bitmap.Config.ARGB_8888)
                val c = Canvas(copy)
                c.drawBitmap(captured, Rect(0, 0, captured.width, captured.height), Rect(0, 0, session.width, session.height), null)
                runCatching { captured.recycle() }
                return CaptureBitmapResult(copy, "virtual_display")
            }
        }
    }

    awaitVisualStateCommit(session)
    val useHeadedDims = session.isHeaded && !forceOffscreen
    val targetW = if (useHeadedDims) session.webView.width.takeIf { it > 0 } ?: session.width else session.width
    val targetH = if (useHeadedDims) session.webView.height.takeIf { it > 0 } ?: session.height else session.height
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

internal fun HeadlessBrowserEngine.imageToBitmap(img: Image): Bitmap {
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

// ------------------------------------------------ Cookies & Main-World User Eval ----

internal fun HeadlessBrowserEngine.mergeCookieSpec(spec: JSONObject): JSONObject? {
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

internal fun HeadlessBrowserEngine.applyCookies(
    cm: android.webkit.CookieManager,
    spec: JSONObject?,
    defaultUrl: String,
    deadlineMs: Long?,
) {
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

internal fun HeadlessBrowserEngine.evalJsSync(session: BrowserSession, script: String, timeoutMs: Long): String {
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
 * Evaluates user JS (`action="eval"`) in the page's MAIN world AND awaits Promises without
 * `new Function`/`eval` (strict CSP safe). Relays async results via the per-session random
 * `CustomEvent` channel when isolated world is active so zero `window.__pi*` globals exist.
 */
internal fun HeadlessBrowserEngine.evalJsAsyncAware(session: BrowserSession, script: String, timeoutMs: Long): String {
    requireBackgroundThread("evalJsAsyncAware")
    if (timeoutMs <= 0L || session.destroyed || session.renderProcessGone) return "null"
    if (!session.supportsWebMessageForCurrentOrigin()) {
        return evalJsSync(session, script, timeoutMs)
    }
    val isolatedProxy = if (session.supportsIsolatedWorld) awaitIsolatedReplyProxy(session, 400L) else null
    if (session.supportsIsolatedWorld && isolatedProxy == null) {
        return evalJsSync(session, script, timeoutMs)
    }
    val channel = if (session.supportsIsolatedWorld) session.customEventChannel else null
    val (token, latch, valueRef) = session.msgBridge.register()
    val trimmedExpr = script.trimEnd().removeSuffix(";").trimEnd()
    val exprWrapper = buildCspSafeAsyncEvalWrapper(
        bridgeName = WEB_MSG_BRIDGE_NAME,
        secret = session.msgBridge.secret,
        token = token,
        bodyJs = "return (\n$trimmedExpr\n);",
        eventChannel = channel,
    )
    val hasReturnOrAwait = Regex("""\b(return|await)\b""").containsMatchIn(script)
    val stmtWrapper = buildCspSafeAsyncEvalWrapper(
        bridgeName = WEB_MSG_BRIDGE_NAME,
        secret = session.msgBridge.secret,
        token = token,
        bodyJs = script,
        eventChannel = channel,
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

internal fun HeadlessBrowserEngine.decodeJsValue(raw: String): Any {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed == "null" || trimmed == "undefined") return JSONObject.NULL
    return runCatching {
        JSONTokener(trimmed).nextValue() ?: JSONObject.NULL
    }.getOrElse { trimmed }
}

internal fun HeadlessBrowserEngine.parseJson(raw: String): JSONObject {
    val decoded = decodeJsValue(raw)
    return when (decoded) {
        is JSONObject -> decoded
        is String -> runCatching { JSONObject(decoded) }.getOrDefault(JSONObject())
        else -> JSONObject()
    }
}

internal fun HeadlessBrowserEngine.parseHeaders(obj: JSONObject?): Map<String, String> {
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

internal fun HeadlessBrowserEngine.parseStringList(arr: JSONArray?): List<String> {
    if (arr == null || arr.length() == 0) return emptyList()
    val out = ArrayList<String>(arr.length())
    for (i in 0 until arr.length()) {
        val s = arr.optString(i).trim().lowercase()
        if (s.isNotEmpty()) out.add(s)
    }
    return out
}

internal fun HeadlessBrowserEngine.buildCspSafeAsyncEvalWrapper(
    bridgeName: String,
    secret: String,
    token: String,
    bodyJs: String,
    eventChannel: String? = null,
): String {
    val secretJson = JSONObject.quote(secret)
    val tokenJson = JSONObject.quote(token)
    val postStmt = if (!eventChannel.isNullOrBlank()) {
        val chQ = JSONObject.quote(eventChannel)
        "document.dispatchEvent(new CustomEvent($chQ, { detail: JSON.stringify({ secret: $secretJson, token: $tokenJson, payload }) }));"
    } else {
        "if (window.$bridgeName && typeof window.$bridgeName.postMessage === 'function') { window.$bridgeName.postMessage(JSON.stringify({ secret: $secretJson, token: $tokenJson, payload })); }"
    }
    return """
        (() => {
          const __send = (payload) => { try { $postStmt } catch (_) {} };
          const __serialize = (v) => {
            if (v === undefined) return 'null';
            try { const s = JSON.stringify(v); return s === undefined ? 'null' : s; } catch (_) { return JSON.stringify(String(v)); }
          };
          (async () => {
            try {
              const __v = await (async () => { $bodyJs })();
              __send(__serialize(__v));
            } catch (__runErr) {
              __send(JSON.stringify({ error: String(__runErr && __runErr.message ? __runErr.message : __runErr) }));
            }
          })();
          return '__pi_async_pending__';
        })();
    """.trimIndent()
}
