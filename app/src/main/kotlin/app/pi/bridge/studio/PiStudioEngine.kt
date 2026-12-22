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
    internal val webViewSemaphore = Semaphore(1, true)

    internal data class CompiledStudioJob(
        val ir: StudioTimelineIr.TimelineIr,
        val plan: StudioSmartPlanner.ExecutionPlan,
        val baseDir: File?,
    )

    internal fun resolveHtmlEntryInDirectory(dir: File): File? {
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
            allIssues.addAll(StudioStillAndPdfRenderer.auditHtmlLayout(context.applicationContext, ir, compiled.baseDir))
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

    internal fun parseStillBatchTimesMs(spec: JSONObject): List<Long>? {
        val rawArr = spec.optJSONArray("timesMs") ?: spec.optJSONArray("timestampsMs") ?: return null
        if (rawArr.length() == 0) return null
        val out = ArrayList<Long>(rawArr.length())
        val limit = min(rawArr.length(), 60)
        for (i in 0 until limit) {
            val v = rawArr.optDouble(i, Double.NaN)
            if (!v.isNaN() && !v.isInfinite()) {
                out.add(v.roundToLong().coerceAtLeast(0L))
            }
        }
        return out.takeIf { it.isNotEmpty() }
    }

    internal fun formatStillBatchFileName(index: Int, timeMs: Long, ext: String): String {
        val secVal = timeMs / 1000.0
        val secStr = if (timeMs % 1000L == 0L) {
            (timeMs / 1000L).toString()
        } else {
            String.format(Locale.US, "%.3f", secVal).trimEnd('0').trimEnd('.')
        }
        return String.format(Locale.US, "frame-%02d-at-%ss.%s", index, secStr, ext)
    }

    fun still(context: Context, spec: JSONObject): JSONObject {
        val compiled = compileAndPlan(context, spec, previewMode = false)
        val ir = compiled.ir
        val format = spec.optString("format", "png").trim().lowercase(Locale.US)
        val ext = when (format) {
            "jpg", "jpeg" -> "jpg"
            "webp" -> "webp"
            else -> "png"
        }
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

        // Native single-session batch still mode (`timesMs: [0, 1000, 2000, ...]`)
        val batchTimes = parseStillBatchTimesMs(spec)
        if (batchTimes != null) {
            val resolvedPairs = batchTimes.map { resolveStillTimeMs(it, ir) }
            val resolvedTimes = resolvedPairs.map { it.first }
            val runtimeWarnings = ArrayList<String>()
            resolvedPairs.mapNotNull { it.second }.distinct().forEach { runtimeWarnings.add(it) }

            val explicitPathsArr = spec.optJSONArray("outputPaths")
            val rawOutDir = spec.optString("outputDir", "")
                .ifBlank { spec.optString("outputPath", "") }
                .ifBlank { spec.optString("output", "") }
                .trim()
            val outDirFile = MediaPathResolver.resolveOutputFile(
                context = context,
                raw = rawOutDir.ifBlank { ".pi-studio-tmp/stills_${System.currentTimeMillis()}" },
                defaultName = "stills_${System.currentTimeMillis()}",
            )
            outDirFile.mkdirs()

            val targetFiles = resolvedTimes.mapIndexed { idx, tMs ->
                val explicitItemPath = explicitPathsArr?.optString(idx, "")?.trim().orEmpty()
                if (explicitItemPath.isNotEmpty()) {
                    MediaPathResolver.resolveOutputFile(
                        context = context,
                        raw = explicitItemPath,
                        defaultName = formatStillBatchFileName(idx, tMs, ext),
                    ).also { it.parentFile?.mkdirs() }
                } else {
                    File(outDirFile, formatStillBatchFileName(idx, tMs, ext))
                }
            }

            val framesArr = JSONArray()
            var recoveredCount = 0
            StudioStillAndPdfRenderer.renderDirectStillBatch(
                context = context.applicationContext,
                compiled = compiled,
                timesMs = resolvedTimes,
            ) { idx, tMs, capture ->
                val outFile = targetFiles[idx]
                try {
                    FileOutputStream(outFile).use { fos ->
                        capture.bitmap.compress(compressFmt, quality, fos)
                    }
                } finally {
                    runCatching { if (!capture.bitmap.isRecycled) capture.bitmap.recycle() }
                }
                if (capture.recoveredFromBlackFrame) recoveredCount++
                val guestOut = MediaPathResolver.toGuestPath(context, outFile)
                val fileLen = outFile.length()
                val item = JSONObject()
                    .put("path", guestOut)
                    .put("outputPath", guestOut)
                    .put("hostPath", outFile.absolutePath)
                    .put("bytes", fileLen)
                    .put("sizeBytes", fileLen)
                    .put("width", ir.width)
                    .put("height", ir.height)
                    .put("timeMs", tMs)
                    .put("format", ext)
                    .put("captureMethod", capture.captureMethod)
                if (capture.recoveredFromBlackFrame) {
                    item.put("recoveredFromBlackFrame", true)
                }
                framesArr.put(item)
            }

            val guestDir = MediaPathResolver.toGuestPath(context, outDirFile)
            val result = JSONObject()
                .put("ok", true)
                .put("outputDir", guestDir)
                .put("hostOutputDir", outDirFile.absolutePath)
                .put("count", framesArr.length())
                .put("width", ir.width)
                .put("height", ir.height)
                .put("format", ext)
                .put("singleSessionBatch", true)
                .put("frames", framesArr)
            if (recoveredCount > 0) {
                result.put("recoveredFrames", recoveredCount)
            }
            StudioMedia3Pipeline.attachWarnings(result, ir, compiled.plan, runtimeWarnings)
            return result
        }

        val (timeMs, stillTimeWarning) = resolveStillTimeMs(spec.optLong("timeMs", 0L), ir)
        val explicitOut = spec.optString("outputPath", "").ifBlank { spec.optString("output", "") }.trim()
        val outFile = MediaPathResolver.resolveOutputFile(
            context = context,
            raw = explicitOut.ifBlank { ".pi-studio-tmp/studio_still_${System.currentTimeMillis()}.$ext" },
            defaultName = "studio_still_${System.currentTimeMillis()}.$ext",
        )
        outFile.parentFile?.mkdirs()

        var captureMethod = "virtual_display"
        var recoveredFromBlack = false
        StudioStillAndPdfRenderer.renderDirectStillBatch(
            context = context.applicationContext,
            compiled = compiled,
            timesMs = listOf(timeMs),
        ) { _, _, capture ->
            captureMethod = capture.captureMethod
            recoveredFromBlack = capture.recoveredFromBlackFrame
            try {
                FileOutputStream(outFile).use { fos ->
                    capture.bitmap.compress(compressFmt, quality, fos)
                }
            } finally {
                runCatching { if (!capture.bitmap.isRecycled) capture.bitmap.recycle() }
            }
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
            .put("captureMethod", captureMethod)
        if (recoveredFromBlack) {
            result.put("recoveredFromBlackFrame", true)
        }
        StudioMedia3Pipeline.attachWarnings(result, ir, compiled.plan, listOfNotNull(stillTimeWarning))
        return result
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
                            val hitJson = StudioMedia3Pipeline.buildResultJson(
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
                    val resultJson = StudioMedia3Pipeline.buildResultJson(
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
                                setSpeed(StudioMedia3Pipeline.constantSpeedProvider(clip.speed))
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
            StudioMedia3Pipeline.appendAudioTrackSequences(context, ir, baseDir, audioSeqs)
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

        val composition = StudioMedia3Pipeline.buildMedia3Composition(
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

        StudioMedia3Pipeline.runTransformerSync(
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
            val hasAudio = StudioMedia3Pipeline.hasOutputAudio(ir, plan)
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
                val retryComp = StudioMedia3Pipeline.buildMedia3Composition(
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
                StudioMedia3Pipeline.runTransformerSync(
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
                StudioStillAndPdfRenderer.extractVerifyFramesBatch(context, outFile, missingTargets, maxWidth = 480)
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


    // ------------------------------------------------------------------ Collaborator delegates

    fun pdf(context: Context, spec: JSONObject): JSONObject =
        StudioStillAndPdfRenderer.pdf(context, spec)

    internal fun parseLayoutAuditIssuesJson(
        rawJson: String,
        authoredW: Int,
        authoredH: Int,
    ): List<StudioTimelineIr.LintIssue> =
        StudioStillAndPdfRenderer.parseLayoutAuditIssuesJson(rawJson, authoredW, authoredH)

    internal fun resolveStillTimeMs(
        requestedTimeMs: Long,
        ir: StudioTimelineIr.TimelineIr,
    ): Pair<Long, String?> =
        StudioStillAndPdfRenderer.resolveStillTimeMs(requestedTimeMs, ir)

    internal fun selectActiveClipsAtTime(
        clips: List<StudioTimelineIr.VideoClipIr>,
        timeMs: Long,
        compositionDurationMs: Long,
    ): List<StudioTimelineIr.VideoClipIr> =
        StudioStillAndPdfRenderer.selectActiveClipsAtTime(clips, timeMs, compositionDurationMs)

    internal fun effectiveClipDurationMs(
        clip: StudioTimelineIr.VideoClipIr,
        probe: StudioSmartPlanner.StreamProbe?,
    ): Long = StudioMedia3Pipeline.effectiveClipDurationMs(clip, probe)

    internal fun assignVideoOverlayLanes(
        clips: List<StudioTimelineIr.VideoClipIr>,
        probes: List<StudioSmartPlanner.StreamProbe>,
    ): List<List<StudioMedia3Pipeline.VideoLaneClip>> =
        StudioMedia3Pipeline.assignVideoOverlayLanes(clips, probes)

    internal fun computeOverlayNdcGeometry(
        rect: StudioTimelineIr.NormalizedRect?,
        alpha: Float,
        scaleToRect: Boolean = false,
    ): StudioMedia3Pipeline.OverlayNdcGeometry =
        StudioMedia3Pipeline.computeOverlayNdcGeometry(rect, alpha, scaleToRect)

    internal fun rectToMedia3OverlaySettings(
        rect: StudioTimelineIr.NormalizedRect?,
        alpha: Float,
        scaleToRect: Boolean = false,
    ): StaticOverlaySettings =
        StudioMedia3Pipeline.rectToMedia3OverlaySettings(rect, alpha, scaleToRect)

    internal fun resolveCompositionHdrMode(
        ir: StudioTimelineIr.TimelineIr,
        probes: List<StudioSmartPlanner.StreamProbe>,
        hasMultiLaneOverlay: Boolean,
    ): Int = StudioMedia3Pipeline.resolveCompositionHdrMode(ir, probes, hasMultiLaneOverlay)

    internal fun formatRenderError(
        t: Throwable,
        probes: List<StudioSmartPlanner.StreamProbe> = emptyList(),
    ): String = StudioMedia3Pipeline.formatRenderError(t, probes)

    internal fun parseVerifyFrameTimes(spec: JSONObject, durationMs: Long): List<Long> =
        StudioMedia3Pipeline.parseVerifyFrameTimes(spec, durationMs)

    internal fun collectResultWarnings(
        ir: StudioTimelineIr.TimelineIr,
        planWarnings: List<String> = emptyList(),
        runtimeWarnings: List<String> = emptyList(),
    ): Pair<List<String>, JSONArray> =
        StudioMedia3Pipeline.collectResultWarnings(ir, planWarnings, runtimeWarnings)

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
