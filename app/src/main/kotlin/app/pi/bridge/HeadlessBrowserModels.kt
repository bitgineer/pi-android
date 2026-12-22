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
import java.net.HttpURLConnection
import java.net.URI
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/** Internal session & capture models extracted from [HeadlessBrowserEngine]. */

internal class PendingUserRequestHolder(
    val info: BrowserUserRequest,
    val latch: CountDownLatch,
    val cancelled: AtomicBoolean = AtomicBoolean(false),
)

internal sealed class OpenTarget {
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

internal class NavWaiter(
    val generation: Long,
    val latch: CountDownLatch,
)

/**
 * Carries caller-specified target overrides (`outputPath`, `saveToPublicDownload`, `requestCwd`)
 * from a `web_browser(action="download")` call into the next intercepted download on the session
 * (including downloads fired in a blank `target="_blank"` popup tab spawned by that click).
 */
internal data class PendingDownloadTarget(
    val outputPath: String? = null,
    val saveToPublicDownload: Boolean = false,
    val requestCwd: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
)

/**
 * Active chunked WebMessage streaming transfer for `blob:` / in-page `fetch()` downloads.
 * Writes directly into `<targetFile>.part` with bounded ~1 MB peak RAM regardless of file size.
 */
internal class ActiveBlobStream(
    val transferId: String,
    val sessionId: String,
    val record: BrowserDownloadRecord,
    val targetFile: File,
    val partFile: File,
    val out: BufferedOutputStream,
    val saveToPublicDownload: Boolean,
    val maxBytes: Long,
    val startedAtMs: Long = System.currentTimeMillis(),
    @Volatile var lastUiPublishMs: Long = 0L,
)

internal data class BrowserDownloadRecord(
    val id: String,
    val sessionId: String,
    val url: String,
    @Volatile var filename: String,
    @Volatile var mimeType: String,
    @Volatile var bytes: Long = 0L,
    @Volatile var totalBytes: Long = -1L,
    @Volatile var speedBytesPerSec: Long = 0L,
    @Volatile var status: String = "downloading", // "downloading" | "completed" | "failed" | "cancelled"
    val target: String = "workspace", // AI-first unified primary storage: always "workspace" (optional public mirror via publicDownloadUri)
    @Volatile var guestPath: String? = null,
    @Volatile var hostPath: String? = null,
    @Volatile var contentUri: String? = null,
    @Volatile var publicDownloadUri: String? = null,
    @Volatile var error: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val doneLatch: CountDownLatch = CountDownLatch(1),
    val cancelled: AtomicBoolean = AtomicBoolean(false),
    @Volatile var activeConnection: HttpURLConnection? = null,
    @Volatile var activeTransferId: String? = null,
) {
    fun progressPercent(): Int {
        if (status == "completed") return 100
        val total = totalBytes
        if (total <= 0L) return -1
        return ((bytes.coerceAtLeast(0L) * 100L) / total).toInt().coerceIn(0, 100)
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("sessionId", sessionId)
        put("url", url)
        put("filename", filename)
        put("mimeType", mimeType)
        put("bytes", bytes)
        if (totalBytes >= 0L) put("totalBytes", totalBytes)
        val pct = progressPercent()
        if (pct >= 0) put("progressPercent", pct)
        if (speedBytesPerSec > 0L && status == "downloading") put("speedBytesPerSec", speedBytesPerSec)
        put("status", status)
        put("target", target)
        guestPath?.let { put("path", it) }
        hostPath?.let { put("hostPath", it) }
        contentUri?.let { put("contentUri", it) }
        publicDownloadUri?.let { put("publicDownloadUri", it) }
        error?.let { put("error", it) }
        put("ts", createdAtMs)
    }

    fun toUiNotice(): BrowserDownloadNotice = BrowserDownloadNotice(
        id = id,
        filename = filename,
        status = status,
        bytes = bytes,
        totalBytes = totalBytes,
        progressPercent = progressPercent(),
        speedBytesPerSec = if (status == "downloading") speedBytesPerSec else 0L,
        mimeType = mimeType,
        targetLabel = if (publicDownloadUri != null) "Download" else "workspace/downloads",
        contentUri = publicDownloadUri ?: contentUri,
        hostPath = hostPath,
        exportedToPublic = publicDownloadUri != null,
        error = error,
        ts = createdAtMs,
    )
}

internal data class BrowserRouteRule(
    val id: String,
    val pattern: String,
    val method: String? = null,
    val status: Int = 200,
    val contentType: String = "application/json",
    val body: String = "",
    val headers: Map<String, String> = emptyMap(),
    val abort: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("pattern", pattern)
        method?.let { put("method", it) }
        put("status", status)
        put("contentType", contentType)
        put("abort", abort)
        if (headers.isNotEmpty()) {
            val h = JSONObject()
            headers.forEach { (k, v) -> h.put(k, v) }
            put("headers", h)
        }
        if (!abort) put("bodyLength", body.length)
    }
}

