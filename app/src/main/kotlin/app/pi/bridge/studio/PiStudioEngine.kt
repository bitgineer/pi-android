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
import android.os.Looper
import android.os.Message
import android.view.View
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
import java.nio.ByteBuffer
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Pi Media Architecture v4 — Unified Hardware Studio Engine.
 */
@OptIn(UnstableApi::class)
object PiStudioEngine {

    const val STUDIO_CACHE_DIR = StudioSegmentCache.CACHE_DIR_NAME

    // Bounded background-priority render pool prevents UI/streaming stutter and OOM storms.
    private val renderExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
            r.run()
        }, "PiStudioRender").apply { isDaemon = true }
    }

    // Serialize offscreen Chromium WebView captures (still / pdf) so parallel calls never exhaust RAM.
    private val webViewSemaphore = Semaphore(1, true)

    private data class CompiledStudioJob(
        val ir: StudioTimelineIr.TimelineIr,
        val plan: StudioSmartPlanner.ExecutionPlan,
        val baseDir: File?,
    )

    private fun resolveHtmlEntryInDirectory(dir: File): File? {
        val indexFile = File(dir, "index.html")
        if (indexFile.isFile) return indexFile
        val htmlFiles = dir.listFiles()?.filter {
            it.isFile && (it.name.endsWith(".html", ignoreCase = true) || it.name.endsWith(".htm", ignoreCase = true))
        }.orEmpty()
        return if (htmlFiles.size == 1) htmlFiles.first() else null
    }

    private fun compileAndPlan(
        context: Context,
        spec: JSONObject,
        previewMode: Boolean = false,
    ): CompiledStudioJob {
        val rawHtml = spec.optString("html", "").trim()
        val rawHtmlPath = spec.optString("htmlPath", "").ifBlank {
            spec.optString("projectPath", "").ifBlank { spec.optString("entry", "") }
        }.trim()
        val rawProjectDir = spec.optString("projectDir", "").trim()

        var baseDir: File? = null
        val ir: StudioTimelineIr.TimelineIr = when {
            rawHtml.isNotEmpty() || rawHtmlPath.isNotEmpty() || rawProjectDir.isNotEmpty() -> {
                val htmlContent: String
                when {
                    rawHtml.isNotEmpty() -> {
                        htmlContent = rawHtml
                        if (rawProjectDir.isNotEmpty()) {
                            baseDir = MediaPathResolver.resolveExistingDirectory(context, rawProjectDir)
                        }
                    }
                    rawHtmlPath.isNotEmpty() -> {
                        val maybeDir = MediaPathResolver.resolveExistingDirectory(context, rawHtmlPath)
                        val entryFile = if (maybeDir != null && maybeDir.isDirectory) {
                            resolveHtmlEntryInDirectory(maybeDir) ?: File(maybeDir, "index.html")
                        } else {
                            MediaPathResolver.resolveExistingFile(context, rawHtmlPath)
                        }
                        if (!entryFile.isFile) {
                            throw DeviceActionException(
                                DeviceDenial(DeviceDenial.NOT_FOUND, "未找到 HTML 入口文件：${entryFile.name}", stage = "validation"),
                            )
                        }
                        baseDir = entryFile.parentFile
                        htmlContent = entryFile.readText(Charsets.UTF_8)
                    }
                    else -> {
                        val dir = MediaPathResolver.resolveExistingDirectory(context, rawProjectDir)
                            ?: throw DeviceActionException(
                                DeviceDenial(DeviceDenial.NOT_FOUND, "项目目录不存在：$rawProjectDir", stage = "validation"),
                            )
                        val entryFile = resolveHtmlEntryInDirectory(dir)
                            ?: throw DeviceActionException(
                                DeviceDenial(DeviceDenial.NOT_FOUND, "项目目录中缺少 index.html：$rawProjectDir", stage = "validation"),
                            )
                        baseDir = dir
                        htmlContent = entryFile.readText(Charsets.UTF_8)
                    }
                }
                val resolvedBaseDir = baseDir
                StudioTimelineIr.compileHyperFramesHtml(
                    html = htmlContent,
                    baseDir = resolvedBaseDir,
                    overrides = spec,
                )
            }
            else -> StudioTimelineIr.parseTimelineJson(spec = spec)
        }

        var resolvedIr = ir
        val rawOutPathForContainer = spec.optString("outputPath", "").takeIf { !spec.isNull("outputPath") && it.isNotBlank() }
            ?: spec.optJSONObject("output")?.let { o -> o.optString("path", "").takeIf { !o.isNull("path") && it.isNotBlank() } }
            ?: spec.optString("output", "").takeIf { !spec.isNull("output") && it.isNotBlank() && !it.trim().startsWith("{") }
        val resolvedContainer = PiMuxerFactory.resolveContainer(
            rawContainer = if (resolvedIr.hasExplicitContainer) resolvedIr.container else null,
            outputPath = rawOutPathForContainer,
        )
        if (resolvedContainer.id != resolvedIr.container) {
            resolvedIr = resolvedIr.copy(container = resolvedContainer.id)
        }

        var firstClipDisplaySize: Pair<Int, Int>? = null
        if (resolvedIr.sourceKind == "timeline" && resolvedIr.videoClips.isNotEmpty()) {
            firstClipDisplaySize = probeFirstClipDisplaySize(context, baseDir, resolvedIr.videoClips.first())
            if (!resolvedIr.hasExplicitSize && firstClipDisplaySize != null) {
                val (dw, dh) = firstClipDisplaySize
                val evenW = StudioTimelineIr.alignEven(dw)
                val evenH = StudioTimelineIr.alignEven(dh)
                resolvedIr = resolvedIr.copy(
                    width = evenW,
                    height = evenH,
                    authoredWidth = evenW,
                    authoredHeight = evenH,
                )
            }
        }

        val scaledIr = if (previewMode) {
            val scale = min(1.0, 720.0 / max(resolvedIr.width, resolvedIr.height).coerceAtLeast(1).toDouble())
            resolvedIr.copy(
                width = StudioTimelineIr.alignEven((resolvedIr.width * scale).roundToInt().coerceAtLeast(128)),
                height = StudioTimelineIr.alignEven((resolvedIr.height * scale).roundToInt().coerceAtLeast(128)),
                fps = min(resolvedIr.fps, 24),
                quality = "fast",
            )
        } else {
            resolvedIr
        }

        val explicitResize = if (previewMode) {
            true
        } else if (!scaledIr.hasExplicitSize) {
            false
        } else if (firstClipDisplaySize != null) {
            val (dw, dh) = firstClipDisplaySize
            abs(scaledIr.width - dw) > 2 || abs(scaledIr.height - dh) > 2
        } else {
            true
        }

        val initialPlan = StudioSmartPlanner.plan(
            context = context,
            ir = scaledIr,
            baseDir = baseDir,
            explicitResize = explicitResize,
        )

        val hasExplicitTopDur = (spec.optJSONObject("output")?.optLong("durationMs", 0L) ?: 0L) > 0L ||
            spec.optLong("durationMs", 0L) > 0L

        // Reconcile actual probed clip/audio durations when durationMs was omitted so reported durationMs
        // and audio clamping match actual media lengths — while preserving hasExplicitDuration & explicit timelineStartMs!
        val reconciledIr = if (scaledIr.videoClips.isNotEmpty()) {
            var cursor = 0L
            val updatedClips = ArrayList<StudioTimelineIr.VideoClipIr>(scaledIr.videoClips.size)
            for (idx in scaledIr.videoClips.indices) {
                val clip = scaledIr.videoClips[idx]
                val probeDur = initialPlan.clipProbes.getOrNull(idx)?.durationMs ?: 0L
                val effectiveDur = clip.durationMs
                    ?: if (probeDur > 0L) ((probeDur - clip.inMs).coerceAtLeast(100L) / clip.speed).roundToLong() else 3000L
                val startMs = if (idx == 0 || clip.hasExplicitTimelineStart || scaledIr.sourceKind == "hyperframes_html") {
                    clip.timelineStartMs
                } else {
                    cursor
                }
                cursor = max(cursor, startMs + effectiveDur)
                updatedClips.add(clip.copy(timelineStartMs = startMs, durationMs = effectiveDur))
            }
            val finalDur = when {
                hasExplicitTopDur -> scaledIr.durationMs
                scaledIr.sourceKind == "hyperframes_html" && scaledIr.hasExplicitDuration -> max(scaledIr.durationMs, cursor).coerceAtLeast(100L)
                else -> cursor.coerceAtLeast(100L)
            }
            scaledIr.copy(videoClips = updatedClips, durationMs = finalDur, hasExplicitDuration = true)
        } else if (scaledIr.audioTracks.isNotEmpty() && !hasExplicitTopDur && (scaledIr.sourceKind == "timeline" || !scaledIr.hasExplicitDuration)) {
            var maxAudioEnd = 0L
            val updatedAudio = ArrayList<StudioTimelineIr.AudioTrackIr>(scaledIr.audioTracks.size)
            for (track in scaledIr.audioTracks) {
                val effectiveDur = track.durationMs ?: runCatching {
                    val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, track.src)
                    val p = StudioSmartPlanner.probeUri(context, uri)
                    if (p.durationMs > 0L) (p.durationMs - track.inMs).coerceAtLeast(100L) else null
                }.getOrNull()
                if (effectiveDur != null) {
                    maxAudioEnd = max(maxAudioEnd, track.timelineStartMs + effectiveDur)
                }
                updatedAudio.add(track.copy(durationMs = effectiveDur))
            }
            val finalDur = if (maxAudioEnd > 0L) maxAudioEnd else scaledIr.durationMs
            scaledIr.copy(
                audioTracks = updatedAudio,
                durationMs = finalDur,
                hasExplicitDuration = scaledIr.hasExplicitDuration || maxAudioEnd > 0L,
            )
        } else {
            scaledIr
        }

        val reconciledPass = StudioSmartPlanner.evaluatePassthrough(reconciledIr, initialPlan.clipProbes, explicitResize)
        val reconciledTier = StudioSmartPlanner.selectTier(reconciledIr, reconciledPass)
        val finalPlan = initialPlan.copy(
            tier = reconciledTier,
            passthrough = reconciledPass,
            segmentFingerprint = StudioSmartPlanner.computeInputFingerprint(context, reconciledIr, baseDir),
        )

        return CompiledStudioJob(reconciledIr, finalPlan, baseDir)
    }

    private fun probeFirstClipDisplaySize(
        context: Context,
        baseDir: File?,
        clip: StudioTimelineIr.VideoClipIr,
    ): Pair<Int, Int>? = runCatching {
        val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, clip.src)
        if (clip.isImage) {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (uri.scheme == "file" && uri.path != null) {
                BitmapFactory.decodeFile(uri.path, opts)
            } else {
                context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            }
            if (opts.outWidth > 0 && opts.outHeight > 0) {
                val orient = runCatching {
                    val filePath = uri.path
                    if (uri.scheme == "file" && filePath != null) {
                        ExifInterface(filePath).getAttributeInt(
                            ExifInterface.TAG_ORIENTATION,
                            ExifInterface.ORIENTATION_NORMAL,
                        )
                    } else {
                        context.contentResolver.openInputStream(uri)?.use { stream ->
                            ExifInterface(stream).getAttributeInt(
                                ExifInterface.TAG_ORIENTATION,
                                ExifInterface.ORIENTATION_NORMAL,
                            )
                        } ?: ExifInterface.ORIENTATION_NORMAL
                    }
                }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
                val swaps = orient == ExifInterface.ORIENTATION_ROTATE_90 ||
                    orient == ExifInterface.ORIENTATION_ROTATE_270 ||
                    orient == ExifInterface.ORIENTATION_TRANSPOSE ||
                    orient == ExifInterface.ORIENTATION_TRANSVERSE
                if (swaps) opts.outHeight to opts.outWidth else opts.outWidth to opts.outHeight
            } else {
                null
            }
        } else {
            val probe = StudioSmartPlanner.probeUri(context, uri)
            if (probe.valid && probe.hasVideo && probe.width > 0 && probe.height > 0) {
                if (probe.rotation == 90 || probe.rotation == 270) {
                    probe.height to probe.width
                } else {
                    probe.width to probe.height
                }
            } else {
                null
            }
        }
    }.getOrNull()

    fun check(context: Context, spec: JSONObject): JSONObject {
        val compiled = try {
            compileAndPlan(context, spec, previewMode = false)
        } catch (err: DeviceActionException) {
            if (err.denial.code == DeviceDenial.NOT_FOUND) {
                val iss = StudioTimelineIr.LintIssue(
                    severity = "error",
                    rule = "missing-source",
                    message = err.denial.reason,
                    fix = "请检查 htmlPath / projectDir 或素材路径是否存在。",
                )
                return JSONObject()
                    .put("valid", false)
                    .put("issues", JSONArray().put(iss.toJson()))
            }
            throw err
        }
        val ir = compiled.ir
        val plan = compiled.plan
        val allIssues = ArrayList(ir.issues)

        fun verifySourceExists(label: String, src: String) {
            val res = runCatching { StudioSmartPlanner.resolveMediaUri(context, compiled.baseDir, src) }
            val uri = res.getOrNull()
            if (uri == null) {
                allIssues.add(
                    StudioTimelineIr.LintIssue(
                        severity = "error",
                        rule = "missing-source",
                        message = "${label}不存在或无法访问：$src",
                    ),
                )
            } else if (uri.scheme == "file" && uri.path?.let { !File(it).isFile } == true) {
                allIssues.add(
                    StudioTimelineIr.LintIssue(
                        severity = "error",
                        rule = "missing-source",
                        message = "${label}文件不存在：$src",
                    ),
                )
            }
        }

        for ((i, c) in ir.videoClips.withIndex()) {
            verifySourceExists("clips[$i]", c.src)
            val probe = plan.clipProbes.getOrNull(i)
            if (probe != null && probe.valid && probe.hasVideo && !probe.decoderSupported) {
                allIssues.add(
                    StudioTimelineIr.LintIssue(
                        severity = "error",
                        rule = "unsupported-video-format",
                        message = "clips[$i]（${c.src}）：${probe.decoderIssue ?: "视频编码格式不被本机解码器支持。"}",
                        fix = "请先将源视频转为 H.264 4:2:0 (yuv420p) 再渲染，例如：ffmpeg -i input.mp4 -c:v libx264 -pix_fmt yuv420p -c:a copy fixed.mp4",
                    ),
                )
            }
        }
        for ((i, a) in ir.audioTracks.withIndex()) verifySourceExists("audioTracks[$i]", a.src)

        if (ir.hasHtmlGraphics && ir.assembledHtml != null && spec.optBoolean("layoutAudit", true)) {
            allIssues.addAll(auditHtmlLayout(context.applicationContext, ir, compiled.baseDir))
        }

        val issuesArr = JSONArray()
        for (iss in allIssues) issuesArr.put(iss.toJson())
        val valid = allIssues.none { it.severity == "error" }
        return JSONObject()
            .put("valid", valid)
            .put("sourceKind", ir.sourceKind)
            .put("compositionId", ir.compositionId)
            .put("width", ir.width)
            .put("height", ir.height)
            .put("fps", ir.fps)
            .put("durationMs", ir.durationMs)
            .put("container", ir.container)
            .put("tier", plan.tier.id)
            .put("plan", plan.toJson())
            .put("videoClipCount", ir.videoClips.size)
            .put("audioTrackCount", ir.audioTracks.size)
            .put("hasHtmlGraphics", ir.hasHtmlGraphics)
            .put("htmlIsStaticPromotable", ir.htmlIsStaticPromotable)
            .put("issues", issuesArr)
    }

    /**
     * Lightweight real-Blink DOM layout audit (zero Bitmap allocation, zero MediaCodec) for `studio check`.
     * Evaluates `getBoundingClientRect()` at steady sample timestamps to catch zero-width collapsed text
     * containers (e.g. `#tag3`, `#reveal` collapsing to 0px) and text clipped outside composition bounds.
     */
    private fun auditHtmlLayout(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        baseDir: File?,
    ): List<StudioTimelineIr.LintIssue> {
        val html = ir.assembledHtml ?: return emptyList()
        if (!webViewSemaphore.tryAcquire(5, TimeUnit.SECONDS)) return emptyList()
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
              var W = $authoredW, H = $authoredH;
              var times = ${JSONArray(sampleTimesMs)};
              var issues = [];
              var seen = {};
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
              for (var ti = 0; ti < times.length; ti++) {
                var tMs = times[ti];
                try { if (window.__piStudioSeek) window.__piStudioSeek(tMs); } catch(e){}
                try { if (document.body) void document.body.offsetHeight; } catch(e){}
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
              return JSON.stringify(issues.slice(0, 12));
            })();
        """.trimIndent()

        try {
            postMainDelayed(0L) {
                try {
                    val wv = WebView(StudioGpuEffects.create160DpiContext(context)).apply {
                        setBackgroundColor(Color.TRANSPARENT)
                        setInitialScale(100)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.useWideViewPort = true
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
            latch.await(4, TimeUnit.SECONDS)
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
            webViewSemaphore.release()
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
            val msg = if (rule == "layout-collapsed-element") {
                "在 ${tMs}ms 处元素 `$sel`（文本「$txt」）宽高塌陷为 ${o.optDouble("width")}×${o.optDouble("height")}px，文字会被裁切或不可见。"
            } else {
                val dirs = buildList {
                    val l = o.optInt("ovLeft"); if (l > 0) add("左超出 ${l}px")
                    val r = o.optInt("ovRight"); if (r > 0) add("右超出 ${r}px")
                    val t = o.optInt("ovTop"); if (t > 0) add("上超出 ${t}px")
                    val b = o.optInt("ovBottom"); if (b > 0) add("下超出 ${b}px")
                }.joinToString("、")
                "在 ${tMs}ms 处元素 `$sel`（文本「$txt」）超出 ${authoredW}×${authoredH} 画布边界（$dirs）。"
            }
            val fix = if (rule == "layout-collapsed-element") {
                "请为 `$sel` 指定明确宽度/flex 约束或移除导致 0 宽塌陷的样式（如未设宽度的 absolute/inline-flex）。"
            } else {
                "请收紧 `$sel` 的定位、字号或 padding，使文字完整落在 ${authoredW}×${authoredH} 安全区内。"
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

    fun still(context: Context, spec: JSONObject): JSONObject {
        val compiled = compileAndPlan(context, spec, previewMode = false)
        val ir = compiled.ir
        val (timeMs, stillTimeWarning) = resolveStillTimeMs(spec.optLong("timeMs", 0L), ir)
        val format = spec.optString("format", "png").trim().lowercase(Locale.US)
        val ext = when (format) {
            "jpg", "jpeg" -> "jpg"
            "webp" -> "webp"
            else -> "png"
        }
        val explicitOut = spec.optString("outputPath", "").ifBlank { spec.optString("output", "") }.trim()
        val outFile = MediaPathResolver.resolveOutputFile(
            context = context,
            raw = explicitOut.ifBlank { ".pi-studio-tmp/studio_still_${System.currentTimeMillis()}.$ext" },
            defaultName = "studio_still_${System.currentTimeMillis()}.$ext",
        )
        outFile.parentFile?.mkdirs()

        val compressFmt = when (ext) {
            "jpg" -> Bitmap.CompressFormat.JPEG
            "webp" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            else -> Bitmap.CompressFormat.PNG
        }
        val quality = spec.optInt("quality", if (ext == "png") 100 else 92).coerceIn(10, 100)

        val bmp = renderDirectStillBitmap(
            context = context.applicationContext,
            compiled = compiled,
            timeMs = timeMs,
        )
        try {
            FileOutputStream(outFile).use { fos ->
                bmp.compress(compressFmt, quality, fos)
            }
        } finally {
            runCatching { if (!bmp.isRecycled) bmp.recycle() }
        }

        val guestOut = MediaPathResolver.toGuestPath(context, outFile)
        val fileLen = outFile.length()
        val result = JSONObject()
            .put("path", guestOut)
            .put("outputPath", guestOut)
            .put("hostPath", outFile.absolutePath)
            .put("bytes", fileLen)
            .put("sizeBytes", fileLen)
            .put("width", ir.width)
            .put("height", ir.height)
            .put("timeMs", timeMs)
            .put("format", ext)
        attachWarnings(result, ir, compiled.plan, listOfNotNull(stillTimeWarning))
        return result
    }

    /**
     * Direct, zero-MediaCodec, zero-Muxer frame-accurate still compositor (<300ms):
     * decodes active `<video>` / `<img>` clip(s) at `timeMs` matching Media3 `LAYOUT_SCALE_TO_FIT`,
     * and composites the true-alpha HyperFrames HTML overlay on top.
     */
    private fun renderDirectStillBitmap(
        context: Context,
        compiled: CompiledStudioJob,
        timeMs: Long,
    ): Bitmap {
        val ir = compiled.ir
        val hasHtml = ir.assembledHtml != null && ir.hasHtmlGraphics
        val hasVideo = ir.videoClips.isNotEmpty()

        // Pure HTML (no <video>): capture directly on opaque canvas
        if (hasHtml && !hasVideo) {
            return captureHtmlStillBitmap(
                context = context,
                html = ir.assembledHtml,
                baseDir = compiled.baseDir,
                authoredW = ir.authoredWidth,
                authoredH = ir.authoredHeight,
                outW = ir.width,
                outH = ir.height,
                timeMs = timeMs,
                transparentBg = false,
            )
        }

        val canvasBmp = Bitmap.createBitmap(ir.width, ir.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(canvasBmp)
        canvas.drawColor(ir.backgroundColorArgb)

        var htmlOverlayBmp: Bitmap? = null
        if (hasHtml) {
            htmlOverlayBmp = captureHtmlStillBitmap(
                context = context,
                html = ir.assembledHtml,
                baseDir = compiled.baseDir,
                authoredW = ir.authoredWidth,
                authoredH = ir.authoredHeight,
                outW = ir.width,
                outH = ir.height,
                timeMs = timeMs,
                transparentBg = true,
            )
        }

        try {
            if (hasVideo) {
                val activeClips = selectActiveClipsAtTime(ir.videoClips, timeMs, ir.durationMs)
                for (clip in activeClips) {
                    val localMs = (timeMs - clip.timelineStartMs).coerceAtLeast(0L)
                    val srcTimeMs = clip.inMs + (localMs.toDouble() * clip.speed.toDouble()).roundToLong()
                    val effRect = clip.rect ?: StudioTimelineIr.NormalizedRect()
                    val targetW = (effRect.w * ir.width).roundToInt().coerceIn(64, ir.width)
                    val targetH = (effRect.h * ir.height).roundToInt().coerceIn(64, ir.height)
                    val rawBmp = decodeClipSourceBitmap(context, compiled.baseDir, clip, srcTimeMs, targetW, targetH)
                    if (rawBmp != null) {
                        try {
                            drawClipBitmapFitToCanvas(
                                canvas = canvas,
                                srcBmp = rawBmp,
                                canvasW = ir.width,
                                canvasH = ir.height,
                                rect = clip.rect,
                            )
                        } finally {
                            runCatching { if (!rawBmp.isRecycled) rawBmp.recycle() }
                        }
                    }
                }
            }
            if (htmlOverlayBmp != null) {
                canvas.drawBitmap(htmlOverlayBmp, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
            }
            return canvasBmp
        } catch (t: Throwable) {
            runCatching { if (!canvasBmp.isRecycled) canvasBmp.recycle() }
            throw t
        } finally {
            runCatching { htmlOverlayBmp?.let { if (!it.isRecycled) it.recycle() } }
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

    private fun roundToEvenDim(v: Int): Int {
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
            // Primary: official Media3 FrameExtractor (hardware GPU decode + HDR->SDR tone-map + GPU scale)
            val media3Bmp = runCatching {
                FrameExtractor.Builder(context.applicationContext, MediaItem.fromUri(uri))
                    .setSeekParameters(SeekParameters.EXACT)
                    .setEffects(listOf(Presentation.createForWidthAndHeight(evenW, evenH, Presentation.LAYOUT_SCALE_TO_FIT)))
                    .build()
                    .use { extractor ->
                        val frame = extractor.getFrame(tsMs).get(12L, TimeUnit.SECONDS)
                        val src = frame.bitmap
                        if (!src.isRecycled) src.copy(Bitmap.Config.ARGB_8888, false) else null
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
    private fun extractVerifyFramesBatch(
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

    private fun captureHtmlStillBitmap(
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
        PiWebViewBootstrap.ensureWholeDocumentDraw()
        if (!webViewSemaphore.tryAcquire(20, TimeUnit.SECONDS)) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧渲染队列繁忙，请稍后重试。", stage = "still"))
        }
        val mainHandler = Handler(Looper.getMainLooper())
        val callbackToken = Any()
        val disposed = AtomicBoolean(false)
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        val latch = CountDownLatch(1)
        val bmpRef = AtomicReference<Bitmap?>(null)
        val errRef = AtomicReference<Throwable?>(null)
        val wvRef = AtomicReference<WebView?>(null)
        val presRef = AtomicReference<android.app.Presentation?>(null)
        val vdRef = AtomicReference<VirtualDisplay?>(null)
        val readerRef = AtomicReference<ImageReader?>(null)
        val captureTriggered = AtomicBoolean(false)
        val stripped = StudioTimelineIr.stripManagedMediaSrcForOverlay(
            html = html,
            stripVideo = transparentBg,
            stripAudio = true,
        )
        val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"

        fun postMainDelayed(delayMs: Long, block: () -> Unit) {
            if (disposed.get()) return
            val msg = Message.obtain(mainHandler) {
                if (!disposed.get()) block()
            }
            msg.obj = callbackToken
            mainHandler.sendMessageDelayed(msg, delayMs.coerceAtLeast(0L))
        }

        fun readBitmapFromReaderOrView(wv: WebView, reader: ImageReader?): Bitmap {
            if (!transparentBg && reader != null) {
                val img = runCatching { reader.acquireLatestImage() }.getOrNull()
                if (img != null) {
                    try {
                        val plane = img.planes[0]
                        val buf = plane.buffer
                        val pixelStride = plane.pixelStride.coerceAtLeast(4)
                        val rowStride = plane.rowStride
                        val rowBytes = outW * 4
                        val outBmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                        if (pixelStride == 4 && rowStride == rowBytes && buf.remaining() >= rowBytes * outH) {
                            buf.rewind()
                            outBmp.copyPixelsFromBuffer(buf)
                        } else {
                            // Row-by-row copy safely handles non-zero rowPadding on Qualcomm/Mali/Mediatek
                            // where the final row has no trailing padding in plane.buffer.
                            val packed = ByteArray(rowBytes * outH)
                            val rowBuf = ByteArray(rowStride.coerceAtLeast(rowBytes))
                            val limit = buf.limit()
                            for (row in 0 until outH) {
                                val srcOffset = row * rowStride
                                if (srcOffset >= limit) break
                                val readable = min(rowBytes, limit - srcOffset)
                                buf.position(srcOffset)
                                if (pixelStride == 4) {
                                    buf.get(packed, row * rowBytes, readable)
                                } else {
                                    val strideRead = min(rowStride, limit - srcOffset)
                                    buf.get(rowBuf, 0, strideRead)
                                    val dstBase = row * rowBytes
                                    for (col in 0 until outW) {
                                        val sIdx = col * pixelStride
                                        if (sIdx + 3 >= strideRead) break
                                        val dIdx = dstBase + col * 4
                                        packed[dIdx] = rowBuf[sIdx]
                                        packed[dIdx + 1] = rowBuf[sIdx + 1]
                                        packed[dIdx + 2] = rowBuf[sIdx + 2]
                                        packed[dIdx + 3] = rowBuf[sIdx + 3]
                                    }
                                }
                            }
                            outBmp.copyPixelsFromBuffer(ByteBuffer.wrap(packed))
                        }
                        return outBmp
                    } finally {
                        runCatching { img.close() }
                    }
                }
            }
            val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(if (transparentBg) Color.TRANSPARENT else Color.BLACK)
            val canvas = Canvas(bmp)
            wv.draw(canvas)
            return bmp
        }

        try {
            postMainDelayed(0L) {
                try {
                    val activity = PiActivityTracker.currentActivity()
                    val dm = if (transparentBg) null else context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                    var usePresentation = false
                    var hostContext: Context = StudioGpuEffects.create160DpiContext(context)
                    var vd: VirtualDisplay? = null

                    if (!transparentBg && activity != null && !activity.isFinishing && !activity.isDestroyed && dm != null) {
                        val r = ImageReader.newInstance(outW, outH, PixelFormat.RGBA_8888, 2)
                        val createdVd = dm.createVirtualDisplay(
                            "PiStudioStill_${System.nanoTime()}",
                            outW,
                            outH,
                            160,
                            r.surface,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                        )
                        if (createdVd != null) {
                            vd = createdVd
                            readerRef.set(r)
                            vdRef.set(createdVd)
                            hostContext = activity.createDisplayContext(createdVd.display)
                            usePresentation = true
                        } else {
                            runCatching { r.close() }
                        }
                    }

                    val wv = WebView(hostContext).apply {
                        setBackgroundColor(if (transparentBg) Color.TRANSPARENT else Color.BLACK)
                        if (!usePresentation) setInitialScale(100)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = false
                        settings.cacheMode = WebSettings.LOAD_NO_CACHE
                        settings.textZoom = 100
                        settings.offscreenPreRaster = true
                        setLayerType(
                            if (usePresentation) View.LAYER_TYPE_HARDWARE else View.LAYER_TYPE_SOFTWARE,
                            null,
                        )
                    }
                    wvRef.set(wv)

                    fun triggerCapture() {
                        if (!captureTriggered.compareAndSet(false, true) || disposed.get()) return
                        wv.evaluateJavascript("(function(){try{window.__piStudioWaitReady&&window.__piStudioWaitReady();}catch(e){}})();") {
                            var assetTries = 0
                            fun seekAndGrab() {
                                if (disposed.get()) return
                                // 2-pass deterministic seek: pass 1 reveals timed clips/badges/stamps & triggers
                                // font/CSS animation creation; pass 2 locks any newly created animations/rAF state
                                // to exact `timeMs` before capture (fixes early-frame missing text/stamps in still).
                                wv.evaluateJavascript("window.__piStudioSeek ? window.__piStudioSeek($timeMs) : '1';") { rawRes ->
                                    val statusCode = rawRes?.trim()?.removeSurrounding("\"")?.toIntOrNull() ?: 1
                                    fun settleAndGrab() {
                                        if (disposed.get()) return
                                        val firstSettleMs = if (usePresentation) 100L else 48L
                                        postMainDelayed(firstSettleMs) {
                                            wv.evaluateJavascript("window.__piStudioSeek ? window.__piStudioSeek($timeMs) : '1';") {
                                                if (disposed.get()) return@evaluateJavascript
                                                wv.invalidate()
                                                val finalSettleMs = if (usePresentation) 48L else 16L
                                                postMainDelayed(finalSettleMs) {
                                                    try {
                                                        bmpRef.set(readBitmapFromReaderOrView(wv, readerRef.get()))
                                                    } catch (t: Throwable) {
                                                        errRef.set(t)
                                                    } finally {
                                                        latch.countDown()
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    if (statusCode == 2) {
                                        var pTries = 0
                                        fun pollSeek() {
                                            if (disposed.get()) return
                                            if (pTries >= 25) {
                                                settleAndGrab()
                                                return
                                            }
                                            pTries++
                                            wv.evaluateJavascript("window.__piStudioSeekPending === 0 ? '1' : '0'") { d ->
                                                if (d?.contains("1") == true) settleAndGrab() else postMainDelayed(16L) { pollSeek() }
                                            }
                                        }
                                        postMainDelayed(12L) { pollSeek() }
                                    } else {
                                        settleAndGrab()
                                    }
                                }
                            }
                            fun pollAssets() {
                                if (disposed.get()) return
                                if (assetTries >= 150) {
                                    seekAndGrab()
                                    return
                                }
                                assetTries++
                                wv.evaluateJavascript("window.__piStudioAssetsReady === true ? '1' : '0'") { res ->
                                    if (res?.contains("1") == true) {
                                        seekAndGrab()
                                    } else {
                                        postMainDelayed(40L) { pollAssets() }
                                    }
                                }
                            }
                            postMainDelayed(24L) { pollAssets() }
                        }
                    }

                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            val req = request ?: return null
                            return WebViewLocalMediaResponder.intercept(context, req, baseDir, allowLocalMedia = true, requestCwd = capturedCwd)
                        }

                        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                            errRef.compareAndSet(null, IllegalStateException("WebView render process exited during still capture"))
                            if (view != null && wvRef.compareAndSet(view, null)) {
                                runCatching { view.destroy() }
                            }
                            latch.countDown()
                            return true
                        }

                        override fun onPageCommitVisible(view: WebView?, url: String?) {
                            // Safety fallback ONLY if an external subresource stalls onPageFinished;
                            // 4.5s avoids cutting off local stylesheet / @font-face loading on cold start.
                            postMainDelayed(4500L) { triggerCapture() }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            triggerCapture()
                        }
                    }

                    if (usePresentation && vd != null && activity != null) {
                        val pres = object : android.app.Presentation(activity, vd.display) {
                            override fun onCreate(savedInstanceState: android.os.Bundle?) {
                                super.onCreate(savedInstanceState)
                                setContentView(wv, android.view.ViewGroup.LayoutParams(outW, outH))
                            }
                        }
                        presRef.set(pres)
                        try {
                            pres.show()
                        } catch (_: Throwable) {
                            usePresentation = false
                            runCatching { pres.dismiss() }
                            presRef.set(null)
                            runCatching { vdRef.getAndSet(null)?.release() }
                            runCatching { readerRef.getAndSet(null)?.close() }
                            wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                            wv.setInitialScale(100)
                            wv.measure(
                                View.MeasureSpec.makeMeasureSpec(outW, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(outH, View.MeasureSpec.EXACTLY),
                            )
                            wv.layout(0, 0, outW, outH)
                        }
                    } else {
                        wv.measure(
                            View.MeasureSpec.makeMeasureSpec(outW, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(outH, View.MeasureSpec.EXACTLY),
                        )
                        wv.layout(0, 0, outW, outH)
                    }

                    val prepared = StudioGpuEffects.injectDeterministicClockShim(
                        html = stripped,
                        authoredW = authoredW,
                        authoredH = authoredH,
                        renderW = outW,
                        renderH = outH,
                        transparentBg = transparentBg,
                        disableWillChange = !usePresentation,
                    )
                    wv.loadDataWithBaseURL(baseUrl, prepared, "text/html", "UTF-8", null)
                } catch (t: Throwable) {
                    errRef.set(t)
                    latch.countDown()
                }
            }

            if (!latch.await(15, TimeUnit.SECONDS)) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧渲染超时（15s）。", stage = "still"))
            }
            errRef.get()?.let {
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧渲染失败：${it.message}", stage = "still"))
            }
            return bmpRef.get()
                ?: throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "静帧渲染未生成图像。", stage = "still"))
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
            webViewSemaphore.release()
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
                    resolveHtmlEntryInDirectory(maybeDir) ?: throw DeviceActionException(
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
                val f = resolveHtmlEntryInDirectory(dir)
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

        if (!webViewSemaphore.tryAcquire(20, TimeUnit.SECONDS)) {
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
                    var hostContext: Context = StudioGpuEffects.create160DpiContext(appContext)
                    var vd: VirtualDisplay? = null

                    if (activity != null && !activity.isFinishing && !activity.isDestroyed && dm != null) {
                        val r = ImageReader.newInstance(viewportW, 1600, PixelFormat.RGBA_8888, 2)
                        val createdVd = dm.createVirtualDisplay(
                            "PiStudioPdf_${System.nanoTime()}",
                            viewportW,
                            1600,
                            160,
                            r.surface,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                        )
                        if (createdVd != null) {
                            vd = createdVd
                            readerRef.set(r)
                            vdRef.set(createdVd)
                            hostContext = activity.createDisplayContext(createdVd.display)
                            usePresentation = true
                        } else {
                            runCatching { r.close() }
                        }
                    }

                    val wv = WebView(hostContext).apply {
                        setBackgroundColor(options.backgroundColor)
                        if (!usePresentation) setInitialScale(100)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = false
                        settings.cacheMode = WebSettings.LOAD_NO_CACHE
                        settings.textZoom = 100
                        settings.offscreenPreRaster = true
                        setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                    }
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

                    if (usePresentation && vd != null && activity != null) {
                        val pres = object : android.app.Presentation(activity, vd.display) {
                            override fun onCreate(savedInstanceState: android.os.Bundle?) {
                                super.onCreate(savedInstanceState)
                                setContentView(wv, android.view.ViewGroup.LayoutParams(viewportW, 1600))
                            }
                        }
                        presRef.set(pres)
                        try {
                            pres.show()
                        } catch (_: Throwable) {
                            runCatching { pres.dismiss() }
                            presRef.set(null)
                            runCatching { vdRef.getAndSet(null)?.release() }
                            runCatching { readerRef.getAndSet(null)?.close() }
                            wv.setInitialScale(100)
                            wv.measure(
                                View.MeasureSpec.makeMeasureSpec(viewportW, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY),
                            )
                            wv.layout(0, 0, viewportW, 1600)
                        }
                    } else {
                        wv.measure(
                            View.MeasureSpec.makeMeasureSpec(viewportW, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY),
                        )
                        wv.layout(0, 0, viewportW, 1600)
                    }

                    wv.loadDataWithBaseURL(baseUrl, htmlContent, "text/html", "UTF-8", null)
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
            webViewSemaphore.release()
        }
    }

    fun startRender(
        context: Context,
        spec: JSONObject,
        previewMode: Boolean = false,
    ): JSONObject {
        val appContext = context.applicationContext
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        val compiled = compileAndPlan(appContext, spec, previewMode = previewMode)
        val ir = compiled.ir
        val plan = compiled.plan

        if (ir.hasBlockingErrors()) {
            val first = ir.issues.first { it.severity == "error" }
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "编译校验失败（${first.rule}）：${first.message}", stage = "validation"),
            )
        }
        val badProbeIdx = plan.clipProbes.indexOfFirst { it.valid && it.hasVideo && !it.decoderSupported }
        if (badProbeIdx >= 0) {
            val badProbe = plan.clipProbes[badProbeIdx]
            val clipSrc = ir.videoClips.getOrNull(badProbeIdx)?.src.orEmpty()
            throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "源视频不支持解码（clips[$badProbeIdx] $clipSrc）：${badProbe.decoderIssue ?: "编码格式不被本机解码器支持。"} 建议先转为 H.264 4:2:0 (yuv420p) 后重试。",
                    stage = "validation",
                ),
            )
        }

        val rawOutPath = spec.optString("outputPath", "").ifBlank {
            spec.optJSONObject("output")?.optString("path", "").orEmpty()
        }.ifBlank { spec.optString("output", "") }.trim()

        val container = PiMuxerFactory.resolveContainer(ir.container, rawOutPath.ifBlank { null })
        val outFile = MediaPathResolver.resolveOutputFile(
            context = appContext,
            raw = rawOutPath.ifBlank { null },
            defaultName = "studio_${if (previewMode) "preview" else "render"}_${System.currentTimeMillis()}.${container.extension}",
        )
        outFile.parentFile?.mkdirs()

        val job = MediaJobManager.create(if (previewMode) "studio_preview" else "studio_render")
        val useCache = spec.optBoolean("useCache", true) && !container.isAudioOnly
        val verifyTimesMs = parseVerifyFrameTimes(spec, ir.durationMs)
        val waitSync = spec.optBoolean("sync", false)

        val task = Runnable {
            val startWallMs = System.currentTimeMillis()
            val tempFiles = Collections.synchronizedList(ArrayList<File>())
            val saveToGallery = spec.optBoolean("saveToGallery", false) ||
                spec.optJSONObject("output")?.optBoolean("saveToGallery", false) == true
            val overwriteGallery = when {
                spec.has("overwrite") && !spec.isNull("overwrite") -> spec.optBoolean("overwrite", true)
                spec.optJSONObject("output")?.let { it.has("overwrite") && !it.isNull("overwrite") } == true ->
                    spec.optJSONObject("output")?.optBoolean("overwrite", true) ?: true
                else -> true
            }
            val galleryAlbum = spec.optString("album", "").takeIf { !spec.isNull("album") && it.isNotBlank() }
                ?: spec.optJSONObject("output")?.let { o -> o.optString("album", "").takeIf { !o.isNull("album") && it.isNotBlank() } }

            fun maybeSaveToGallery(resultJson: JSONObject) {
                if (saveToGallery && outFile.isFile && !job.isCancelled) {
                    job.updateProgress(96, "saving_to_gallery")
                    runCatching {
                        app.pi.bridge.MediaLibraryEngine.saveToGallery(
                            context = appContext,
                            sourcePath = outFile.absolutePath,
                            displayName = null,
                            album = galleryAlbum,
                            overwrite = overwriteGallery,
                        )
                    }.onSuccess { saved ->
                        resultJson.put("gallery", saved)
                    }.onFailure { err ->
                        val warns = resultJson.optJSONArray("warnings") ?: JSONArray()
                        warns.put("写入相册失败（成片已保留在工作区）：${err.message}")
                        resultJson.put("warnings", warns)
                    }
                }
            }

            try {
                MediaPathResolver.withRequestCwd(appContext, capturedCwd) {
                    if (useCache && verifyTimesMs.isEmpty()) {
                        val cached = StudioSegmentCache.lookup(appContext, plan.segmentFingerprint)
                        if (cached != null) {
                            job.updateProgress(90, "cache_hit")
                            cached.copyTo(outFile, overwrite = true)
                            val elapsed = System.currentTimeMillis() - startWallMs
                            val hitJson = buildResultJson(
                                context = appContext,
                                outFile = outFile,
                                ir = ir,
                                plan = plan,
                                elapsedMs = elapsed,
                                cacheHit = true,
                                verifyFrames = emptyList(),
                                parallelUsed = 1,
                            )
                            maybeSaveToGallery(hitJson)
                            job.complete(hitJson)
                            return@withRequestCwd
                        }
                    }

                    val runtimeWarnings = ArrayList<String>()
                    job.updateProgress(5, plan.tier.id)
                    val capturedVerify = executeSinglePassRender(
                        context = appContext,
                        ir = ir,
                        plan = plan,
                        baseDir = compiled.baseDir,
                        container = container,
                        outFile = outFile,
                        verifyTimesMs = verifyTimesMs,
                        job = job,
                        tempFiles = tempFiles,
                        runtimeWarnings = runtimeWarnings,
                    )
                    val workersUsed = 1

                    if (useCache && container == PiMuxerFactory.OutputContainer.MP4 && outFile.isFile && outFile.length() > 1024L) {
                        StudioSegmentCache.store(appContext, plan.segmentFingerprint, outFile)
                    }

                    val elapsed = System.currentTimeMillis() - startWallMs
                    val resultJson = buildResultJson(
                        context = appContext,
                        outFile = outFile,
                        ir = ir,
                        plan = plan,
                        elapsedMs = elapsed,
                        cacheHit = false,
                        verifyFrames = capturedVerify,
                        parallelUsed = workersUsed,
                        runtimeWarnings = runtimeWarnings,
                    )
                    maybeSaveToGallery(resultJson)
                    job.complete(resultJson)
                }
            } catch (t: Throwable) {
                job.fail(t.message ?: t.javaClass.simpleName)
            } finally {
                val snapshot = synchronized(tempFiles) { ArrayList(tempFiles) }
                for (f in snapshot) runCatching { if (f.exists()) f.delete() }
            }
        }

        if (waitSync) {
            task.run()
            return job.toJson()
        }

        renderExecutor.submit(task)
        return JSONObject()
            .put("jobId", job.id)
            .put("status", "running")
            .put("tier", plan.tier.id)
            .put("outputPath", MediaPathResolver.toGuestPath(appContext, outFile))
            .put("plan", plan.toJson())
    }

    private fun executeSinglePassRender(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        baseDir: File?,
        container: PiMuxerFactory.OutputContainer,
        outFile: File,
        verifyTimesMs: List<Long>,
        job: MediaJobManager.JobHandle,
        tempFiles: MutableList<File>,
        segmentOffsetMs: Long = 0L,
        segmentDurationMs: Long = ir.durationMs,
        runtimeWarnings: MutableList<String> = ArrayList(),
    ): List<StudioGpuEffects.InPipelineFrameTapEffect.CapturedFrame> {
        if (container == PiMuxerFactory.OutputContainer.WAV) {
            val audioSeqs = ArrayList<EditedMediaItemSequence>()
            if (ir.videoClips.isNotEmpty()) {
                val sortedPairs = ir.videoClips.mapIndexed { idx, clip -> clip to plan.clipProbes.getOrNull(idx) }
                    .sortedBy { it.first.timelineStartMs }
                for ((clip, probe) in sortedPairs) {
                    if (!clip.hasAudio || clip.isImage) continue
                    if (probe != null && probe.valid && !probe.hasAudio) continue
                    val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, clip.src)
                    val mBuilder = MediaItem.Builder().setUri(uri)
                    val hasExplicitTrim = clip.inMs > 0L || clip.outMs != null || clip.hasExplicitDuration
                    val effOutMs = if (hasExplicitTrim) {
                        clip.outMs ?: clip.durationMs?.let { clip.inMs + (it * clip.speed).roundToLong().coerceAtLeast(1L) }
                    } else {
                        null
                    }
                    if (hasExplicitTrim) {
                        val cfg = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(clip.inMs.coerceAtLeast(0L))
                        if (effOutMs != null && effOutMs > clip.inMs) cfg.setEndPositionMs(effOutMs)
                        mBuilder.setClippingConfiguration(cfg.build())
                    }
                    val procs = ArrayList<AudioProcessor>()
                    val clipDur = clip.durationMs
                        ?: effOutMs?.let { ((it - clip.inMs) / clip.speed).roundToLong().coerceAtLeast(0L) }
                        ?: probe?.durationMs?.let { ((it - clip.inMs).coerceAtLeast(0L) / clip.speed).roundToLong() }
                        ?: 0L
                    val gainProc = StudioGpuEffects.StudioAudioGainFadeProcessor(
                        volume = clip.volume,
                        fadeInMs = clip.fadeInMs,
                        fadeOutMs = clip.fadeOutMs,
                        durationMs = clipDur,
                        timelineStartMs = clip.timelineStartMs,
                    )
                    if (!gainProc.isNoOp()) procs.add(gainProc)
                    val itemBuilder = EditedMediaItem.Builder(mBuilder.build())
                        .setRemoveVideo(true)
                        .apply {
                            if (abs(clip.speed - 1f) > 0.01f) {
                                setSpeed(constantSpeedProvider(clip.speed))
                            }
                            if (procs.isNotEmpty()) setEffects(Effects(procs, emptyList()))
                        }
                    val seqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
                    if (clip.timelineStartMs > 0L) {
                        seqBuilder.addGap(clip.timelineStartMs * 1000L)
                    }
                    seqBuilder.addItem(itemBuilder.build())
                    audioSeqs.add(seqBuilder.build())
                }
            }
            appendAudioTrackSequences(context, ir, baseDir, audioSeqs)
            if (audioSeqs.isEmpty()) {
                throw DeviceActionException(
                    DeviceDenial(DeviceDenial.BAD_REQUEST, "WAV 导出需要至少一条包含音频的片段或 audioTracks。", stage = "render"),
                )
            }
            MediaAnalyzerEngine.exportCompositionToWav(
                context = context,
                sequences = audioSeqs,
                compositionAudioProcessors = emptyList(),
                outputFile = outFile,
                job = job,
            )
            return emptyList()
        }

        val tapDir: File? = if (verifyTimesMs.isNotEmpty() && !container.isAudioOnly) {
            File(context.cacheDir, "studio_verify/${job.id}").apply { mkdirs() }
        } else {
            null
        }
        val frameTap: StudioGpuEffects.InPipelineFrameTapEffect? = if (tapDir != null && plan.tier != StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH) {
            StudioGpuEffects.InPipelineFrameTapEffect(verifyTimesMs, tapDir, maxWidth = 480)
        } else {
            null
        }

        val composition = buildMedia3Composition(
            context = context,
            ir = ir,
            plan = plan,
            baseDir = baseDir,
            container = container,
            tempFiles = tempFiles,
            frameTap = frameTap,
            segmentOffsetMs = segmentOffsetMs,
            segmentDurationMs = segmentDurationMs,
        )

        runTransformerSync(
            context = context,
            composition = composition,
            ir = ir,
            plan = plan,
            container = container,
            outFile = outFile,
            job = job,
            progressMin = 5,
            progressMax = if (ir.targetSizeMb != null) 78 else 96,
        )

        // Closed-loop size-budget convergence: when targetSizeMb is specified and hardware encoder
        // overshoots >2%, perform up to 2 tight-bitrate retry passes using measured output bytes.
        if (ir.targetSizeMb != null && !container.isAudioOnly && outFile.isFile) {
            val targetBytes = (ir.targetSizeMb * 1_000_000.0).toLong().coerceAtLeast(32_000L)
            val hasAudio = hasOutputAudio(ir, plan)
            val aBps = StudioSmartPlanner.resolveEffectiveAudioBitrate(
                explicitAudioBitrate = ir.audioBitrate,
                targetSizeMb = ir.targetSizeMb,
                durationMs = ir.durationMs,
                hasAudio = hasAudio,
            )
            var currentVideoBps = StudioSmartPlanner.resolveTargetBitrate(
                width = ir.width,
                height = ir.height,
                fps = ir.fps,
                quality = ir.quality,
                explicitBitrate = ir.bitrate,
                targetSizeMb = ir.targetSizeMb,
                durationMs = ir.durationMs,
                audioBitrate = aBps,
                hasAudio = hasAudio,
            )
            val maxRetries = 2
            for (attempt in 1..maxRetries) {
                val actualBytes = outFile.length()
                if (actualBytes <= (targetBytes * 1.02).toLong()) break
                val nextVideoBps = StudioSmartPlanner.computeRetryVideoBitrate(
                    currentVideoBps = currentVideoBps,
                    targetBytes = targetBytes,
                    actualBytes = actualBytes,
                    durationMs = ir.durationMs,
                    audioBitrateBps = aBps,
                    hasAudio = hasAudio,
                )
                if (nextVideoBps >= currentVideoBps) break
                currentVideoBps = nextVideoBps
                val pMin = if (attempt == 1) 79 else 88
                val pMax = if (attempt == 1) 87 else 96
                job.updateProgress(pMin, "size_budget_retry_$attempt")
                val retryComp = buildMedia3Composition(
                    context = context,
                    ir = ir,
                    plan = plan,
                    baseDir = baseDir,
                    container = container,
                    tempFiles = tempFiles,
                    frameTap = null,
                    segmentOffsetMs = segmentOffsetMs,
                    segmentDurationMs = segmentDurationMs,
                )
                runTransformerSync(
                    context = context,
                    composition = retryComp,
                    ir = ir,
                    plan = plan,
                    container = container,
                    outFile = outFile,
                    job = job,
                    progressMin = pMin,
                    progressMax = pMax,
                    bitrateOverrideBps = currentVideoBps,
                )
            }
            val finalBytes = outFile.length()
            if (finalBytes > (targetBytes * 1.05).toLong()) {
                val actualMb = String.format(Locale.US, "%.3f", finalBytes / 1_000_000.0)
                val targetMbStr = String.format(Locale.US, "%.3f", ir.targetSizeMb)
                runtimeWarnings.add(
                    "[target-size-floor] 受硬件编码器码率下限限制，输出体积 ${actualMb}MB 仍高于目标 ${targetMbStr}MB（可尝试降低分辨率或帧率）。",
                )
            }
        }

        frameTap?.awaitPendingEncodes(5_000L)
        val capturedByReq = LinkedHashMap<Long, StudioGpuEffects.InPipelineFrameTapEffect.CapturedFrame>()
        for (cf in frameTap?.capturedFrames.orEmpty()) {
            capturedByReq.putIfAbsent(cf.requestedMs, cf)
        }
        // Backfill any missing requested verifyFrames (e.g. Tier-0 passthrough or exact-end timestamps)
        // directly from the final encoded output file so callers ALWAYS receive the exact requested count.
        if (tapDir != null && verifyTimesMs.isNotEmpty() && outFile.isFile) {
            val targets = verifyTimesMs.distinct().sorted()
            val missingTargets = targets.filter { !capturedByReq.containsKey(it) }
            val extracted = if (missingTargets.isNotEmpty()) {
                extractVerifyFramesBatch(context, outFile, missingTargets, maxWidth = 480)
            } else {
                emptyMap()
            }
            for ((idx, reqMs) in targets.withIndex()) {
                if (capturedByReq.containsKey(reqMs)) continue
                val bmp = extracted[reqMs] ?: continue
                try {
                    val targetW = min(bmp.width, 480).coerceAtLeast(64)
                    val targetH = ((bmp.height.toDouble() * targetW) / bmp.width.coerceAtLeast(1).toDouble())
                        .roundToInt().coerceAtLeast(64)
                    val scaled = if (bmp.width == targetW && bmp.height == targetH) {
                        bmp
                    } else {
                        Bitmap.createScaledBitmap(bmp, targetW, targetH, true)
                    }
                    val f = File(tapDir, "verify_${idx}_${reqMs}ms.jpg")
                    FileOutputStream(f).use { fos -> scaled.compress(Bitmap.CompressFormat.JPEG, 82, fos) }
                    if (scaled !== bmp) scaled.recycle()
                    capturedByReq[reqMs] = StudioGpuEffects.InPipelineFrameTapEffect.CapturedFrame(
                        requestedMs = reqMs,
                        actualMs = reqMs,
                        file = f,
                        width = targetW,
                        height = targetH,
                    )
                } finally {
                    runCatching { if (!bmp.isRecycled) bmp.recycle() }
                }
            }
        }
        return capturedByReq.values.sortedBy { it.requestedMs }
    }

    /**
     * Resolves a clip's actual timeline duration using explicit duration -> trimmed `outMs - inMs` ->
     * probed media duration before falling back to 3s (images/unprobed), preventing bogus black-screen
     * trailing padding when a video clip >3s omits explicit `durationMs`.
     */
    internal fun effectiveClipDurationMs(
        clip: StudioTimelineIr.VideoClipIr,
        probe: StudioSmartPlanner.StreamProbe?,
    ): Long {
        if (clip.durationMs != null && clip.durationMs > 0L) return clip.durationMs
        val speed = clip.speed.coerceIn(0.25f, 8f).toDouble()
        if (clip.outMs != null && clip.outMs > clip.inMs) {
            return ((clip.outMs - clip.inMs) / speed).roundToLong().coerceAtLeast(1L)
        }
        if (probe != null && probe.valid && probe.durationMs > 0L) {
            return ((probe.durationMs - clip.inMs).coerceAtLeast(1L) / speed).roundToLong().coerceAtLeast(1L)
        }
        return 3000L
    }

    private fun constantSpeedProvider(speed: Float): SpeedProvider {
        val clamped = speed.coerceIn(0.25f, 8f)
        return object : SpeedProvider {
            override fun getSpeed(timeUs: Long): Float = clamped
            override fun getNextSpeedChangeTimeUs(timeUs: Long): Long = C.TIME_UNSET
        }
    }

    internal data class VideoLaneClip(
        val clip: StudioTimelineIr.VideoClipIr,
        val probe: StudioSmartPlanner.StreamProbe?,
        val startMs: Long,
        val endMs: Long,
    )

    internal fun isFullFrameRect(rect: StudioTimelineIr.NormalizedRect?): Boolean {
        if (rect == null) return true
        return abs(rect.x) < 1e-3f &&
            abs(rect.y) < 1e-3f &&
            abs(rect.w - 1f) < 1e-3f &&
            abs(rect.h - 1f) < 1e-3f
    }

    /**
     * Partitions video clips into non-overlapping Media3 [EditedMediaItemSequence] lanes ordered
     * from bottom (`zIndex` lowest) to top (`zIndex` highest) so overlapping PiP/split-screen clips
     * composite simultaneously via native Media3 [VideoCompositorSettings].
     */
    internal fun assignVideoOverlayLanes(
        clips: List<StudioTimelineIr.VideoClipIr>,
        probes: List<StudioSmartPlanner.StreamProbe?>,
    ): List<List<VideoLaneClip>> {
        if (clips.isEmpty()) return emptyList()
        val entries = clips.mapIndexed { idx, clip ->
            val probe = probes.getOrNull(idx)
            val start = clip.timelineStartMs.coerceAtLeast(0L)
            val dur = effectiveClipDurationMs(clip, probe).coerceAtLeast(1L)
            VideoLaneClip(clip = clip, probe = probe, startMs = start, endMs = start + dur)
        }.sortedWith(compareBy<VideoLaneClip> { it.clip.zIndex }.thenBy { it.startMs })

        val lanes = ArrayList<MutableList<VideoLaneClip>>()
        val laneZ = ArrayList<Int>()
        for (entry in entries) {
            var placed = false
            for (i in lanes.indices) {
                if (laneZ[i] == entry.clip.zIndex && entry.startMs >= lanes[i].last().endMs - 16L) {
                    lanes[i].add(entry)
                    placed = true
                    break
                }
            }
            if (!placed) {
                lanes.add(mutableListOf(entry))
                laneZ.add(entry.clip.zIndex)
            }
        }
        return lanes
    }

    internal data class OverlayNdcGeometry(
        val ndcX: Float,
        val ndcY: Float,
        val scaleX: Float,
        val scaleY: Float,
        val alpha: Float,
    )

    internal fun computeOverlayNdcGeometry(
        rect: StudioTimelineIr.NormalizedRect?,
        alpha: Float = 1f,
        scaleToRect: Boolean = false,
    ): OverlayNdcGeometry {
        val r = rect ?: StudioTimelineIr.NormalizedRect()
        val w = r.w.coerceIn(0.01f, 1f)
        val h = r.h.coerceIn(0.01f, 1f)
        val cx = (r.x + w * 0.5f).coerceIn(0f, 1f)
        val cy = (r.y + h * 0.5f).coerceIn(0f, 1f)
        return OverlayNdcGeometry(
            ndcX = cx * 2f - 1f,
            ndcY = 1f - cy * 2f,
            scaleX = if (scaleToRect) w else 1f,
            scaleY = if (scaleToRect) h else 1f,
            alpha = alpha.coerceIn(0f, 1f),
        )
    }

    /**
     * Maps a normalized UI box `(0..1, top-left origin)` to Media3 OpenGL NDC [StaticOverlaySettings].
     *
     * Note: Media3's `OverlayMatrixProvider` already multiplies the quad by
     * `(overlaySize.width / backgroundSize.width, overlaySize.height / backgroundSize.height)`.
     * When a clip already applies `Presentation(boxW, boxH)`, `scaleToRect` MUST be `false`
     * (`scale = (1f, 1f)`) so the clip is not double-scaled!
     */
    internal fun rectToMedia3OverlaySettings(
        rect: StudioTimelineIr.NormalizedRect?,
        alpha: Float = 1f,
        scaleToRect: Boolean = false,
    ): StaticOverlaySettings {
        val g = computeOverlayNdcGeometry(rect, alpha, scaleToRect)
        return StaticOverlaySettings.Builder()
            .setScale(g.scaleX, g.scaleY)
            .setOverlayFrameAnchor(0f, 0f)
            .setBackgroundFrameAnchor(g.ndcX, g.ndcY)
            .setAlphaScale(g.alpha)
            .build()
    }

    /**
     * Chooses Media3's native HDR mode:
     * - Tone-maps 10-bit HLG/PQ HDR inputs to SDR via OpenGL whenever SDR HTML graphics, static
     *   images, or mixed SDR/HDR clips coexist (preventing washed-out colors and codec mismatches).
     * - Preserves native HDR (`HDR_MODE_KEEP_HDR`) for pure HDR video timelines.
     */
    internal fun resolveCompositionHdrMode(
        ir: StudioTimelineIr.TimelineIr,
        probes: List<StudioSmartPlanner.StreamProbe?>,
        hasMultiLaneOverlay: Boolean = false,
    ): Int {
        val hasHdrVideo = probes.any { p ->
            p != null && p.valid && p.hasVideo &&
                (p.colorTransfer == C.COLOR_TRANSFER_HLG || p.colorTransfer == C.COLOR_TRANSFER_ST2084)
        }
        if (!hasHdrVideo) return Composition.HDR_MODE_KEEP_HDR
        val hasSdrOrImage = ir.hasHtmlGraphics ||
            hasMultiLaneOverlay ||
            ir.videoClips.any { it.isImage } ||
            probes.any { p ->
                p != null && p.valid && p.hasVideo &&
                    p.colorTransfer != C.COLOR_TRANSFER_HLG && p.colorTransfer != C.COLOR_TRANSFER_ST2084
            }
        return if (hasSdrOrImage) {
            Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
        } else {
            Composition.HDR_MODE_KEEP_HDR
        }
    }

    private fun buildMedia3Composition(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        baseDir: File?,
        container: PiMuxerFactory.OutputContainer,
        tempFiles: MutableList<File>,
        frameTap: StudioGpuEffects.InPipelineFrameTapEffect? = null,
        segmentOffsetMs: Long = 0L,
        segmentDurationMs: Long = ir.durationMs,
        forceNoPassthrough: Boolean = false,
    ): Composition {
        val sequences = ArrayList<EditedMediaItemSequence>()
        val isPassthrough = !forceNoPassthrough &&
            plan.tier == StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH &&
            frameTap == null
        val applyAudioEffects = !plan.passthrough.canTransmuxAudio || !isPassthrough

        fun buildEditedVideoClip(
            clip: StudioTimelineIr.VideoClipIr,
            probe: StudioSmartPlanner.StreamProbe?,
            forceRemoveAudio: Boolean = false,
            perClipVideoEffects: List<Effect> = emptyList(),
        ): EditedMediaItem {
            val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, clip.src)
            val mediaItemBuilder = MediaItem.Builder().setUri(uri)
            val hasExplicitTrim = !clip.isImage && (clip.inMs > 0L || clip.outMs != null || clip.hasExplicitDuration)
            val effOutMs = if (hasExplicitTrim) {
                clip.outMs ?: clip.durationMs?.let { clip.inMs + (it * clip.speed).roundToLong().coerceAtLeast(1L) }
            } else {
                null
            }
            if (hasExplicitTrim) {
                val clipCfg = MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(clip.inMs.coerceAtLeast(0L))
                if (effOutMs != null && effOutMs > clip.inMs) {
                    clipCfg.setEndPositionMs(effOutMs)
                }
                mediaItemBuilder.setClippingConfiguration(clipCfg.build())
            }

            val clipAudioProcs = ArrayList<AudioProcessor>()
            val clipDur = effectiveClipDurationMs(clip, probe)

            val sourceHasAudio = probe == null || !probe.valid || probe.hasAudio
            val keepAudio = !forceRemoveAudio && clip.hasAudio && !clip.isImage && sourceHasAudio
            if (keepAudio && applyAudioEffects) {
                val gainProc = StudioGpuEffects.StudioAudioGainFadeProcessor(
                    volume = clip.volume,
                    fadeInMs = clip.fadeInMs,
                    fadeOutMs = clip.fadeOutMs,
                    durationMs = clipDur,
                    timelineStartMs = clip.timelineStartMs,
                )
                if (!gainProc.isNoOp()) clipAudioProcs.add(gainProc)
            }

            if (clip.isImage) {
                mediaItemBuilder.setImageDurationMs((clip.durationMs ?: 3000L).coerceAtLeast(100L))
            }
            val editedBuilder = EditedMediaItem.Builder(mediaItemBuilder.build())
                .setRemoveAudio(!keepAudio)
            if (clip.isImage) {
                editedBuilder.setFrameRate(ir.fps)
            }
            if (!clip.isImage && abs(clip.speed - 1f) > 0.01f) {
                editedBuilder.setSpeed(constantSpeedProvider(clip.speed))
            }
            if (clipAudioProcs.isNotEmpty() || perClipVideoEffects.isNotEmpty()) {
                editedBuilder.setEffects(Effects(clipAudioProcs, perClipVideoEffects))
            }
            return editedBuilder.build()
        }

        fun appendDecoupledClipAudioSequences(clipPairs: List<Pair<StudioTimelineIr.VideoClipIr, StudioSmartPlanner.StreamProbe?>>) {
            for ((clip, probe) in clipPairs) {
                if (!clip.hasAudio || clip.isImage) continue
                if (probe != null && probe.valid && !probe.hasAudio) continue
                val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, clip.src)
                val mBuilder = MediaItem.Builder().setUri(uri)
                val hasExplicitTrim = clip.inMs > 0L || clip.outMs != null || clip.hasExplicitDuration
                val effOutMs = if (hasExplicitTrim) {
                    clip.outMs ?: clip.durationMs?.let { clip.inMs + (it * clip.speed).roundToLong().coerceAtLeast(1L) }
                } else {
                    null
                }
                if (hasExplicitTrim) {
                    val cfg = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(clip.inMs.coerceAtLeast(0L))
                    if (effOutMs != null && effOutMs > clip.inMs) cfg.setEndPositionMs(effOutMs)
                    mBuilder.setClippingConfiguration(cfg.build())
                }
                val procs = ArrayList<AudioProcessor>()
                val clipDur = effectiveClipDurationMs(clip, probe)
                val gainProc = StudioGpuEffects.StudioAudioGainFadeProcessor(
                    volume = clip.volume,
                    fadeInMs = clip.fadeInMs,
                    fadeOutMs = clip.fadeOutMs,
                    durationMs = clipDur,
                    timelineStartMs = clip.timelineStartMs,
                )
                if (!gainProc.isNoOp()) procs.add(gainProc)
                val seqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
                if (clip.timelineStartMs > 0L) {
                    seqBuilder.addGap(clip.timelineStartMs * 1000L)
                }
                seqBuilder.addItem(
                    EditedMediaItem.Builder(mBuilder.build())
                        .setRemoveVideo(true)
                        .apply {
                            if (abs(clip.speed - 1f) > 0.01f) {
                                setSpeed(constantSpeedProvider(clip.speed))
                            }
                            if (procs.isNotEmpty()) setEffects(Effects(procs, emptyList()))
                        }
                        .build(),
                )
                sequences.add(seqBuilder.build())
            }
        }

        val sortedClipPairs = ir.videoClips
            .mapIndexed { idx, clip -> clip to plan.clipProbes.getOrNull(idx) }
            .sortedBy { it.first.timelineStartMs }

        val videoLanes = assignVideoOverlayLanes(ir.videoClips, plan.clipProbes)
        val hasCustomRect = ir.videoClips.any { !isFullFrameRect(it.rect) }
        val useMultiTrackCompositor = !container.isAudioOnly &&
            !isPassthrough &&
            (videoLanes.size > 1 || hasCustomRect)

        // Tracks video sequence descriptors by inputId for VideoCompositorSettings (null = backmost solid canvas).
        // Media3 DefaultCompositorGlProgram draws inputIds in REVERSE order (N-1 backmost -> 0 frontmost),
        // so highest-zIndex overlay lanes MUST be added FIRST and the background canvas LAST.
        val compositorLaneSpecs = ArrayList<List<VideoLaneClip>?>()
        var multiTrackBackmostIsOpaqueLane = false

        if (container.isAudioOnly) {
            if (sortedClipPairs.isNotEmpty()) {
                appendDecoupledClipAudioSequences(sortedClipPairs)
            }
        } else if (useMultiTrackCompositor) {
            val baseLaneNeedsCanvas = videoLanes.firstOrNull().orEmpty().any { !isFullFrameRect(it.clip.rect) }
            multiTrackBackmostIsOpaqueLane = !baseLaneNeedsCanvas
            val fullCanvasEffect = Effects(
                emptyList(),
                listOf(Presentation.createForWidthAndHeight(ir.width, ir.height, Presentation.LAYOUT_SCALE_TO_FIT)),
            )

            // Add lanes front-to-back (highest zIndex = inputId 0, lowest zIndex = last video lane)
            val frontToBackLanes = videoLanes.asReversed()
            for ((revIdx, lane) in frontToBackLanes.withIndex()) {
                val isBackmostOpaqueLane = !baseLaneNeedsCanvas && revIdx == frontToBackLanes.lastIndex
                val spacerPng = ensureSolidCanvasPng(
                    context,
                    if (isBackmostOpaqueLane) ir.backgroundColorArgb else Color.TRANSPARENT,
                )
                val seqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                var cursorMs = 0L
                for (entry in lane) {
                    val gapMs = entry.startMs - cursorMs
                    if (gapMs > 16L) {
                        val gapItem = MediaItem.Builder()
                            .setUri(Uri.fromFile(spacerPng))
                            .setImageDurationMs(gapMs.coerceAtLeast(1L))
                            .build()
                        val gapEdited = EditedMediaItem.Builder(gapItem)
                            .setFrameRate(ir.fps)
                            .setRemoveAudio(true)
                        if (isBackmostOpaqueLane) {
                            gapEdited.setEffects(fullCanvasEffect)
                        }
                        seqBuilder.addItem(gapEdited.build())
                        cursorMs += gapMs
                    }
                    val effRect = entry.clip.rect ?: StudioTimelineIr.NormalizedRect()
                    val boxW = roundToEvenDim((effRect.w * ir.width).roundToInt().coerceIn(16, ir.width))
                    val boxH = roundToEvenDim((effRect.h * ir.height).roundToInt().coerceIn(16, ir.height))
                    val clipEffects = listOf<Effect>(
                        Presentation.createForWidthAndHeight(boxW, boxH, Presentation.LAYOUT_SCALE_TO_FIT),
                    )
                    seqBuilder.addItem(
                        buildEditedVideoClip(
                            clip = entry.clip,
                            probe = entry.probe,
                            forceRemoveAudio = true,
                            perClipVideoEffects = clipEffects,
                        ),
                    )
                    cursorMs += (entry.endMs - entry.startMs).coerceAtLeast(1L)
                }
                val trailingMs = ir.durationMs - cursorMs
                if (trailingMs > 50L) {
                    val tailItem = MediaItem.Builder()
                        .setUri(Uri.fromFile(spacerPng))
                        .setImageDurationMs(trailingMs)
                        .build()
                    val tailEdited = EditedMediaItem.Builder(tailItem)
                        .setFrameRate(ir.fps)
                        .setRemoveAudio(true)
                    if (isBackmostOpaqueLane) {
                        tailEdited.setEffects(fullCanvasEffect)
                    }
                    seqBuilder.addItem(tailEdited.build())
                }
                sequences.add(seqBuilder.build())
                compositorLaneSpecs.add(lane)
            }

            // Backmost solid background canvas added LAST so DefaultCompositorGlProgram draws it first (underneath all lanes)
            if (baseLaneNeedsCanvas) {
                val bgPng = ensureSolidCanvasPng(context, ir.backgroundColorArgb)
                val bgItem = MediaItem.Builder()
                    .setUri(Uri.fromFile(bgPng))
                    .setImageDurationMs(segmentDurationMs.coerceAtLeast(100L))
                    .build()
                sequences.add(
                    EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                        .addItem(
                            EditedMediaItem.Builder(bgItem)
                                .setFrameRate(ir.fps)
                                .setRemoveAudio(true)
                                .setEffects(fullCanvasEffect)
                                .build(),
                        )
                        .build(),
                )
                compositorLaneSpecs.add(null)
            }
            appendDecoupledClipAudioSequences(sortedClipPairs)
        } else {
            if (sortedClipPairs.isNotEmpty()) {
                val hasAnyAudioClip = sortedClipPairs.any { (clip, probe) ->
                    clip.hasAudio && !clip.isImage && (probe == null || !probe.valid || probe.hasAudio)
                }
                val hasGapsOrImages = sortedClipPairs.any { it.first.isImage } || run {
                    var c = 0L
                    val innerGap = sortedClipPairs.any { (clip, probe) ->
                        val gap = clip.timelineStartMs - c
                        c = max(c, clip.timelineStartMs + effectiveClipDurationMs(clip, probe))
                        gap > 16L
                    }
                    innerGap || (ir.durationMs - c > 50L)
                }
                val hasMixedAudioClips = sortedClipPairs.any { (clip, probe) ->
                    !clip.hasAudio || clip.isImage || (probe != null && probe.valid && !probe.hasAudio)
                }
                val decoupleAudio = hasAnyAudioClip && (hasGapsOrImages || hasMixedAudioClips) && !isPassthrough
                val primaryTrackTypes = if (hasAnyAudioClip && !decoupleAudio) {
                    setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO)
                } else {
                    setOf(C.TRACK_TYPE_VIDEO)
                }
                val videoSeq = EditedMediaItemSequence.Builder(primaryTrackTypes)
                var cursorMs = 0L

                for ((clip, probe) in sortedClipPairs) {
                    val gapMs = clip.timelineStartMs - cursorMs
                    if (gapMs > 16L && !isPassthrough) {
                        val blankPng = ensureSolidCanvasPng(context, ir.backgroundColorArgb)
                        val gapMediaItem = MediaItem.Builder()
                            .setUri(Uri.fromFile(blankPng))
                            .setImageDurationMs(gapMs.coerceAtLeast(1L))
                            .build()
                        videoSeq.addItem(
                            EditedMediaItem.Builder(gapMediaItem)
                                .setFrameRate(ir.fps)
                                .setRemoveAudio(true)
                                .build(),
                        )
                        cursorMs += gapMs
                    }
                    videoSeq.addItem(buildEditedVideoClip(clip = clip, probe = probe, forceRemoveAudio = decoupleAudio))
                    cursorMs += effectiveClipDurationMs(clip, probe)
                }
                val trailingMs = ir.durationMs - cursorMs
                if (trailingMs > 50L && !isPassthrough) {
                    val blankPng = ensureSolidCanvasPng(context, ir.backgroundColorArgb)
                    val tailItem = MediaItem.Builder()
                        .setUri(Uri.fromFile(blankPng))
                        .setImageDurationMs(trailingMs)
                        .build()
                    videoSeq.addItem(
                        EditedMediaItem.Builder(tailItem)
                            .setFrameRate(ir.fps)
                            .setRemoveAudio(true)
                            .build(),
                    )
                }
                sequences.add(videoSeq.build())
                if (decoupleAudio) {
                    appendDecoupledClipAudioSequences(sortedClipPairs)
                }
            } else {
                val blankPng = ensureSolidCanvasPng(context, ir.backgroundColorArgb)
                val baseMediaItem = MediaItem.Builder()
                    .setUri(Uri.fromFile(blankPng))
                    .setImageDurationMs(segmentDurationMs.coerceAtLeast(100L))
                    .build()
                val baseSeq = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
                    .addItem(
                        EditedMediaItem.Builder(baseMediaItem)
                            .setFrameRate(ir.fps)
                            .setRemoveAudio(true)
                            .build(),
                    )
                    .build()
                sequences.add(baseSeq)
            }
        }

        appendAudioTrackSequences(context, ir, baseDir, sequences)

        if (sequences.isEmpty()) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "未找到可导出的音视频轨道（请确认素材包含有效音视频流）。", stage = "render"),
            )
        }

        val compBuilder = Composition.Builder(sequences)

        if (!container.isAudioOnly && !isPassthrough) {
            compBuilder.setHdrMode(resolveCompositionHdrMode(ir, plan.clipProbes, useMultiTrackCompositor))

            if (useMultiTrackCompositor) {
                val hiddenOverlay = StaticOverlaySettings.Builder().setAlphaScale(0f).build()
                val identityOverlay = StaticOverlaySettings.Builder().build()
                compBuilder.setVideoCompositorSettings(
                    object : VideoCompositorSettings {
                        override fun getOutputSize(inputSizes: List<Media3Size>): Media3Size =
                            Media3Size(ir.width, ir.height)

                        override fun getOverlaySettings(inputId: Int, presentationTimeUs: Long): OverlaySettings {
                            val lane = compositorLaneSpecs.getOrNull(inputId) ?: return identityOverlay
                            val ptsMs = segmentOffsetMs + (presentationTimeUs / 1000L).coerceAtLeast(0L)
                            val active = lane.firstOrNull { ptsMs >= it.startMs && ptsMs < it.endMs }
                                ?: lane.lastOrNull { ptsMs >= it.endMs && abs(ptsMs - it.endMs) <= 60L }
                            return if (active != null) {
                                rectToMedia3OverlaySettings(active.clip.rect, alpha = 1f, scaleToRect = false)
                            } else {
                                if (multiTrackBackmostIsOpaqueLane && inputId == compositorLaneSpecs.lastIndex) {
                                    identityOverlay
                                } else {
                                    hiddenOverlay
                                }
                            }
                        }
                    },
                )
            }

            val globalVideoEffects = ArrayList<Effect>()
            if (!useMultiTrackCompositor) {
                globalVideoEffects.add(
                    Presentation.createForWidthAndHeight(
                        ir.width,
                        ir.height,
                        Presentation.LAYOUT_SCALE_TO_FIT,
                    ),
                )
            }

            if (ir.hasHtmlGraphics && ir.assembledHtml != null) {
                if (ir.htmlIsStaticPromotable) {
                    // Tier 1 static HTML: rasterize once and hand to official Media3 OverlayEffect + BitmapOverlay
                    // (zero live WebView during Transformer encoding, zero custom GLSL!)
                    val staticBmp = captureHtmlStillBitmap(
                        context = context,
                        html = ir.assembledHtml,
                        baseDir = baseDir,
                        authoredW = ir.authoredWidth,
                        authoredH = ir.authoredHeight,
                        outW = ir.width,
                        outH = ir.height,
                        timeMs = segmentOffsetMs,
                        transparentBg = ir.videoClips.isNotEmpty(),
                    )
                    globalVideoEffects.add(
                        StudioGpuEffects.createStaticBitmapOverlayEffect(
                            bitmap = staticBmp,
                            durationMs = segmentDurationMs,
                            fadeInMs = ir.staticHtmlFadeInMs,
                            fadeOutMs = ir.staticHtmlFadeOutMs,
                            timeOffsetMs = segmentOffsetMs,
                        ),
                    )
                } else {
                    globalVideoEffects.add(
                        StudioGpuEffects.WebViewOesCompositeEffect(
                            html = ir.assembledHtml,
                            baseDir = baseDir,
                            authoredWidth = ir.authoredWidth,
                            authoredHeight = ir.authoredHeight,
                            durationMs = segmentDurationMs,
                            timeOffsetMs = segmentOffsetMs,
                            staticSinglePaint = false,
                            staticFadeInMs = 0L,
                            staticFadeOutMs = 0L,
                            transparentBackground = ir.videoClips.isNotEmpty(),
                        ),
                    )
                }
            }

            if (frameTap != null) {
                globalVideoEffects.add(frameTap)
            }

            compBuilder.setEffects(Effects(emptyList(), globalVideoEffects))
        }

        return compBuilder.build()
    }

    private fun appendAudioTrackSequences(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        baseDir: File?,
        sequences: MutableList<EditedMediaItemSequence>,
    ) {
        if (ir.audioTracks.isEmpty()) return
        val hasPrimaryDurationReference = ir.videoClips.isNotEmpty() || ir.hasHtmlGraphics
        for (track in ir.audioTracks) {
            val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, track.src)
            val seqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
            val canLoop = track.loop && hasPrimaryDurationReference && track.timelineStartMs == 0L
            if (track.timelineStartMs > 0L) {
                seqBuilder.addGap(track.timelineStartMs * 1000L)
            }
            val remainingCompMs = (ir.durationMs - track.timelineStartMs).coerceAtLeast(100L)
            val maxAllowedDurMs = if (hasPrimaryDurationReference) {
                min(track.durationMs ?: remainingCompMs, remainingCompMs)
            } else {
                track.durationMs ?: remainingCompMs
            }
            val effectiveOutMs: Long? = when {
                track.outMs != null && track.outMs > track.inMs -> {
                    val requestedLen = track.outMs - track.inMs
                    if (hasPrimaryDurationReference && requestedLen > remainingCompMs) {
                        track.inMs + remainingCompMs
                    } else {
                        track.outMs
                    }
                }
                !canLoop && (hasPrimaryDurationReference || track.durationMs != null) ->
                    track.inMs + maxAllowedDurMs
                else -> null
            }
            val mediaBuilder = MediaItem.Builder().setUri(uri)
            if (track.inMs > 0L || effectiveOutMs != null) {
                val clipCfg = MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(track.inMs.coerceAtLeast(0L))
                if (effectiveOutMs != null && effectiveOutMs > track.inMs) {
                    clipCfg.setEndPositionMs(effectiveOutMs)
                }
                mediaBuilder.setClippingConfiguration(clipCfg.build())
            }
            val trackDur = effectiveOutMs?.let { (it - track.inMs).coerceAtLeast(100L) }
                ?: maxAllowedDurMs
            val duckGain = Math.pow(10.0, track.duckDb.coerceIn(-36.0, 0.0) / 20.0).toFloat()
            val gainProc = StudioGpuEffects.StudioAudioGainFadeProcessor(
                volume = track.volume,
                fadeInMs = track.fadeInMs,
                fadeOutMs = track.fadeOutMs,
                durationMs = trackDur,
                duckWindowsMs = if (track.autoDuck) track.duckWindowsMs else emptyList(),
                duckGainLinear = duckGain,
                timelineStartMs = track.timelineStartMs,
            )
            val editedAudio = EditedMediaItem.Builder(mediaBuilder.build())
                .setRemoveVideo(true)
                .apply {
                    if (!gainProc.isNoOp()) {
                        setEffects(Effects(listOf(gainProc), emptyList()))
                    }
                }
                .build()
            seqBuilder.addItem(editedAudio)
            if (canLoop) seqBuilder.setIsLooping(true)
            sequences.add(seqBuilder.build())
        }
    }

    private fun isCbrBitrateModeSupported(videoMime: String): Boolean = runCatching {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        list.codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any { t ->
                t.equals(videoMime, ignoreCase = true) &&
                    info.getCapabilitiesForType(t).encoderCapabilities
                        ?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) == true
            }
        }
    }.getOrDefault(false)

    private fun runTransformerSync(
        context: Context,
        composition: Composition,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        container: PiMuxerFactory.OutputContainer,
        outFile: File,
        job: MediaJobManager.JobHandle,
        progressMin: Int,
        progressMax: Int,
        bitrateOverrideBps: Int? = null,
    ) {
        val mainHandler = Handler(Looper.getMainLooper())
        val doneLatch = CountDownLatch(1)
        val errorRef = AtomicReference<Throwable?>(null)
        val transformerRef = AtomicReference<Transformer?>(null)
        val pollerRef = AtomicReference<Runnable?>(null)
        val cancelled = AtomicBoolean(job.isCancelled)

        job.addCancelHook {
            cancelled.set(true)
            mainHandler.post {
                pollerRef.getAndSet(null)?.let { mainHandler.removeCallbacks(it) }
                runCatching { transformerRef.get()?.cancel() }
                doneLatch.countDown()
            }
        }

        if (cancelled.get()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "渲染任务已取消。", stage = "render"))
        }

        val (resolvedVideoMime, resolvedAudioMime) = PiMuxerFactory.resolveEffectiveMimes(
            container = container,
            requestedVideoMime = ir.videoMime,
            requestedAudioMime = ir.audioMime,
        )
        val isPassthrough = plan.tier == StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH

        mainHandler.post {
            try {
                if (cancelled.get()) {
                    doneLatch.countDown()
                    return@post
                }
                val decoderFactory = DefaultDecoderFactory.Builder(context)
                    .setEnableDecoderFallback(true)
                    .setShouldConfigureOperatingRate(true)
                    .build()
                val assetLoaderFactory = DefaultAssetLoaderFactory(
                    context,
                    decoderFactory,
                    Clock.DEFAULT,
                    /* logSessionId= */ null,
                )
                val builder = Transformer.Builder(context)
                    .setAssetLoaderFactory(assetLoaderFactory)
                    .setMaxDelayBetweenMuxerSamplesMs(60_000L)
                    .setMuxerFactory(PiMuxerFactory.createTransformerMuxerFactory(container, isPassthrough = isPassthrough))
                    .setAudioMixerFactory(
                        DefaultAudioMixer.Factory(
                            /* outputSilenceWithNoSources= */ false,
                            /* clipFloatOutput= */ false,
                            /* useConstantPowerMixingMatrices= */ true,
                        ),
                    )
                    .addListener(
                        object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                doneLatch.countDown()
                            }

                            override fun onError(
                                composition: Composition,
                                exportResult: ExportResult,
                                exportException: ExportException,
                            ) {
                                errorRef.set(exportException)
                                doneLatch.countDown()
                            }
                        },
                    )

                val forceAudioReencode = ir.targetSizeMb != null
                if (!container.isAudioOnly && resolvedVideoMime != null && !isPassthrough) {
                    builder.setVideoMimeType(resolvedVideoMime)
                }
                if (resolvedAudioMime != null && (!plan.passthrough.canTransmuxAudio || forceAudioReencode)) {
                    builder.setAudioMimeType(resolvedAudioMime)
                }

                val hasAudio = hasOutputAudio(ir, plan)
                val needAudioEncoderSettings = !plan.passthrough.canTransmuxAudio || forceAudioReencode
                if (!isPassthrough || needAudioEncoderSettings) {
                    val encBuilder = DefaultEncoderFactory.Builder(context)
                        .setEnableFallback(true)
                        .setEnableCodecDbLite(true)
                    val aBps = StudioSmartPlanner.resolveEffectiveAudioBitrate(
                        explicitAudioBitrate = ir.audioBitrate,
                        targetSizeMb = ir.targetSizeMb,
                        durationMs = ir.durationMs,
                        hasAudio = hasAudio,
                    )
                    if (!isPassthrough && !container.isAudioOnly) {
                        val targetBps = bitrateOverrideBps ?: StudioSmartPlanner.resolveTargetBitrate(
                            width = ir.width,
                            height = ir.height,
                            fps = ir.fps,
                            quality = ir.quality,
                            explicitBitrate = ir.bitrate,
                            targetSizeMb = ir.targetSizeMb,
                            durationMs = ir.durationMs,
                            audioBitrate = aBps,
                            hasAudio = hasAudio,
                        )
                        val vSettingsBuilder = VideoEncoderSettings.Builder()
                            .setBitrate(targetBps)
                            .setiFrameIntervalSeconds(if (ir.targetSizeMb != null) 4.0f else 2.0f)
                        if (ir.targetSizeMb != null && isCbrBitrateModeSupported(resolvedVideoMime ?: "video/avc")) {
                            vSettingsBuilder.setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                        }
                        encBuilder.setRequestedVideoEncoderSettings(vSettingsBuilder.build())
                    }
                    if (aBps > 0) {
                        encBuilder.setRequestedAudioEncoderSettings(
                            AudioEncoderSettings.Builder().setBitrate(aBps).build(),
                        )
                    }
                    builder.setEncoderFactory(encBuilder.build())
                    if (!isPassthrough && !container.isAudioOnly) {
                        builder.setEnsureFileStartsOnVideoFrameEnabled(true)
                    }
                }
                if (isPassthrough && plan.passthrough.canSmartTrim && container == PiMuxerFactory.OutputContainer.MP4) {
                    builder.experimentalSetTrimOptimizationEnabled(true)
                    builder.experimentalSetMp4EditListTrimEnabled(true)
                }

                val transformer = builder.build()
                transformerRef.set(transformer)
                if (cancelled.get()) {
                    doneLatch.countDown()
                    return@post
                }
                if (outFile.exists()) outFile.delete()
                transformer.start(composition, outFile.absolutePath)

                val holder = ProgressHolder()
                val poller = object : Runnable {
                    override fun run() {
                        if (doneLatch.count == 0L || cancelled.get()) return
                        val state = runCatching { transformer.getProgress(holder) }.getOrDefault(Transformer.PROGRESS_STATE_NOT_STARTED)
                        if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                            val mapped = progressMin + ((progressMax - progressMin) * holder.progress / 100)
                            job.updateProgress(mapped.coerceIn(progressMin, progressMax), plan.tier.id)
                        }
                        mainHandler.postDelayed(this, 350L)
                    }
                }
                pollerRef.set(poller)
                mainHandler.postDelayed(poller, 350L)
            } catch (t: Throwable) {
                errorRef.set(t)
                doneLatch.countDown()
            }
        }

        val completed = try {
            doneLatch.await(15, TimeUnit.MINUTES)
        } catch (ie: InterruptedException) {
            cancelled.set(true)
            mainHandler.post { runCatching { transformerRef.get()?.cancel() } }
            runCatching { if (outFile.exists()) outFile.delete() }
            Thread.currentThread().interrupt()
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "渲染线程被中断，任务已中止。", stage = "render"))
        } finally {
            pollerRef.getAndSet(null)?.let { mainHandler.removeCallbacks(it) }
        }

        if (!completed) {
            cancelled.set(true)
            mainHandler.post { runCatching { transformerRef.get()?.cancel() } }
            runCatching { if (outFile.exists()) outFile.delete() }
            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "视频渲染超时。", stage = "render"))
        }
        if (cancelled.get()) {
            runCatching { if (outFile.exists()) outFile.delete() }
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "渲染任务已取消。", stage = "render"))
        }
        errorRef.get()?.let { err ->
            runCatching { if (outFile.exists()) outFile.delete() }
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.ERROR, formatRenderError(err, plan.clipProbes), stage = "render"),
            )
        }
    }

    internal fun formatRenderError(
        err: Throwable,
        probes: List<StudioSmartPlanner.StreamProbe> = emptyList(),
    ): String {
        val code = (err as? ExportException)?.errorCode
        val codeName = (err as? ExportException)?.errorCodeName
        val rawTop = err.message?.trim().orEmpty()
        // Collect concise root causes without burying them behind giant CodecInfo{...} / MediaFormat{...} dumps
        val causes = ArrayList<String>()
        val seen = HashSet<Throwable>()
        var cur: Throwable? = err.cause
        var depth = 0
        while (cur != null && seen.add(cur) && depth < 4) {
            val cName = cur.javaClass.simpleName
            val cMsg = compactCodecDump(cur.message?.trim().orEmpty())
            if (cMsg.isNotEmpty() && cMsg != rawTop) {
                causes.add("cause($cName): $cMsg")
            }
            cur = cur.cause
            depth++
        }
        val cleanTop = compactCodecDump(rawTop)
        val joinedRaw = (rawTop + " " + causes.joinToString(" ")).lowercase(Locale.US)

        // Surface actionable diagnosis FIRST for common hardware decoder/encoder/muxer failures
        val hint = when {
            code == ExportException.ERROR_CODE_DECODING_FAILED ||
                code == ExportException.ERROR_CODE_DECODER_INIT_FAILED ||
                code == ExportException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> {
                val badProbe = probes.firstOrNull { !it.decoderSupported && !it.decoderIssue.isNullOrBlank() }
                when {
                    badProbe != null -> "${badProbe.decoderIssue} 建议：先转为 H.264 4:2:0 (yuv420p) 后重试。"
                    joinedRaw.contains("444") || joinedRaw.contains("profile=244") || joinedRaw.contains("profile=256") ->
                        "源视频疑似 H.264 4:4:4 (yuv444p)，Android 硬件与软件解码器仅支持 4:2:0 (yuv420p)。建议：用 -pix_fmt yuv420p 重新转码后重试。"
                    else ->
                        "源视频解码失败（常见原因：yuv444p/4:2:2 像素格式、高规格档位或损坏码流不被本机解码器支持）。建议：先转为标准 H.264 yuv420p 后重试。"
                }
            }
            code == ExportException.ERROR_CODE_ENCODER_INIT_FAILED ||
                code == ExportException.ERROR_CODE_ENCODING_FAILED ||
                code == ExportException.ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED ->
                "视频硬件编码器初始化或编码失败（可能超出分辨率/帧率/码率上限或编码器被占用）。建议：尝试降低分辨率或改用 H.264（--codec h264）后重试。"
            code == ExportException.ERROR_CODE_MUXING_FAILED ||
                code == ExportException.ERROR_CODE_MUXING_TIMEOUT ->
                "封装器写入失败或超时（可能是音视频轨道编码不兼容目标容器或存储空间不足）。"
            else -> null
        }

        val sb = StringBuilder("渲染失败")
        if (codeName != null && code != null) {
            sb.append(" [").append(codeName).append(" (").append(code).append(")]")
        }
        if (hint != null) {
            sb.append("：").append(hint)
            if (cleanTop.isNotEmpty() || causes.isNotEmpty()) {
                sb.append(" [详情: ")
                if (cleanTop.isNotEmpty()) sb.append(cleanTop)
                if (causes.isNotEmpty()) {
                    if (cleanTop.isNotEmpty()) sb.append(" | ")
                    sb.append(causes.first())
                }
                sb.append("]")
            }
        } else {
            if (cleanTop.isNotEmpty()) {
                sb.append("：").append(cleanTop)
            }
            if (causes.isNotEmpty()) {
                sb.append(" | ").append(causes.first())
            }
        }
        return sb.toString()
    }

    private fun compactCodecDump(msg: String): String {
        if (msg.isEmpty()) return ""
        val collapsed = msg
            .replace(Regex("CodecInfo\\{[^}]{40,}\\}"), "CodecInfo{...}")
            .replace(Regex("MediaFormat\\{[^}]{60,}\\}"), "MediaFormat{...}")
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (collapsed.length > 220) collapsed.take(217) + "..." else collapsed
    }

    private fun ensureSolidCanvasPng(context: Context, colorArgb: Int): File {
        val hex = String.format(Locale.US, "%08x", colorArgb)
        val cacheDir = File(context.cacheDir, "studio_canvas").apply { mkdirs() }
        val file = File(cacheDir, "canvas_$hex.png")
        if (file.isFile && file.length() > 32L) return file
        val tmp = File(cacheDir, "canvas_${hex}_${System.nanoTime()}.tmp")
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(colorArgb)
        try {
            FileOutputStream(tmp).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
            }
            if (!tmp.renameTo(file) && !file.isFile) {
                tmp.copyTo(file, overwrite = true)
            }
        } finally {
            bmp.recycle()
            if (tmp.exists()) runCatching { tmp.delete() }
        }
        return file
    }

    internal fun parseVerifyFrameTimes(spec: JSONObject, durationMs: Long): List<Long> {
        val raw = spec.opt("verifyFrames") ?: return emptyList()
        val maxSafeMs = if (durationMs > 120L) durationMs - 80L else max(0L, durationMs)
        return when (raw) {
            is Number -> {
                val count = raw.toInt().coerceIn(0, 6)
                if (count == 0 || durationMs <= 0L) emptyList()
                else if (count == 1) listOf((durationMs / 2L).coerceIn(0L, maxSafeMs))
                else (0 until count).map { i ->
                    ((durationMs.toDouble() * (i + 0.5)) / count.toDouble()).toLong().coerceIn(40L, max(40L, maxSafeMs))
                }.distinct()
            }
            is JSONArray -> {
                val out = ArrayList<Long>()
                for (i in 0 until min(raw.length(), 6)) {
                    val v = raw.optDouble(i, -1.0)
                    if (v >= 0.0) out.add(v.toLong().coerceIn(0L, maxSafeMs))
                }
                out.distinct().sorted()
            }
            is Boolean -> {
                if (!raw || durationMs <= 0L) emptyList()
                else listOf(
                    (durationMs * 0.15).toLong().coerceIn(40L, max(40L, maxSafeMs)),
                    (durationMs * 0.50).toLong().coerceIn(40L, max(40L, maxSafeMs)),
                    (durationMs * 0.85).toLong().coerceIn(40L, max(40L, maxSafeMs)),
                ).distinct()
            }
            else -> emptyList()
        }
    }

    private fun hasOutputAudio(
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
    ): Boolean {
        if (ir.audioTracks.isNotEmpty()) return true
        return ir.videoClips.withIndex().any { (idx, clip) ->
            if (!clip.hasAudio || clip.isImage) return@any false
            val probe = plan.clipProbes.getOrNull(idx)
            probe == null || !probe.valid || probe.hasAudio
        }
    }

    /**
     * Collects deduplicated human-readable warnings and structured lint warning issues from IR,
     * planner notes, and runtime warnings so `render`, `preview`, and `still` never silently drop
     * deprecated fields.
     */
    internal fun collectResultWarnings(
        ir: StudioTimelineIr.TimelineIr,
        planWarnings: List<String> = emptyList(),
        runtimeWarnings: List<String> = emptyList(),
    ): Pair<List<String>, JSONArray> {
        val out = LinkedHashSet<String>()
        val issuesArr = JSONArray()
        for (iss in ir.issues) {
            if (iss.severity != "warning") continue
            val suffix = if (iss.fix.isNotBlank()) "（${iss.fix}）" else ""
            out.add("[${iss.rule}] ${iss.message}$suffix")
            issuesArr.put(iss.toJson())
        }
        for (w in planWarnings) {
            if (w.isNotBlank()) out.add(w)
        }
        for (w in runtimeWarnings) {
            if (w.isNotBlank()) out.add(w)
        }
        return out.toList() to issuesArr
    }

    private fun attachWarnings(
        target: JSONObject,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        runtimeWarnings: List<String>,
    ) {
        val (warnings, issuesArr) = collectResultWarnings(ir, plan.warnings, runtimeWarnings)
        if (warnings.isNotEmpty()) {
            target.put("warnings", JSONArray(warnings))
        }
        if (issuesArr.length() > 0) {
            target.put("issues", issuesArr)
        }
    }

    private fun buildResultJson(
        context: Context,
        outFile: File,
        ir: StudioTimelineIr.TimelineIr,
        plan: StudioSmartPlanner.ExecutionPlan,
        elapsedMs: Long,
        cacheHit: Boolean,
        verifyFrames: List<StudioGpuEffects.InPipelineFrameTapEffect.CapturedFrame>,
        parallelUsed: Int,
        runtimeWarnings: List<String> = emptyList(),
    ): JSONObject {
        val verifyArr = JSONArray()
        for (vf in verifyFrames) {
            verifyArr.put(
                JSONObject()
                    .put("requestedMs", vf.requestedMs)
                    .put("actualMs", vf.actualMs)
                    .put("path", MediaPathResolver.toGuestPath(context, vf.file))
                    .put("width", vf.width)
                    .put("height", vf.height),
            )
        }
        val guestOut = MediaPathResolver.toGuestPath(context, outFile)
        val fileLen = outFile.length()
        val result = JSONObject()
            .put("path", guestOut)
            .put("outputPath", guestOut)
            .put("hostPath", outFile.absolutePath)
            .put("bytes", fileLen)
            .put("sizeBytes", fileLen)
            .put("width", ir.width)
            .put("height", ir.height)
            .put("fps", ir.fps)
            .put("durationMs", ir.durationMs)
            .put("container", ir.container)
            .put("tier", plan.tier.id)
            .put("passthroughReason", plan.passthrough.reason)
            .put("parallelWorkersUsed", parallelUsed)
            .put("cacheHit", cacheHit)
            .put("elapsedMs", elapsedMs)
            .put("verifyFrames", verifyArr)
        attachWarnings(result, ir, plan, runtimeWarnings)
        return result
    }

    fun trimMemory(context: Context, aggressive: Boolean) {
        StudioSegmentCache.clear(context, aggressive = aggressive)
        if (aggressive) {
            runCatching {
                File(context.applicationContext.cacheDir, "studio_verify").deleteRecursively()
            }
        }
    }

    fun clearCache(context: Context): JSONObject {
        val freed = StudioSegmentCache.clear(context, aggressive = true)
        runCatching {
            File(context.applicationContext.cacheDir, "studio_verify").deleteRecursively()
        }
        return JSONObject()
            .put("cleared", true)
            .put("freedBytes", freed)
    }
}
