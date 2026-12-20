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

internal class MsgBridge(val secret: String) {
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
    @Volatile var lastSnapshotTree: String? = null,
    @Volatile var lastNetworkEventMs: Long = System.currentTimeMillis(),
    @Volatile var destroyed: Boolean = false,
    @Volatile var renderProcessGone: Boolean = false,
    val abortLatch: CountDownLatch = CountDownLatch(1),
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