internal data class BrowserDialogPolicy(
    val action: String = "accept", // "accept" | "dismiss"
    val promptText: String? = null,
    val persistent: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("action", action)
        promptText?.let { put("promptText", it) }
        put("persistent", persistent)
    }
}

internal class MsgBridge(val secret: String) {
    private val seq = AtomicLong(0L)
    private val pending = ConcurrentHashMap<String, Pair<CountDownLatch, AtomicReference<String>>>()
    @Volatile var eventHandler: ((JSONObject) -> Unit)? = null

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
        val kind = obj.optString("kind")
        if (kind.isNotEmpty()) {
            runCatching { eventHandler?.invoke(obj) }
            return
        }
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

internal class BrowserSession(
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
    val dialogLog: ArrayDeque<JSONObject> = ArrayDeque(HeadlessBrowserEngine.MAX_DIALOG_LOG),
    val downloads: ArrayDeque<BrowserDownloadRecord> = ArrayDeque(HeadlessBrowserEngine.MAX_DOWNLOAD_LOG),
    val routeRules: MutableList<BrowserRouteRule> = ArrayList(),
    val openedChildSessionIds: ArrayDeque<String> = ArrayDeque(16),
    val visitedOrigins: LinkedHashSet<String> = LinkedHashSet(),
    val extraHeaders: ConcurrentHashMap<String, String> = ConcurrentHashMap(),
    val activeBlobStreams: ConcurrentHashMap<String, ActiveBlobStream> = ConcurrentHashMap(),
    val networkReqSeq: AtomicLong = AtomicLong(0L),
    val opLock: ReentrantLock = ReentrantLock(),
    val readerLock: Any = Any(),
    val navGeneration: AtomicLong = AtomicLong(0L),
    val activeNav: AtomicReference<NavWaiter?> = AtomicReference(null),
    val pendingDownloadLatch: AtomicReference<CountDownLatch?> = AtomicReference(null),
    val pendingDownloadTarget: AtomicReference<PendingDownloadTarget?> = AtomicReference(null),
    val latestTriggeredDownload: AtomicReference<BrowserDownloadRecord?> = AtomicReference(null),
    val pendingUploadUris: AtomicReference<Array<Uri>?> = AtomicReference(null),
    val pendingUploadConsumedLatch: AtomicReference<CountDownLatch?> = AtomicReference(null),
    val dialogPolicy: AtomicReference<BrowserDialogPolicy?> = AtomicReference(null),
    @Volatile var parentSessionId: String? = null,
    @Volatile var userOpened: Boolean = false,
    @Volatile var stealth: Boolean = true,
    @Volatile var ignoreHttpsErrors: Boolean = false,
    @Volatile var offline: Boolean = false,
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
    @Volatile var runtimeInitScriptHandler: androidx.webkit.ScriptHandler? = null,
    @Volatile var lastScreenshotWidth: Int = 0,
    @Volatile var lastScreenshotHeight: Int = 0,
    @Volatile var lastViewportWidth: Int = 0,
    @Volatile var lastViewportHeight: Int = 0,
    @Volatile var lastSnapshotTree: String? = null,
    @Volatile var lastNetworkEventMs: Long = System.currentTimeMillis(),
    @Volatile var destroyed: Boolean = false,
    @Volatile var renderProcessGone: Boolean = false,
    val abortLatch: CountDownLatch = CountDownLatch(1),
) {
    fun touch() {
        lastUsedMs = System.currentTimeMillis()
    }

    fun recordVisitedOrigin(rawUrl: String?) {
        val trimmed = rawUrl?.trim().orEmpty()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) return
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return
        val scheme = uri.scheme?.lowercase() ?: return
        val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return
        val port = if (uri.port > 0 && !((scheme == "http" && uri.port == 80) || (scheme == "https" && uri.port == 443))) {
            ":${uri.port}"
        } else {
            ""
        }
        val origin = "$scheme://$host$port"
        synchronized(visitedOrigins) {
            if (visitedOrigins.size < 32) {
                visitedOrigins.add(origin)
            }
        }
    }

    fun cookieManager(): CookieManager = profile?.cookieManager ?: CookieManager.getInstance()

    fun cancelPendingNavigation() {
        activeNav.getAndSet(null)?.latch?.countDown()
        msgBridge.cancelAll()
        frameWaitLatch.getAndSet(null)?.countDown()
        pendingDownloadLatch.getAndSet(null)?.countDown()
        pendingDownloadTarget.set(null)
        pendingUploadConsumedLatch.getAndSet(null)?.countDown()
    }
}


internal data class CaptureBitmapResult(
    val bitmap: Bitmap,
    val method: String,
)

internal data class FullPageCapture(
    val bitmap: Bitmap,
    val truncated: Boolean,
    val scrollHeightPx: Int,
    val captureMethod: String,
)

