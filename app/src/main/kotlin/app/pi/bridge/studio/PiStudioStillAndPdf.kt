package app.pi.bridge.studio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.view.PixelCopy
import android.view.View
import android.view.ViewTreeObserver
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.OptIn
import androidx.exifinterface.media.ExifInterface
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.OverlaySettings
import androidx.media3.common.VideoCompositorSettings
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.Clock
import androidx.media3.common.util.Size as Media3Size
import android.graphics.Gainmap
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.inspector.frame.FrameExtractor
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultAssetLoaderFactory
import androidx.media3.transformer.DefaultAudioMixer
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import app.pi.PiActivityTracker
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import app.pi.bridge.MediaJobManager
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.WebViewLocalMediaResponder
import app.pi.bridge.WebViewPdfExporter
import app.pi.bridge.media.MediaAnalyzerEngine
import app.pi.bridge.media.PiMuxerFactory
import app.pi.ui.render.rich.svg.PiWebViewBootstrap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong


/**
 * Still-frame compositor, Blink layout auditor, and PDF exporter extracted from [PiStudioEngine].
 */
@OptIn(UnstableApi::class, ExperimentalApi::class)
internal object StudioStillAndPdfRenderer {

    private val UPSTREAM_AUDIT_ASSET_FILES: List<String> = listOf(
        "pi-media-v2/runtime/audits/motion-signature.browser.js",
        "pi-media-v2/runtime/audits/blank-span.browser.js",
        "pi-media-v2/runtime/audits/motion-sample.browser.js",
        "pi-media-v2/runtime/audits/layout-audit.browser.js",
        "pi-media-v2/runtime/audits/contrast-audit.browser.js",
    )

    @Volatile
    private var cachedAuditScriptsBundle: String? = null

    private fun loadUpstreamAuditScriptsBundle(context: Context): String {
        cachedAuditScriptsBundle?.let { return it }
        val built = buildString {
            for (assetPath in UPSTREAM_AUDIT_ASSET_FILES) {
                val src = runCatching {
                    context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
                }.getOrNull()
                if (!src.isNullOrBlank()) {
                    append("\n;try{\n")
                    append(src)
                    append("\n}catch(__piAuditLoadErr){}\n")
                }
            }
        }
        if (built.isNotEmpty()) cachedAuditScriptsBundle = built
        return built
    }

    /**
     * Real-Blink visual audit (zero Bitmap allocation, zero MediaCodec) for `studio check`.
     * Runs upstream HyperFrames' verbatim browser audit suite across sampled timestamps:
     *  - `layout-audit.browser.js`: text overflow, overlap, off-canvas clipping, collapsed boxes
     *  - `contrast-audit.browser.js`: WCAG 2.1 contrast ratio on opaque/solid backdrops
     *  - `blank-span.browser.js`: empty/blank stage frame detection
     *  - `motion-signature.browser.js`: frozen-motion detection across animated timelines
     */
    internal fun auditHtmlLayout(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        baseDir: File?,
    ): List<StudioTimelineIr.LintIssue> {
        val html = ir.assembledHtml ?: return emptyList()
        if (!PiStudioEngine.webViewSemaphore.tryAcquire(5, TimeUnit.SECONDS)) return emptyList()
        val mainHandler = Handler(Looper.getMainLooper())
        val callbackToken = Any()
        val disposed = AtomicBoolean(false)
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        val latch = CountDownLatch(1)
        val wvRef = AtomicReference<WebView?>(null)
        val resultJsonRef = AtomicReference<String?>(null)
        val startedAudit = AtomicBoolean(false)

        val authoredW = ir.authoredWidth.coerceIn(64, 4096)
        val authoredH = ir.authoredHeight.coerceIn(64, 4096)
        val sampleTimesMs = buildList {
            if (ir.sceneSlots.isNotEmpty()) {
                for (slot in ir.sceneSlots.take(4)) {
                    val mid = slot.startMs + (slot.durationMs / 2L).coerceAtLeast(150L)
                    add(mid.coerceIn(0L, max(0L, ir.durationMs - 50L)))
                }
            } else {
                val dur = ir.durationMs.coerceAtLeast(200L)
                add((dur * 0.25).toLong())
                if (dur >= 1500L) add((dur * 0.55).toLong())
                if (dur >= 3000L) add((dur * 0.85).toLong())
            }
        }.distinct().take(4)

        val stripped = StudioTimelineIr.stripManagedMediaSrcForOverlay(
            html = html,
            stripVideo = ir.videoClips.isNotEmpty(),
            stripAudio = true,
        )
        val prepared = StudioGpuEffects.injectDeterministicClockShim(
            html = stripped,
            authoredW = authoredW,
            authoredH = authoredH,
            renderW = authoredW,
            renderH = authoredH,
            transparentBg = ir.videoClips.isNotEmpty(),
            disableWillChange = true,
        )
        val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"
        val upstreamScripts = loadUpstreamAuditScriptsBundle(context)
        val expectMotion = !ir.htmlIsStaticPromotable && ir.durationMs >= 1500L && ir.videoClips.isEmpty()

        fun postMainDelayed(delayMs: Long, block: () -> Unit) {
            if (disposed.get()) return
            val msg = Message.obtain(mainHandler) {
                if (!disposed.get()) block()
            }
            msg.obj = callbackToken
            mainHandler.sendMessageDelayed(msg, delayMs.coerceAtLeast(0L))
        }

        val auditJs = """
            (function(){
              $upstreamScripts
              var W = $authoredW, H = $authoredH;
              var times = ${JSONArray(sampleTimesMs)};
              var expectMotion = $expectMotion;
              var hasVideoOverlay = ${ir.videoClips.isNotEmpty()};
              var issues = [];
              var seen = {};
              var signatures = [];
              var blankCount = 0;

              function labelOf(el){
                if (el.id) return '#' + el.id;
                var cls = (typeof el.className === 'string' ? el.className.trim() : '');
                if (cls) return el.tagName.toLowerCase() + '.' + cls.split(/\s+/).slice(0,2).join('.');
                return el.tagName.toLowerCase();
              }
              function hasDirectText(el){
                for (var n = el.firstChild; n; n = n.nextSibling) {
                  if (n.nodeType === 3 && n.nodeValue && n.nodeValue.trim().length > 0) return true;
                }
                return false;
              }
              function srgbToLin(c){
                var v = c / 255;
                return v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
              }
              function relLum(rgb){
                return 0.2126 * srgbToLin(rgb[0]) + 0.7152 * srgbToLin(rgb[1]) + 0.0722 * srgbToLin(rgb[2]);
              }
              function blendOver(fg, bg){
                var a = (fg.length >= 4 && typeof fg[3] === 'number') ? fg[3] : 1;
                return [
                  fg[0] * a + bg[0] * (1 - a),
                  fg[1] * a + bg[1] * (1 - a),
                  fg[2] * a + bg[2] * (1 - a)
                ];
              }
              function contrastRatio(fg, bg){
                var comp = blendOver(fg, bg);
                var l1 = relLum(comp), l2 = relLum(bg);
                var hi = Math.max(l1, l2), lo = Math.min(l1, l2);
                return (hi + 0.05) / (lo + 0.05);
              }

              for (var ti = 0; ti < times.length; ti++) {
                var tMs = times[ti];
                var tSec = tMs / 1000;
                try { if (window.__piStudioSeek) window.__piStudioSeek(tMs); } catch(e){}
                try { if (document.body) void document.body.offsetHeight; } catch(e){}

                // 1. Upstream official layout & overlap audit (layout-audit.browser.js)
                if (typeof window.__hyperframesLayoutAudit === 'function') {
                  try {
                    var upIssues = window.__hyperframesLayoutAudit({ time: tSec }) || [];
                    for (var ui = 0; ui < upIssues.length; ui++) {
                      var u = upIssues[ui];
                      if (!u || !u.code) continue;
                      var uSel = u.selector || u.containerSelector || 'element';
                      var uKey = 'up:' + u.code + ':' + uSel;
                      if (seen[uKey]) continue;
                      seen[uKey] = true;
                      issues.push({
                        severity: u.severity === 'error' ? 'error' : 'warning',
                        rule: String(u.code),
                        selector: String(uSel),
                        timeMs: tMs,
                        text: u.text ? String(u.text).slice(0, 32) : '',
                        message: u.message ? String(u.message) : '',
                        fixHint: u.fixHint ? String(u.fixHint) : ''
                      });
                    }
                  } catch(e){}
                }

                // 2. Upstream official WCAG contrast audit on opaque/solid backdrops (contrast-audit.browser.js)
                if (typeof window.__contrastAuditPrepare === 'function') {
                  try {
                    var cands = window.__contrastAuditPrepare() || [];
                    if (typeof window.__contrastAuditRestoreIfPending === 'function') {
                      window.__contrastAuditRestoreIfPending();
                    }
                    for (var ci = 0; ci < cands.length; ci++) {
                      var c = cands[ci];
                      var bg = c.ownBg || c.solidBg;
                      if (!bg || !c.fg || c.stroke) continue;
                      var ratio = contrastRatio(c.fg, bg);
                      var minRatio = c.large ? 3.0 : 4.5;
                      if (ratio < minRatio) {
                        var cKey = 'contrast:' + c.selector;
                        if (seen[cKey]) continue;
                        seen[cKey] = true;
                        issues.push({
                          severity: ratio < 2.2 ? 'error' : 'warning',
                          rule: 'contrast-low',
                          selector: String(c.selector || 'text'),
                          timeMs: tMs,
                          text: c.text ? String(c.text).slice(0, 32) : '',
                          ratio: Math.round(ratio * 100) / 100,
                          minRatio: minRatio
                        });
                      }
                    }
                  } catch(e) {
                    try { if (typeof window.__contrastAuditRestoreIfPending === 'function') window.__contrastAuditRestoreIfPending(); } catch(_){}
                  }
                }

                // 3. Upstream official blank-span empty stage check (blank-span.browser.js)
                if (!hasVideoOverlay && typeof window.__hyperframesEmptyStageColor === 'function') {
                  try {
                    var emptyColor = window.__hyperframesEmptyStageColor();
                    if (emptyColor !== null) {
                      blankCount++;
                      var bKey = 'blank:' + tMs;
                      if (!seen[bKey] && blankCount <= 2) {
                        seen[bKey] = true;
                        issues.push({
                          severity: 'warning',
                          rule: 'blank-span',
                          selector: 'stage',
                          timeMs: tMs,
                          text: ''
                        });
                      }
                    }
                  } catch(e){}
                }

                // 4. Upstream official motion-signature liveness check (motion-signature.browser.js)
                if (expectMotion && typeof window.__hyperframesLayoutGeometry === 'function') {
                  try {
                    var sig = String(window.__hyperframesLayoutGeometry() || '').split('\u001f')[0];
                    if (sig) signatures.push(sig);
                  } catch(e){}
                }

                // 5. Lightweight collapse/bounds guard (fallback when upstream script not present)
                var els = document.querySelectorAll('body *');
                for (var i = 0; i < els.length; i++) {
                  var el = els[i];
                  var tag = el.tagName;
                  if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'VIDEO' || tag === 'AUDIO' || tag === 'SOURCE' || tag === 'BR' || tag === 'LINK' || tag === 'META') continue;
                  if (!hasDirectText(el)) continue;
                  var cs = window.getComputedStyle(el);
                  if (!cs || cs.display === 'none' || cs.visibility === 'hidden') continue;
                  var op = parseFloat(cs.opacity);
                  if (!isNaN(op) && op < 0.2) continue;
                  var anc = el.parentElement;
                  var hiddenAnc = false;
                  while (anc && anc !== document.documentElement) {
                    var acs = window.getComputedStyle(anc);
                    if (acs && (acs.display === 'none' || acs.visibility === 'hidden' || parseFloat(acs.opacity) < 0.2)) {
                      hiddenAnc = true; break;
                    }
                    anc = anc.parentElement;
                  }
                  if (hiddenAnc) continue;
                  var r = el.getBoundingClientRect();
                  var lbl = labelOf(el);
                  var txt = (el.textContent || '').trim().slice(0, 24);
                  if (r.width < 1.5 || r.height < 1.5) {
                    var key = 'collapse:' + lbl;
                    if (!seen[key]) {
                      seen[key] = true;
                      issues.push({
                        severity: 'error',
                        rule: 'layout-collapsed-element',
                        selector: lbl,
                        timeMs: tMs,
                        text: txt,
                        width: Math.round(r.width * 10) / 10,
                        height: Math.round(r.height * 10) / 10
                      });
                    }
                    continue;
                  }
                  if (typeof window.__hyperframesLayoutAudit !== 'function') {
                    var ovLeft = r.left < -6 ? Math.round(-r.left) : 0;
                    var ovRight = r.right > W + 6 ? Math.round(r.right - W) : 0;
                    var ovTop = r.top < -6 ? Math.round(-r.top) : 0;
                    var ovBottom = r.bottom > H + 6 ? Math.round(r.bottom - H) : 0;
                    var maxOv = Math.max(ovLeft, ovRight, ovTop, ovBottom);
                    if (maxOv >= 6) {
                      var key2 = 'clip:' + lbl;
                      if (!seen[key2]) {
                        seen[key2] = true;
                        var severe = maxOv >= 16 || ovLeft >= r.width * 0.2 || ovRight >= r.width * 0.2 || ovTop >= r.height * 0.2 || ovBottom >= r.height * 0.2;
                        issues.push({
                          severity: severe ? 'error' : 'warning',
                          rule: 'element-clipped-out-of-bounds',
                          selector: lbl,
                          timeMs: tMs,
                          text: txt,
                          ovLeft: ovLeft,
                          ovRight: ovRight,
                          ovTop: ovTop,
                          ovBottom: ovBottom
                        });
                      }
                    }
                  }
                }
              }

              if (expectMotion && signatures.length >= 2) {
                var firstSig = signatures[0];
                var allSame = true;
                for (var si = 1; si < signatures.length; si++) {
                  if (signatures[si] !== firstSig) { allSame = false; break; }
                }
                if (allSame) {
                  issues.push({
                    severity: 'warning',
                    rule: 'frozen-motion',
                    selector: 'composition',
                    timeMs: times[times.length - 1],
                    text: ''
                  });
                }
              }

              return JSON.stringify(issues.slice(0, 16));
            })();
        """.trimIndent()

        try {
            postMainDelayed(0L) {
                try {
                    val wv = WebView(StudioGpuEffects.create160DpiContext(context)).apply {
                        setBackgroundColor(Color.TRANSPARENT)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.useWideViewPort = false
                        settings.loadWithOverviewMode = false
                        settings.cacheMode = WebSettings.LOAD_NO_CACHE
                        settings.textZoom = 100
                        setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                    }
                    wvRef.set(wv)
                    wv.measure(
                        View.MeasureSpec.makeMeasureSpec(authoredW, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(authoredH, View.MeasureSpec.EXACTLY),
                    )
                    wv.layout(0, 0, authoredW, authoredH)
                    StudioGpuEffects.applyDeterministicScale(wv)

                    fun runAuditOnce() {
                        if (!startedAudit.compareAndSet(false, true) || disposed.get()) return
                        wv.evaluateJavascript("(function(){try{window.__piStudioWaitReady&&window.__piStudioWaitReady();}catch(e){}})();") {
                            var tries = 0
                            fun pollReady() {
                                if (disposed.get()) return
                                if (tries >= 20) {
                                    wv.evaluateJavascript(auditJs) { res ->
                                        resultJsonRef.set(res)
                                        latch.countDown()
                                    }
                                    return
                                }
                                tries++
                                wv.evaluateJavascript("window.__piStudioAssetsReady === true ? '1' : '0'") { ready ->
                                    if (ready?.contains("1") == true) {
                                        wv.evaluateJavascript(auditJs) { res ->
                                            resultJsonRef.set(res)
                                            latch.countDown()
                                        }
                                    } else {
                                        postMainDelayed(30L) { pollReady() }
                                    }
                                }
                            }
                            postMainDelayed(20L) { pollReady() }
                        }
                    }

                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            val req = request ?: return null
                            return WebViewLocalMediaResponder.intercept(context, req, baseDir, allowLocalMedia = true, requestCwd = capturedCwd)
                        }

                        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                            if (view != null && wvRef.compareAndSet(view, null)) runCatching { view.destroy() }
                            latch.countDown()
                            return true
                        }

                        override fun onPageCommitVisible(view: WebView?, url: String?) {
                            postMainDelayed(800L) { runAuditOnce() }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            runAuditOnce()
                        }
                    }
                    wv.loadDataWithBaseURL(baseUrl, prepared, "text/html", "UTF-8", null)
                } catch (_: Throwable) {
                    latch.countDown()
                }
            }
            latch.await(8, TimeUnit.SECONDS)
        } finally {
            disposed.set(true)
            mainHandler.removeCallbacksAndMessages(callbackToken)
            val cleanLatch = CountDownLatch(1)
            mainHandler.post {
                runCatching {
                    wvRef.getAndSet(null)?.let { wv ->
                        wv.stopLoading()
                        wv.onPause()
                        wv.destroy()
                    }
                }
                cleanLatch.countDown()
            }
            cleanLatch.await(1000, TimeUnit.MILLISECONDS)
            PiStudioEngine.webViewSemaphore.release()
        }

        val raw = resultJsonRef.get() ?: return emptyList()
        return parseLayoutAuditIssuesJson(raw, authoredW, authoredH)
    }

    internal fun parseLayoutAuditIssuesJson(
        rawEvalResult: String,
        authoredW: Int,
        authoredH: Int,
    ): List<StudioTimelineIr.LintIssue> = runCatching {
        val unwrapped = if (rawEvalResult.startsWith("\"") && rawEvalResult.endsWith("\"")) {
            org.json.JSONTokener(rawEvalResult).nextValue()?.toString().orEmpty()
        } else {
            rawEvalResult
        }
        if (!unwrapped.trimStart().startsWith("[")) return emptyList()
        val arr = JSONArray(unwrapped)
        val out = ArrayList<StudioTimelineIr.LintIssue>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val sev = o.optString("severity", "warning")
            val rule = o.optString("rule", "layout-issue")
            val sel = o.optString("selector", "element")
            val tMs = o.optLong("timeMs", 0L)
            val txt = o.optString("text", "")
            val rawMsg = o.optString("message", "").trim()
            val rawFix = o.optString("fixHint", "").trim()
            val (msg, fix) = when (rule) {
                "layout-collapsed-element" -> Pair(
                    "在 ${tMs}ms 处元素 `$sel`（文本「$txt」）宽高塌陷为 ${o.optDouble("width")}×${o.optDouble("height")}px，文字会被裁切或不可见。",
                    "请为 `$sel` 指定明确宽度/flex 约束或移除导致 0 宽塌陷的样式（如未设宽度的 absolute/inline-flex）。",
                )
                "element-clipped-out-of-bounds" -> {
                    val dirs = buildList {
                        val l = o.optInt("ovLeft"); if (l > 0) add("左超出 ${l}px")
                        val r = o.optInt("ovRight"); if (r > 0) add("右超出 ${r}px")
                        val t = o.optInt("ovTop"); if (t > 0) add("上超出 ${t}px")
                        val b = o.optInt("ovBottom"); if (b > 0) add("下超出 ${b}px")
                    }.joinToString("、")
                    Pair(
                        "在 ${tMs}ms 处元素 `$sel`（文本「$txt」）超出 ${authoredW}×${authoredH} 画布边界（$dirs）。",
                        "请收紧 `$sel` 的定位、字号或 padding，使文字完整落在 ${authoredW}×${authoredH} 安全区内。",
                    )
                }
                "contrast-low" -> {
                    val ratio = o.optDouble("ratio", 0.0)
                    val minRatio = o.optDouble("minRatio", 4.5)
                    Pair(
                        "在 ${tMs}ms 处文本 `$sel`（文本「$txt」）与背景的 WCAG 对比度仅 ${ratio}:1（要求 ≥ ${minRatio}:1），可能难以看清。",
                        "请提高文字与背景的亮度差（或添加深色半透明底衬/文字阴影）以满足 WCAG 对比度。",
                    )
                }
                "blank-span" -> Pair(
                    "在 ${tMs}ms 处画布为空白帧（舞台无可见内容渲染）。",
                    "请检查该时间点前后场景的 `data-start`/`data-duration` 与入场动画，避免出现意外黑屏或空白断档。",
                )
                "frozen-motion" -> Pair(
                    "采样帧视觉几何签名完全一致（未检测到可见动效变化），动画可能未接入确定性时间轴或静止不动。",
                    "请确认动效由 `window.__timelines` / GSAP / CSS `@keyframes` / `hf-seek` 驱动，或若是静态画面请标注 `data-static=\"true\"`。",
                )
                else -> {
                    val textSuffix = if (txt.isNotEmpty()) "（文本「$txt」）" else ""
                    val desc = rawMsg.ifEmpty { "触发布局审计规则 `$rule`" }
                    Pair(
                        "在 ${tMs}ms 处 `$sel`$textSuffix：$desc",
                        rawFix.ifEmpty { "请检查 `$sel` 的定位、层级遮挡与 ${authoredW}×${authoredH} 安全区边界。" },
                    )
                }
            }
            out.add(StudioTimelineIr.LintIssue(severity = sev, rule = rule, message = msg, fix = fix))
        }
        out
    }.getOrDefault(emptyList())

    internal fun resolveStillTimeMs(
        requestedTimeMs: Long,
        ir: StudioTimelineIr.TimelineIr,
    ): Pair<Long, String?> {
        val safeReq = requestedTimeMs.coerceAtLeast(0L)
        if (ir.videoClips.isNotEmpty() && ir.hasExplicitDuration && ir.durationMs > 0L) {
            val clamped = safeReq.coerceIn(0L, ir.durationMs)
            val warn = if (safeReq > ir.durationMs) {
                "请求的 timeMs (${safeReq}ms) 超出视频时长 (${ir.durationMs}ms)，已钳制到末尾帧。"
            } else {
                null
            }
            return clamped to warn
        }
        // Pure HTML / JS / GSAP compositions (or any composition without declared data-duration):
        // ALWAYS honor the exact requested timestamp instead of silently clamping to a 5000ms fallback!
        val warn = if (ir.hasExplicitDuration && ir.durationMs > 0L && safeReq > ir.durationMs) {
            "请求的 timeMs (${safeReq}ms) 超出声明时长 (${ir.durationMs}ms)，已按请求时间点抓帧。"
        } else {
            null
        }
        return safeReq to warn
    }


    /**
     * Direct, zero-MediaCodec, zero-Muxer frame-accurate still compositor (<300ms):
     * decodes active `<video>` / `<img>` clip(s) at `timeMs` matching Media3 `LAYOUT_SCALE_TO_FIT`,
     * and composites the true-alpha HyperFrames HTML overlay on top.
     */
    private val GLOBAL_NON_SPATIAL_EFFECT_TYPES = setOf("brightness", "contrast", "hsl", "rgb", "filter", "lut")

    internal fun renderDirectStillBitmap(
        context: Context,
        compiled: PiStudioEngine.CompiledStudioJob,
        timeMs: Long,
        enableUltraHdr: Boolean = false,
    ): Bitmap {
        var out: Bitmap? = null
        renderDirectStillBatch(context, compiled, listOf(timeMs), enableUltraHdr = enableUltraHdr) { _, _, bmp -> out = bmp }
        return out ?: throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧渲染未生成图像。", stage = "still"))
    }

    internal fun renderDirectStillBatch(
        context: Context,
        compiled: PiStudioEngine.CompiledStudioJob,
        timesMs: List<Long>,
        enableUltraHdr: Boolean = false,
        onFrame: (index: Int, timeMs: Long, bitmap: Bitmap) -> Unit,
    ) {
        if (timesMs.isEmpty()) return
        val ir = compiled.ir
        val hasHtml = ir.assembledHtml != null && ir.hasHtmlGraphics
        val hasVideo = ir.videoClips.isNotEmpty()

        if (hasHtml && !hasVideo) {
            captureHtmlStillBatch(
                context, ir.assembledHtml, compiled.baseDir,
                ir.authoredWidth, ir.authoredHeight, ir.width, ir.height,
                timesMs, transparentBg = false, onFrame = onFrame,
            )
            return
        }

        fun compositeFrame(idx: Int, timeMs: Long, overlayBmp: Bitmap?) {
            val activeClips = if (hasVideo) selectActiveClipsAtTime(ir.videoClips, timeMs, ir.durationMs) else emptyList()
            // Fast Ultra HDR direct delivery: when enableUltraHdr is active on API 34+ and there's a single
            // full-frame video clip without HTML overlay, deliver the Gainmap-bearing Bitmap directly
            // without flattening onto an SDR ARGB_8888 Canvas.
            if (enableUltraHdr &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                overlayBmp == null &&
                activeClips.size == 1 &&
                !activeClips[0].isImage &&
                StudioMedia3Pipeline.isFullFrameRect(activeClips[0].rect)
            ) {
                val clip = activeClips[0]
                val localMs = (timeMs - clip.timelineStartMs).coerceAtLeast(0L)
                val srcTimeMs = clip.inMs + StudioMedia3Effects.mapOutputTimeToSourceMs(localMs, clip.speed, clip.speedSegments)
                val directBmp = decodeClipSourceBitmap(
                    context = context,
                    baseDir = compiled.baseDir,
                    clip = clip,
                    srcTimeMs = srcTimeMs,
                    targetW = ir.width,
                    targetH = ir.height,
                    clipEffects = clip.videoEffects,
                    clipActiveAtMs = localMs,
                    globalEffects = ir.videoEffects,
                    globalActiveAtMs = timeMs,
                    enableUltraHdr = true,
                )
                if (directBmp != null) {
                    onFrame(idx, timeMs, directBmp)
                    return
                }
            }

            val canvasBmp = Bitmap.createBitmap(ir.width, ir.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(canvasBmp)
            canvas.drawColor(ir.backgroundColorArgb)
            var delivered = false
            try {
                if (activeClips.isNotEmpty()) {
                    val globalForClip = if (activeClips.size == 1) {
                        ir.videoEffects
                    } else {
                        ir.videoEffects.filter { it.type in GLOBAL_NON_SPATIAL_EFFECT_TYPES }
                    }
                    for (clip in activeClips) {
                        val localMs = (timeMs - clip.timelineStartMs).coerceAtLeast(0L)
                        val srcTimeMs = clip.inMs + StudioMedia3Effects.mapOutputTimeToSourceMs(localMs, clip.speed, clip.speedSegments)
                        val effRect = clip.rect ?: StudioTimelineIr.NormalizedRect()
                        val targetW = (effRect.w * ir.width).roundToInt().coerceIn(64, ir.width)
                        val targetH = (effRect.h * ir.height).roundToInt().coerceIn(64, ir.height)
                        decodeClipSourceBitmap(
                            context = context,
                            baseDir = compiled.baseDir,
                            clip = clip,
                            srcTimeMs = srcTimeMs,
                            targetW = targetW,
                            targetH = targetH,
                            clipEffects = clip.videoEffects,
                            clipActiveAtMs = localMs,
                            globalEffects = globalForClip,
                            globalActiveAtMs = timeMs,
                            enableUltraHdr = false,
                        )?.let { raw ->
                            try {
                                drawClipBitmapFitToCanvas(canvas, raw, ir.width, ir.height, clip.rect)
                            } finally {
                                runCatching { if (!raw.isRecycled) raw.recycle() }
                            }
                        }
                    }
                }
                if (overlayBmp != null) canvas.drawBitmap(overlayBmp, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
                delivered = true
                onFrame(idx, timeMs, canvasBmp)
            } catch (t: Throwable) {
                if (!delivered) runCatching { if (!canvasBmp.isRecycled) canvasBmp.recycle() }
                throw t
            } finally {
                if (overlayBmp != null) runCatching { if (!overlayBmp.isRecycled) overlayBmp.recycle() }
            }
        }

        if (hasHtml) {
            captureHtmlStillBatch(
                context, ir.assembledHtml, compiled.baseDir,
                ir.authoredWidth, ir.authoredHeight, ir.width, ir.height,
                timesMs, transparentBg = true,
            ) { idx, tMs, overlay -> compositeFrame(idx, tMs, overlay) }
        } else {
            timesMs.forEachIndexed { idx, tMs -> compositeFrame(idx, tMs, null) }
        }
    }

    internal fun selectActiveClipsAtTime(
        clips: List<StudioTimelineIr.VideoClipIr>,
        timeMs: Long,
        totalDurationMs: Long,
    ): List<StudioTimelineIr.VideoClipIr> {
        if (clips.isEmpty()) return emptyList()
        val sorted = clips.sortedWith(compareBy<StudioTimelineIr.VideoClipIr> { it.zIndex }.thenBy { it.timelineStartMs })
        val active = sorted.filter { clip ->
            val endMs = clip.timelineStartMs + (clip.durationMs ?: totalDurationMs).coerceAtLeast(1L)
            timeMs >= clip.timelineStartMs && timeMs < endMs
        }
        if (active.isNotEmpty()) return active
        // If timeMs sits right at the end boundary, show the clip(s) ending at totalDurationMs
        if (timeMs >= totalDurationMs - 50L) {
            val tail = sorted.filter { clip ->
                val endMs = clip.timelineStartMs + (clip.durationMs ?: totalDurationMs).coerceAtLeast(1L)
                abs(endMs - totalDurationMs) <= 60L || endMs >= totalDurationMs
            }
            if (tail.isNotEmpty()) return tail
        }
        return emptyList()
    }

    internal fun roundToEvenDim(v: Int): Int {
        val clamped = v.coerceIn(16, 4096)
        return if (clamped % 2 == 0) clamped else clamped + 1
    }

    private fun decodeClipSourceBitmap(
        context: Context,
        baseDir: File?,
        clip: StudioTimelineIr.VideoClipIr,
        srcTimeMs: Long,
        targetW: Int = 1920,
        targetH: Int = 1920,
        clipEffects: List<StudioMedia3Effects.VideoEffectSpec> = emptyList(),
        clipActiveAtMs: Long = 0L,
        globalEffects: List<StudioMedia3Effects.VideoEffectSpec> = emptyList(),
        globalActiveAtMs: Long = 0L,
        enableUltraHdr: Boolean = false,
    ): Bitmap? {
        val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, clip.src)
        return if (clip.isImage) {
            val sourceSpec = uri.path?.takeIf { uri.scheme == "file" } ?: uri.toString()
            runCatching {
                MediaPathResolver.decodeBitmap(
                    context = context,
                    rawSource = sourceSpec,
                    maxSide = max(targetW, targetH).coerceIn(64, 4096),
                    allowHardware = false,
                )
            }.getOrNull() ?: runCatching {
                if (uri.scheme == "file" && uri.path != null) {
                    BitmapFactory.decodeFile(uri.path)
                } else {
                    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                }
            }.getOrNull()
        } else {
            val evenW = roundToEvenDim(targetW)
            val evenH = roundToEvenDim(targetH)
            val tsMs = srcTimeMs.coerceAtLeast(0L)
            val clipPre = clipEffects.filter { !it.isOverlay() }
            val clipOverlays = clipEffects.filter { it.isOverlay() }
            val globalPre = globalEffects.filter { !it.isOverlay() }
            val globalOverlays = globalEffects.filter { it.isOverlay() }
            val extractorEffects = buildList<Effect> {
                if (clipPre.isNotEmpty()) {
                    addAll(
                        StudioMedia3Effects.buildVideoEffects(
                            context = context,
                            specs = clipPre,
                            baseDir = baseDir,
                            referenceWidth = evenW,
                            referenceHeight = evenH,
                            activeAtMs = clipActiveAtMs,
                        ),
                    )
                }
                if (globalPre.isNotEmpty()) {
                    addAll(
                        StudioMedia3Effects.buildVideoEffects(
                            context = context,
                            specs = globalPre,
                            baseDir = baseDir,
                            referenceWidth = evenW,
                            referenceHeight = evenH,
                            activeAtMs = globalActiveAtMs,
                        ),
                    )
                }
                add(Presentation.createForWidthAndHeight(evenW, evenH, Presentation.LAYOUT_SCALE_TO_FIT))
                if (clipOverlays.isNotEmpty()) {
                    addAll(
                        StudioMedia3Effects.buildVideoEffects(
                            context = context,
                            specs = clipOverlays,
                            baseDir = baseDir,
                            referenceWidth = evenW,
                            referenceHeight = evenH,
                            activeAtMs = clipActiveAtMs,
                        ),
                    )
                }
                if (globalOverlays.isNotEmpty()) {
                    addAll(
                        StudioMedia3Effects.buildVideoEffects(
                            context = context,
                            specs = globalOverlays,
                            baseDir = baseDir,
                            referenceWidth = evenW,
                            referenceHeight = evenH,
                            activeAtMs = globalActiveAtMs,
                        ),
                    )
                }
            }
            // Primary: official Media3 FrameExtractor serialized via MediaExecutionScheduler.withFrameExtractorLock
            // so concurrent stills/renders never race on MediaCodec/EGL surfaces.
            val media3Bmp = runCatching {
                app.pi.bridge.media.MediaExecutionScheduler.withFrameExtractorLock {
                    val builder = FrameExtractor.Builder(context.applicationContext, MediaItem.fromUri(uri))
                        .setSeekParameters(SeekParameters.EXACT)
                        .setEffects(extractorEffects)
                    if (enableUltraHdr && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        builder.setEnableUltraHdr(true)
                    }
                    builder.build().use { extractor ->
                        val frame = extractor.getFrame(tsMs).get(12L, TimeUnit.SECONDS)
                        val src = frame.bitmap
                        if (!src.isRecycled) {
                            val copied = src.copy(Bitmap.Config.ARGB_8888, false)
                            if (copied != null && enableUltraHdr && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                src.gainmap?.let { gm ->
                                    val gmBmp = gm.gainmapContents.copy(
                                        gm.gainmapContents.config ?: Bitmap.Config.ARGB_8888,
                                        false,
                                    )
                                    if (gmBmp != null) {
                                        val cloned = Gainmap(gmBmp).apply {
                                            val rMin = gm.ratioMin
                                            val rMax = gm.ratioMax
                                            val gam = gm.gamma
                                            val eSdr = gm.epsilonSdr
                                            val eHdr = gm.epsilonHdr
                                            setRatioMin(rMin[0], rMin[1], rMin[2])
                                            setRatioMax(rMax[0], rMax[1], rMax[2])
                                            setGamma(gam[0], gam[1], gam[2])
                                            setEpsilonSdr(eSdr[0], eSdr[1], eSdr[2])
                                            setEpsilonHdr(eHdr[0], eHdr[1], eHdr[2])
                                            setMinDisplayRatioForHdrTransition(gm.minDisplayRatioForHdrTransition)
                                            setDisplayRatioForFullHdr(gm.displayRatioForFullHdr)
                                        }
                                        copied.gainmap = cloned
                                    }
                                }
                            }
                            copied
                        } else {
                            null
                        }
                    }
                }
            }.getOrNull()
            if (media3Bmp != null) return media3Bmp

            // Fallback: scaled platform MediaMetadataRetriever (API 28+ BitmapParams ARGB_8888)
            val retriever = MediaMetadataRetriever()
            try {
                if (uri.scheme == "file" && uri.path != null) {
                    retriever.setDataSource(uri.path)
                } else {
                    retriever.setDataSource(context, uri)
                }
                val us = tsMs * 1000L
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val params = MediaMetadataRetriever.BitmapParams().apply {
                        preferredConfig = Bitmap.Config.ARGB_8888
                    }
                    retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, evenW, evenH, params)
                        ?: retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, evenW, evenH, params)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, evenW, evenH)
                        ?: retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, evenW, evenH)
                } else {
                    retriever.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST)
                        ?: retriever.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                }
            } finally {
                runCatching { retriever.release() }
            }
        }
    }

    /** Matches Media3 `Presentation.LAYOUT_SCALE_TO_FIT`: centered aspect-fit inside target box. */
    private fun drawClipBitmapFitToCanvas(
        canvas: Canvas,
        srcBmp: Bitmap,
        canvasW: Int,
        canvasH: Int,
        rect: StudioTimelineIr.NormalizedRect?,
    ) {
        val effRect = rect ?: StudioTimelineIr.NormalizedRect()
        val boxL = effRect.x * canvasW
        val boxT = effRect.y * canvasH
        val boxW = (effRect.w * canvasW).coerceAtLeast(1f)
        val boxH = (effRect.h * canvasH).coerceAtLeast(1f)
        val srcRect = RectF(0f, 0f, srcBmp.width.coerceAtLeast(1).toFloat(), srcBmp.height.coerceAtLeast(1).toFloat())
        val dstBox = RectF(boxL, boxT, boxL + boxW, boxT + boxH)
        val matrix = Matrix().apply {
            setRectToRect(srcRect, dstBox, Matrix.ScaleToFit.CENTER)
        }
        canvas.drawBitmap(srcBmp, matrix, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
    }

    /**
     * Batch-extracts scaled verification frames from [videoFile] using a single Media3
     * [FrameExtractor] (GPU hardware decode + HDR->SDR + GPU downscale), falling back to a
     * single [MediaMetadataRetriever] only for any timestamps that Media3 cannot decode.
     */
    internal fun extractVerifyFramesBatch(
        context: Context,
        videoFile: File,
        timestampsMs: List<Long>,
        maxWidth: Int = 480,
    ): Map<Long, Bitmap> {
        val out = LinkedHashMap<Long, Bitmap>(timestampsMs.size)
        if (!videoFile.isFile || videoFile.length() == 0L || timestampsMs.isEmpty()) return out
        val uri = Uri.fromFile(videoFile)
        val probe = StudioSmartPlanner.probeUri(context, uri)
        val dispW = if (probe.valid && probe.width > 0 && probe.height > 0) {
            if (probe.rotation % 180 != 0) probe.height else probe.width
        } else {
            maxWidth
        }
        val dispH = if (probe.valid && probe.width > 0 && probe.height > 0) {
            if (probe.rotation % 180 != 0) probe.width else probe.height
        } else {
            maxWidth
        }
        val dstW = roundToEvenDim(min(dispW, maxWidth).coerceAtLeast(64))
        val dstH = roundToEvenDim(((dispH.toDouble() * dstW) / dispW.coerceAtLeast(1).toDouble()).roundToInt().coerceAtLeast(64))

        runCatching {
            app.pi.bridge.media.MediaExecutionScheduler.withFrameExtractorLock {
                FrameExtractor.Builder(context.applicationContext, MediaItem.fromUri(uri))
                    .setSeekParameters(SeekParameters.EXACT)
                    .setEffects(listOf(Presentation.createForWidthAndHeight(dstW, dstH, Presentation.LAYOUT_SCALE_TO_FIT)))
                    .build()
                    .use { extractor ->
                        for (ts in timestampsMs) {
                            runCatching {
                                val frame = extractor.getFrame(ts.coerceAtLeast(0L)).get(10L, TimeUnit.SECONDS)
                                val bmp = frame.bitmap
                                if (!bmp.isRecycled) {
                                    out[ts] = bmp.copy(Bitmap.Config.ARGB_8888, false)
                                }
                            }
                        }
                    }
            }
        }

        val missing = timestampsMs.filter { !out.containsKey(it) }
        if (missing.isNotEmpty()) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(videoFile.absolutePath)
                for (ts in missing) {
                    val us = ts.coerceAtLeast(0L) * 1000L
                    val bmp = runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            val params = MediaMetadataRetriever.BitmapParams().apply {
                                preferredConfig = Bitmap.Config.ARGB_8888
                            }
                            retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, dstW, dstH, params)
                                ?: retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, dstW, dstH, params)
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                            retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, dstW, dstH)
                                ?: retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, dstW, dstH)
                        } else {
                            retriever.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST)
                                ?: retriever.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        }
                    }.getOrNull()
                    if (bmp != null) out[ts] = bmp
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { retriever.release() }
            }
        }
        return out
    }

    internal fun captureHtmlStillBitmap(
        context: Context,
        html: String,
        baseDir: File?,
        authoredW: Int,
        authoredH: Int,
        outW: Int,
        outH: Int,
        timeMs: Long,
        transparentBg: Boolean = false,
    ): Bitmap {
        var out: Bitmap? = null
        captureHtmlStillBatch(
            context, html, baseDir, authoredW, authoredH, outW, outH,
            listOf(timeMs), transparentBg,
        ) { _, _, bmp -> out = bmp }
        return out ?: throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧渲染未生成图像。", stage = "still"))
    }

    internal fun captureHtmlStillBatch(
        context: Context,
        html: String,
        baseDir: File?,
        authoredW: Int,
        authoredH: Int,
        outW: Int,
        outH: Int,
        timesMs: List<Long>,
        transparentBg: Boolean = false,
        onFrame: (index: Int, timeMs: Long, bitmap: Bitmap) -> Unit,
    ) {
        if (timesMs.isEmpty()) return
        PiWebViewBootstrap.ensureWholeDocumentDraw()
        if (!PiStudioEngine.webViewSemaphore.tryAcquire(25, TimeUnit.SECONDS)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧渲染队列繁忙，请稍后重试。", stage = "still"))
        }
        val mainHandler = Handler(Looper.getMainLooper())
        val callbackToken = Any()
        val disposed = AtomicBoolean(false)
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        val readyLatch = CountDownLatch(1)
        val readyTriggered = AtomicBoolean(false)
        val errRef = AtomicReference<Throwable?>(null)
        val wvRef = AtomicReference<WebView?>(null)
        val presRef = AtomicReference<android.app.Presentation?>(null)
        val vdRef = AtomicReference<VirtualDisplay?>(null)
        val readerRef = AtomicReference<ImageReader?>(null)
        val copyThreadRef = AtomicReference<HandlerThread?>(null)
        val copyHandlerRef = AtomicReference<Handler?>(null)
        val useHardwareRef = AtomicBoolean(false)
        val visualSeq = AtomicLong(1L)

        val stripped = StudioTimelineIr.stripManagedMediaSrcForOverlay(html, stripVideo = transparentBg, stripAudio = true)
        val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"

        fun postMain(delayMs: Long = 0L, block: () -> Unit) {
            if (disposed.get()) return
            val msg = Message.obtain(mainHandler) { if (!disposed.get()) block() }
            msg.obj = callbackToken
            mainHandler.sendMessageDelayed(msg, delayMs.coerceAtLeast(0L))
        }

        fun evalSync(wv: WebView, js: String, timeoutMs: Long = 5_000L): String? {
            val l = CountDownLatch(1)
            val res = AtomicReference<String?>(null)
            postMain {
                runCatching { wv.evaluateJavascript(js) { v -> res.set(v); l.countDown() } }
                    .onFailure { l.countDown() }
            }
            l.await(timeoutMs, TimeUnit.MILLISECONDS)
            return res.get()
        }

        /**
         * Forces a non-empty Blink main-thread commit (so Chromium never short-circuits with
         * `COMMIT_NO_UPDATE`) and waits for `WebView.postVisualStateCallback` (`DidActivate()`),
         * proving style/layout/paint/commit and `cc` sync->active tree activation are complete.
         */
        fun awaitCommit(wv: WebView, nudge: Boolean) {
            val l = CountDownLatch(1)
            val done = AtomicBoolean(false)
            fun finish() { if (done.compareAndSet(false, true)) l.countDown() }
            postMain {
                val fireCommit = {
                    postMain(1_500L) { finish() }
                    runCatching {
                        wv.postVisualStateCallback(visualSeq.incrementAndGet(), object : WebView.VisualStateCallback() {
                            override fun onComplete(requestId: Long) {
                                finish()
                            }
                        })
                    }.onFailure { finish() }
                }
                if (nudge) {
                    runCatching {
                        wv.evaluateJavascript("window.__piStudioNudgeCompositor&&window.__piStudioNudgeCompositor();") { fireCommit() }
                    }.onFailure { fireCommit() }
                } else {
                    fireCommit()
                }
            }
            l.await(1_800L, TimeUnit.MILLISECONDS)
        }

        /**
         * Triggers a real UI-thread draw pass AFTER `DidActivate()` and unblocks strictly AFTER
         * `ViewRootImpl.draw()` has finished `WebView.onDraw()` (`BrowserViewRenderer::OnDrawHardware()`)
         * and `ThreadedRenderer.draw()` has enqueued `DrawFrameTask` onto HWUI `RenderThread`.
         */
        fun awaitNextViewDraw(wv: WebView, timeoutMs: Long = 1_500L) {
            val l = CountDownLatch(1)
            val done = AtomicBoolean(false)
            fun finish() { if (done.compareAndSet(false, true)) l.countDown() }
            postMain {
                val vto = wv.viewTreeObserver
                if (!vto.isAlive) {
                    runCatching { wv.invalidate() }
                    postMain(32L) { finish() }
                    return@postMain
                }
                var listener: ViewTreeObserver.OnDrawListener? = null
                val detach = {
                    listener?.let { ln ->
                        runCatching {
                            val cur = wv.viewTreeObserver
                            if (cur.isAlive) cur.removeOnDrawListener(ln)
                        }
                    }
                    listener = null
                }
                listener = ViewTreeObserver.OnDrawListener {
                    // Posting from inside dispatchOnDraw() executes on the next main-looper turn,
                    // strictly AFTER ViewRootImpl.draw() returns and DrawFrameTask is on RenderThread.
                    postMain {
                        detach()
                        finish()
                    }
                }
                vto.addOnDrawListener(listener)
                postMain(timeoutMs) {
                    detach()
                    finish()
                }
                runCatching { wv.invalidate() }
            }
            l.await(timeoutMs + 200L, TimeUnit.MILLISECONDS)
        }

        /**
         * Deterministic hardware still capture:
         * 1. `awaitCommit(nudge=true)` guarantees Blink commit + `cc` tree activation (`DidActivate()`).
         * 2. `awaitNextViewDraw(wv)` guarantees `ViewRootImpl.draw()` ran `BrowserViewRenderer::OnDrawHardware()`
         *    and enqueued `DrawFrameTask` (`HardwareRenderer::DrawAndSwap()` + `eglSwapBuffers()`) onto `RenderThread`.
         * 3. `PixelCopy.request(pres.window)` posts `Readback::copySurfaceInto(window)` to the exact same
         *    `RenderThread` FIFO queue strictly AFTER `DrawFrameTask`, waits on the GPU render fence
         *    (`sync_wait`), and copies the freshly-swapped `AHardwareBuffer` with zero ImageReader race.
         */
        fun captureHardwareFrame(pres: android.app.Presentation, wv: WebView, copyHandler: Handler): Bitmap {
            awaitCommit(wv, nudge = true)
            awaitNextViewDraw(wv)
            val win = pres.window ?: throw IllegalStateException("Presentation window unavailable")
            val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val copyLatch = CountDownLatch(1)
            val copyStatus = AtomicInteger(PixelCopy.ERROR_UNKNOWN)
            val copyErr = AtomicReference<Throwable?>(null)
            postMain {
                try {
                    PixelCopy.request(
                        win,
                        bmp,
                        { status ->
                            copyStatus.set(status)
                            copyLatch.countDown()
                        },
                        copyHandler,
                    )
                } catch (t: Throwable) {
                    copyErr.set(t)
                    copyLatch.countDown()
                }
            }
            val finished = copyLatch.await(3_000L, TimeUnit.MILLISECONDS)
            copyErr.get()?.let {
                runCatching { bmp.recycle() }
                throw it
            }
            if (!finished || copyStatus.get() != PixelCopy.SUCCESS) {
                runCatching { bmp.recycle() }
                throw IllegalStateException("PixelCopy 采集静帧失败（finished=$finished, status=${copyStatus.get()}）")
            }
            return bmp
        }

        fun captureSoftwareFrame(wv: WebView): Bitmap {
            awaitCommit(wv, nudge = false)
            val l = CountDownLatch(1)
            val out = AtomicReference<Bitmap?>(null)
            val drawErr = AtomicReference<Throwable?>(null)
            postMain {
                try {
                    if (wv.width != outW || wv.height != outH) {
                        wv.measure(View.MeasureSpec.makeMeasureSpec(outW, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(outH, View.MeasureSpec.EXACTLY))
                        wv.layout(0, 0, outW, outH)
                        StudioGpuEffects.applyDeterministicScale(wv)
                    }
                    val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(if (transparentBg) Color.TRANSPARENT else Color.BLACK)
                    wv.draw(Canvas(bmp))
                    out.set(bmp)
                } catch (t: Throwable) {
                    drawErr.set(t)
                } finally {
                    l.countDown()
                }
            }
            l.await(5_000L, TimeUnit.MILLISECONDS)
            drawErr.get()?.let { throw it }
            return out.get() ?: throw IllegalStateException("Software WebView draw timed out")
        }

        try {
            postMain {
                try {
                    val activity = PiActivityTracker.currentActivity()
                    val dm = if (transparentBg) null else context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                    var usePresentation = false
                    var vd: VirtualDisplay? = null
                    var pres: android.app.Presentation? = null
                    val hwWvHolder = AtomicReference<WebView?>(null)

                    if (!transparentBg && activity != null && !activity.isFinishing && !activity.isDestroyed && dm != null) {
                        val copyThread = HandlerThread("PiStudioStillCopy").apply { start() }
                        val copyHandler = Handler(copyThread.looper)
                        // Lightweight VirtualDisplay sink: drains frames without copying so SurfaceFlinger stays active.
                        val r = ImageReader.newInstance(outW, outH, PixelFormat.RGBA_8888, 2)
                        r.setOnImageAvailableListener({ reader ->
                            runCatching { reader.acquireLatestImage()?.close() }
                        }, copyHandler)

                        val createdVd = StudioGpuEffects.createRenderVirtualDisplay(
                            dm, "PiStudioStill_${System.nanoTime()}", outW, outH, r.surface,
                        )
                        if (createdVd != null) {
                            vd = createdVd
                            readerRef.set(r)
                            copyThreadRef.set(copyThread)
                            copyHandlerRef.set(copyHandler)
                            vdRef.set(createdVd)
                            pres = object : android.app.Presentation(
                                activity,
                                createdVd.display,
                                android.R.style.Theme_Translucent_NoTitleBar_Fullscreen,
                            ) {
                                override fun onCreate(savedInstanceState: android.os.Bundle?) {
                                    super.onCreate(savedInstanceState)
                                    val contentWv = hwWvHolder.get() ?: return
                                    setContentView(contentWv, android.view.ViewGroup.LayoutParams(outW, outH))
                                    StudioGpuEffects.configurePresentationWindow(window, outW, outH, translucent = false)
                                }
                            }
                            presRef.set(pres)
                            usePresentation = true
                        } else {
                            runCatching { r.setOnImageAvailableListener(null, null); r.close() }
                            runCatching { copyThread.quitSafely() }
                        }
                    }

                    val hostContext: Context = if (usePresentation && pres != null) {
                        StudioGpuEffects.presentationWebViewContext(pres)
                    } else {
                        StudioGpuEffects.create160DpiContext(context)
                    }

                    val wv = WebView(hostContext).apply {
                        setBackgroundColor(if (transparentBg) Color.TRANSPARENT else Color.BLACK)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        // useWideViewPort=false guarantees layout viewport == (outW, outH) with 1 CSS px == 1 output px.
                        settings.useWideViewPort = false
                        settings.loadWithOverviewMode = false
                        settings.cacheMode = WebSettings.LOAD_NO_CACHE
                        settings.textZoom = 100
                        settings.offscreenPreRaster = true
                        // Use LAYER_TYPE_NONE on Presentation so Chromium renders straight to the VirtualDisplay
                        // surface without a redundant HWUI offscreen FBO.
                        setLayerType(if (usePresentation) View.LAYER_TYPE_NONE else View.LAYER_TYPE_SOFTWARE, null)
                    }
                    hwWvHolder.set(wv)
                    wvRef.set(wv)

                    fun triggerAssetsReady() {
                        if (!readyTriggered.compareAndSet(false, true) || disposed.get()) return
                        wv.evaluateJavascript("(function(){try{window.__piStudioWaitReady&&window.__piStudioWaitReady();}catch(e){}})();") {
                            var tries = 0
                            fun pollAssets() {
                                if (disposed.get() || tries >= 200) { readyLatch.countDown(); return }
                                tries++
                                wv.evaluateJavascript("window.__piStudioAssetsReady === true ? '1' : '0'") { res ->
                                    if (res?.contains("1") == true) readyLatch.countDown() else postMain(40L) { pollAssets() }
                                }
                            }
                            postMain(24L) { pollAssets() }
                        }
                    }

                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? =
                            request?.let { WebViewLocalMediaResponder.intercept(context, it, baseDir, allowLocalMedia = true, requestCwd = capturedCwd) }

                        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                            errRef.compareAndSet(null, IllegalStateException("WebView render process exited during still capture"))
                            if (view != null && wvRef.compareAndSet(view, null)) runCatching { view.destroy() }
                            readyLatch.countDown()
                            return true
                        }

                        override fun onPageCommitVisible(view: WebView?, url: String?) { postMain(5000L) { triggerAssetsReady() } }
                        override fun onPageFinished(view: WebView?, url: String?) { triggerAssetsReady() }
                    }

                    fun startDocumentLoad() {
                        val prepared = StudioGpuEffects.injectDeterministicClockShim(
                            html = stripped, authoredW = authoredW, authoredH = authoredH,
                            renderW = outW, renderH = outH, transparentBg = transparentBg,
                            disableWillChange = !usePresentation,
                        )
                        wv.loadDataWithBaseURL(baseUrl, prepared, "text/html", "UTF-8", null)
                    }

                    if (usePresentation && vd != null && pres != null) {
                        try {
                            pres.show()
                            useHardwareRef.set(true)
                            StudioGpuEffects.awaitPresentationLayoutThen(
                                wv = wv,
                                targetW = outW,
                                targetH = outH,
                                mainHandler = mainHandler,
                                callbackToken = callbackToken,
                                isDisposed = { disposed.get() },
                            ) {
                                startDocumentLoad()
                            }
                        } catch (_: Throwable) {
                            usePresentation = false
                            useHardwareRef.set(false)
                            runCatching { pres.dismiss() }; presRef.set(null)
                            runCatching { vdRef.getAndSet(null)?.release() }
                            runCatching { readerRef.getAndSet(null)?.let { it.setOnImageAvailableListener(null, null); it.close() } }
                            runCatching { copyThreadRef.getAndSet(null)?.quitSafely() }
                            copyHandlerRef.set(null)
                            wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                            wv.measure(View.MeasureSpec.makeMeasureSpec(outW, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(outH, View.MeasureSpec.EXACTLY))
                            wv.layout(0, 0, outW, outH)
                            StudioGpuEffects.applyDeterministicScale(wv)
                            startDocumentLoad()
                        }
                    } else {
                        useHardwareRef.set(false)
                        wv.measure(View.MeasureSpec.makeMeasureSpec(outW, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(outH, View.MeasureSpec.EXACTLY))
                        wv.layout(0, 0, outW, outH)
                        StudioGpuEffects.applyDeterministicScale(wv)
                        startDocumentLoad()
                    }
                } catch (t: Throwable) {
                    errRef.set(t)
                    readyLatch.countDown()
                }
            }

            if (!readyLatch.await(18, TimeUnit.SECONDS)) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧页面初始化超时（18s）。", stage = "still"))
            }
            errRef.get()?.let {
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧渲染失败：${it.message}", stage = "still"))
            }
            val wv = wvRef.get() ?: throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧 WebView 不可用。", stage = "still"))
            val activePres = presRef.get()
            val copyHandler = copyHandlerRef.get()
            val useHardware = useHardwareRef.get() && !transparentBg && activePres != null && copyHandler != null

            // Prime HardwareRenderer once so BrowserViewRenderer populates external_draw_constraints_
            // and cc::TileManager memory budget BEFORE the first target timestamp is captured.
            if (useHardware) {
                awaitCommit(wv, nudge = true)
                awaitNextViewDraw(wv)
            }

            for ((idx, timeMs) in timesMs.withIndex()) {
                errRef.get()?.let { throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧渲染失败：${it.message}", stage = "still")) }
                // 2-pass seek: pass 1 reveals timed clips & decodes newly-visible <img>; pass 2 locks CSS/GSAP animations.
                repeat(2) {
                    val raw = evalSync(wv, "window.__piStudioSeek ? window.__piStudioSeek($timeMs, true) : '1';")
                    if (StudioGpuEffects.parseSeekFrameDirective(raw, outH).statusCode == 2) {
                        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(6_000L)
                        while (!disposed.get() && errRef.get() == null && System.nanoTime() < deadline) {
                            if (evalSync(wv, "window.__piStudioSeekPending === 0 ? '1' : '0'", 1_500L)?.contains("1") == true) break
                            Thread.sleep(20L)
                        }
                    }
                }

                val bmp = if (useHardware) {
                    captureHardwareFrame(activePres!!, wv, copyHandler!!)
                } else {
                    captureSoftwareFrame(wv)
                }
                onFrame(idx, timeMs, bmp)
            }
        } finally {
            disposed.set(true)
            mainHandler.removeCallbacksAndMessages(callbackToken)
            val cleanLatch = CountDownLatch(1)
            mainHandler.post {
                runCatching { presRef.getAndSet(null)?.dismiss() }
                runCatching { wvRef.getAndSet(null)?.let { it.stopLoading(); it.onPause(); it.destroy() } }
                runCatching { vdRef.getAndSet(null)?.release() }
                runCatching { readerRef.getAndSet(null)?.let { it.setOnImageAvailableListener(null, null); it.close() } }
                runCatching { copyThreadRef.getAndSet(null)?.quitSafely() }
                copyHandlerRef.set(null)
                cleanLatch.countDown()
            }
            cleanLatch.await(1500, TimeUnit.MILLISECONDS)
            PiStudioEngine.webViewSemaphore.release()
        }
    }

    fun pdf(context: Context, spec: JSONObject): JSONObject {
        PiWebViewBootstrap.ensureWholeDocumentDraw()
        val rawHtml = spec.optString("html", "").trim()
        val rawPath = spec.optString("htmlPath", "").ifBlank {
            spec.optString("projectPath", "").ifBlank { spec.optString("entry", "") }
        }.trim()
        val rawProjectDir = spec.optString("projectDir", "").trim()
        var baseDir: File? = null
        val htmlContent = when {
            rawHtml.isNotEmpty() -> {
                if (rawProjectDir.isNotEmpty()) baseDir = MediaPathResolver.resolveExistingDirectory(context, rawProjectDir)
                rawHtml
            }
            rawPath.isNotEmpty() -> {
                val maybeDir = MediaPathResolver.resolveExistingDirectory(context, rawPath)
                val f = if (maybeDir != null && maybeDir.isDirectory) {
                    PiStudioEngine.resolveHtmlEntryInDirectory(maybeDir) ?: throw DeviceActionException(
                        DeviceDenial(DeviceDenial.NOT_FOUND, "目录中未找到 index.html：$rawPath", stage = "validation"),
                    )
                } else {
                    MediaPathResolver.resolveExistingFile(context, rawPath)
                }
                baseDir = f.parentFile
                f.readText(Charsets.UTF_8)
            }
            rawProjectDir.isNotEmpty() -> {
                val dir = MediaPathResolver.resolveExistingDirectory(context, rawProjectDir)
                    ?: throw DeviceActionException(
                        DeviceDenial(DeviceDenial.NOT_FOUND, "项目目录不存在：$rawProjectDir", stage = "validation"),
                    )
                val f = PiStudioEngine.resolveHtmlEntryInDirectory(dir)
                    ?: throw DeviceActionException(
                        DeviceDenial(DeviceDenial.NOT_FOUND, "项目目录中缺少 index.html：$rawProjectDir", stage = "validation"),
                    )
                baseDir = dir
                f.readText(Charsets.UTF_8)
            }
            else -> throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "pdf 需要提供 html 或 htmlPath。", stage = "validation"),
            )
        }
        val outFile = MediaPathResolver.resolveOutputFile(
            context = context,
            raw = spec.optString("outputPath", "").ifBlank { spec.optString("output", "") }.ifBlank { null },
            defaultName = "studio_doc_${System.currentTimeMillis()}.pdf",
        )
        outFile.parentFile?.mkdirs()

        if (!PiStudioEngine.webViewSemaphore.tryAcquire(20, TimeUnit.SECONDS)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "PDF 渲染队列繁忙，请稍后重试。", stage = "pdf"))
        }

        val options = WebViewPdfExporter.parseOptions(spec, htmlContent)
        val viewportW = spec.optInt("viewportWidth", 1080).coerceIn(320, 2400)
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        val appContext = context.applicationContext
        val mainHandler = Handler(Looper.getMainLooper())
        val callbackToken = Any()
        val disposed = AtomicBoolean(false)
        val readyLatch = CountDownLatch(1)
        val wvRef = AtomicReference<WebView?>(null)
        val presRef = AtomicReference<android.app.Presentation?>(null)
        val vdRef = AtomicReference<VirtualDisplay?>(null)
        val readerRef = AtomicReference<ImageReader?>(null)
        val readyTriggered = AtomicBoolean(false)
        val docHeightRef = AtomicReference(1400)
        val errRef = AtomicReference<Throwable?>(null)
        val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"

        fun postMainDelayed(delayMs: Long, block: () -> Unit) {
            if (disposed.get()) return
            val msg = Message.obtain(mainHandler) {
                if (!disposed.get()) block()
            }
            msg.obj = callbackToken
            mainHandler.sendMessageDelayed(msg, delayMs.coerceAtLeast(0L))
        }

        try {
            postMainDelayed(0L) {
                try {
                    val activity = PiActivityTracker.currentActivity()
                    val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                    var usePresentation = false
                    var vd: VirtualDisplay? = null
                    var pres: android.app.Presentation? = null
                    val pdfWvHolder = AtomicReference<WebView?>(null)

                    if (activity != null && !activity.isFinishing && !activity.isDestroyed && dm != null) {
                        val r = ImageReader.newInstance(viewportW, 1600, PixelFormat.RGBA_8888, 2)
                        val createdVd = StudioGpuEffects.createRenderVirtualDisplay(
                            dm, "PiStudioPdf_${System.nanoTime()}", viewportW, 1600, r.surface,
                        )
                        if (createdVd != null) {
                            vd = createdVd
                            readerRef.set(r)
                            vdRef.set(createdVd)
                            pres = object : android.app.Presentation(
                                activity,
                                createdVd.display,
                                android.R.style.Theme_Translucent_NoTitleBar_Fullscreen,
                            ) {
                                override fun onCreate(savedInstanceState: android.os.Bundle?) {
                                    super.onCreate(savedInstanceState)
                                    val contentWv = pdfWvHolder.get() ?: return
                                    setContentView(contentWv, android.view.ViewGroup.LayoutParams(viewportW, 1600))
                                    StudioGpuEffects.configurePresentationWindow(window, viewportW, 1600, translucent = false)
                                }
                            }
                            presRef.set(pres)
                            usePresentation = true
                        } else {
                            runCatching { r.close() }
                        }
                    }

                    val hostContext: Context = if (usePresentation && pres != null) {
                        StudioGpuEffects.presentationWebViewContext(pres)
                    } else {
                        StudioGpuEffects.create160DpiContext(appContext)
                    }

                    val wv = WebView(hostContext).apply {
                        setBackgroundColor(options.backgroundColor)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.useWideViewPort = false
                        settings.loadWithOverviewMode = false
                        settings.cacheMode = WebSettings.LOAD_NO_CACHE
                        settings.textZoom = 100
                        settings.offscreenPreRaster = true
                        setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                    }
                    pdfWvHolder.set(wv)
                    wvRef.set(wv)

                    fun triggerMeasure() {
                        if (!readyTriggered.compareAndSet(false, true) || disposed.get()) return
                        wv.evaluateJavascript("Math.max(document.body ? document.body.scrollHeight : 0, document.documentElement ? document.documentElement.scrollHeight : 0, 600)") { raw ->
                            val h = raw?.trim()?.toDoubleOrNull()?.roundToInt()?.coerceIn(400, 32000) ?: 1600
                            docHeightRef.set(h)
                            wv.measure(
                                View.MeasureSpec.makeMeasureSpec(viewportW, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
                            )
                            wv.layout(0, 0, viewportW, h)
                            postMainDelayed(80L) { readyLatch.countDown() }
                        }
                    }

                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            val req = request ?: return null
                            return WebViewLocalMediaResponder.intercept(appContext, req, baseDir, allowLocalMedia = true, requestCwd = capturedCwd)
                        }

                        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                            errRef.compareAndSet(null, IllegalStateException("WebView render process exited during PDF capture"))
                            if (view != null && wvRef.compareAndSet(view, null)) {
                                runCatching { view.destroy() }
                            }
                            readyLatch.countDown()
                            return true
                        }

                        override fun onPageCommitVisible(view: WebView?, url: String?) {
                            postMainDelayed(900L) { triggerMeasure() }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            triggerMeasure()
                        }
                    }

                    val sanitizedPdfHtml = StudioGpuEffects.stripViewportMetaTags(htmlContent)
                    if (usePresentation && vd != null && pres != null) {
                        try {
                            pres.show()
                            StudioGpuEffects.awaitPresentationLayoutThen(
                                wv = wv,
                                targetW = viewportW,
                                targetH = 1600,
                                mainHandler = mainHandler,
                                callbackToken = callbackToken,
                                isDisposed = { disposed.get() },
                            ) {
                                wv.loadDataWithBaseURL(baseUrl, sanitizedPdfHtml, "text/html", "UTF-8", null)
                            }
                        } catch (_: Throwable) {
                            runCatching { pres.dismiss() }
                            presRef.set(null)
                            runCatching { vdRef.getAndSet(null)?.release() }
                            runCatching { readerRef.getAndSet(null)?.close() }
                            wv.measure(
                                View.MeasureSpec.makeMeasureSpec(viewportW, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY),
                            )
                            wv.layout(0, 0, viewportW, 1600)
                            StudioGpuEffects.applyDeterministicScale(wv)
                            wv.loadDataWithBaseURL(baseUrl, sanitizedPdfHtml, "text/html", "UTF-8", null)
                        }
                    } else {
                        wv.measure(
                            View.MeasureSpec.makeMeasureSpec(viewportW, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY),
                        )
                        wv.layout(0, 0, viewportW, 1600)
                        StudioGpuEffects.applyDeterministicScale(wv)
                        wv.loadDataWithBaseURL(baseUrl, sanitizedPdfHtml, "text/html", "UTF-8", null)
                    }
                } catch (t: Throwable) {
                    errRef.set(t)
                    readyLatch.countDown()
                }
            }

            if (!readyLatch.await(15, TimeUnit.SECONDS)) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "PDF 页面加载超时（15s）。", stage = "pdf"))
            }
            errRef.get()?.let {
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "PDF 页面加载失败：${it.message}", stage = "pdf"))
            }
            val wv = wvRef.get() ?: throw DeviceActionException(
                DeviceDenial(DeviceDenial.ERROR, "PDF WebView 初始化失败。", stage = "pdf"),
            )
            val result = WebViewPdfExporter.export(
                webView = wv,
                viewportWidthPx = viewportW,
                documentHeightPx = docHeightRef.get(),
                outFile = outFile,
                options = options,
            )
            val guestPdf = MediaPathResolver.toGuestPath(context, outFile)
            result.put("path", guestPdf)
            result.put("outputPath", guestPdf)
            result.put("hostPath", outFile.absolutePath)
            result.put("bytes", outFile.length())
            result.put("sizeBytes", outFile.length())
            return result
        } finally {
            disposed.set(true)
            mainHandler.removeCallbacksAndMessages(callbackToken)
            val cleanLatch = CountDownLatch(1)
            mainHandler.post {
                runCatching { presRef.getAndSet(null)?.dismiss() }
                runCatching {
                    wvRef.getAndSet(null)?.let { wv ->
                        wv.stopLoading()
                        wv.onPause()
                        wv.destroy()
                    }
                }
                runCatching { vdRef.getAndSet(null)?.release() }
                runCatching { readerRef.getAndSet(null)?.close() }
                cleanLatch.countDown()
            }
            cleanLatch.await(1500, TimeUnit.MILLISECONDS)
            PiStudioEngine.webViewSemaphore.release()
        }
    }

}
