package app.pi.bridge.studio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import androidx.annotation.OptIn
import androidx.exifinterface.media.ExifInterface
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.transformer.EditedMediaItemSequence
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import app.pi.bridge.MediaJobManager
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.media.MediaAnalyzerEngine
import app.pi.bridge.media.PiMuxerFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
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

    // Balanced background-yielding render pool (LESS_FAVORABLE stays eligible for big/mid SoC cores).
    private val renderExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_LESS_FAVORABLE) }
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
                    ?: if (probeDur > 0L) {
                        StudioMedia3Effects.computeSpeedMappedDurationMs(
                            rawDurationMs = (probeDur - clip.inMs).coerceAtLeast(100L),
                            baseSpeed = clip.speed,
                            segments = clip.speedSegments,
                        )
                    } else {
                        3000L
                    }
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
        for ((i, c) in ir.videoClips.withIndex()) {
            for ((j, ef) in c.videoEffects.withIndex()) {
                if (ef.path.isNotBlank()) verifySourceExists("clips[$i].effects[$j](${ef.type})", ef.path)
            }
        }
        for ((j, ef) in ir.videoEffects.withIndex()) {
            if (ef.path.isNotBlank()) verifySourceExists("effects[$j](${ef.type})", ef.path)
        }
        val outContainer = PiMuxerFactory.resolveContainer(ir.container, null)
        val hasSkipSilenceOnVideo = !outContainer.isAudioOnly && ir.videoClips.isNotEmpty() && (
            ir.audioEffects.any { it.type == "skip_silence" } ||
                ir.videoClips.any { c -> c.audioEffects.any { it.type == "skip_silence" } }
            )
        if (hasSkipSilenceOnVideo) {
            allIssues.add(
                StudioTimelineIr.LintIssue(
                    severity = "warning",
                    rule = "skip-silence-on-video",
                    message = "skip_silence（SilenceSkippingAudioProcessor）仅缩短音频时长而不会裁剪视频画面，在带视频的时间线上可能导致音画逐渐错位。",
                    fix = "建议仅对纯音频导出（container='m4a'/'wav'）或独立配音轨使用 skip_silence。",
                ),
            )
        }

        val hasSdrOnlyEffects = ir.videoEffects.any { it.requiresSdrToneMap() } ||
            ir.videoClips.any { c -> c.videoEffects.any { it.requiresSdrToneMap() } }
        if (ir.hdrMode == "keep" && hasSdrOnlyEffects) {
            allIssues.add(
                StudioTimelineIr.LintIssue(
                    severity = "warning",
                    rule = "hdr-keep-with-sdr-effect",
                    message = "已指定 hdrMode='keep'，但时间线包含仅支持 SDR 的特效（brightness/contrast/hsl/lut/image/inverted），Media3 将自动降级为 OpenGL HDR->SDR 色调映射。",
                    fix = "如需保留 10-bit HDR 输出，请移除上述 SDR 特效。",
                ),
            )
        }
        fun checkBlurBgScale(scope: String, effects: List<StudioMedia3Effects.VideoEffectSpec>, w: Int, h: Int) {
            if (w <= 0 || h <= 0) return
            for ((j, ef) in effects.withIndex()) {
                if (ef.type == "blur_bg") {
                    val texW = (w / ef.scaleX).roundToInt()
                    val texH = (h / ef.scaleY).roundToInt()
                    if (texW > 4096 || texH > 4096) {
                        allIssues.add(
                            StudioTimelineIr.LintIssue(
                                severity = "warning",
                                rule = "blur-bg-large-texture",
                                message = "$scope[$j](blur_bg) 的中间纹理尺寸为 ${texW}×${texH}（超过 4096px），在部分移动 GPU 上可能触发显存不足。",
                                fix = "建议调大 scaleX/scaleY 或先降低输入分辨率。",
                            ),
                        )
                    }
                }
            }
        }
        checkBlurBgScale("effects", ir.videoEffects, ir.width, ir.height)
        for ((i, c) in ir.videoClips.withIndex()) {
            val probe = plan.clipProbes.getOrNull(i)
            val clipW = if (probe != null && probe.valid && probe.width > 0) {
                if (probe.rotation % 180 != 0) probe.height else probe.width
            } else ir.width
            val clipH = if (probe != null && probe.valid && probe.height > 0) {
                if (probe.rotation % 180 != 0) probe.width else probe.height
            } else ir.height
            checkBlurBgScale("clips[$i].effects", c.videoEffects, clipW, clipH)
            val ch = probe?.channelCount ?: 0
            if (ch > 0) {
                for ((j, aef) in c.audioEffects.withIndex()) {
                    if (aef.type == "channel_map" && aef.channels.any { it >= ch }) {
                        allIssues.add(
                            StudioTimelineIr.LintIssue(
                                severity = "error",
                                rule = "channel-map-out-of-bounds",
                                message = "clips[$i].audioEffects[$j](channel_map) 包含超出源声道数($ch)的索引（有效 0..${ch - 1}）。",
                            ),
                        )
                    }
                    if (aef.type == "channel_mix") {
                        if ((aef.mode == "mono" || aef.mode == "stereo") && ch > 6) {
                            allIssues.add(
                                StudioTimelineIr.LintIssue(
                                    severity = "error",
                                    rule = "channel-mix-unsupported-channels",
                                    message = "clips[$i].audioEffects[$j](channel_mix:${aef.mode}) 源声道数为 $ch；Media3 内置恒功率矩阵仅支持 1..6 声道。",
                                    fix = "7/8 声道请使用 mode='matrix' 显式提供 inputChannels×outputChannels 矩阵。",
                                ),
                            )
                        } else if (aef.mode == "matrix" && aef.inputChannels != ch) {
                            allIssues.add(
                                StudioTimelineIr.LintIssue(
                                    severity = "error",
                                    rule = "channel-mix-input-mismatch",
                                    message = "clips[$i].audioEffects[$j](channel_mix:matrix) 声明 inputChannels=${aef.inputChannels}，但源音频实际为 $ch 声道。",
                                ),
                            )
                        }
                    }
                }
            }
        }
        if (!ir.resumeFromPath.isNullOrBlank()) {
            val resumeFile = runCatching {
                val u = StudioSmartPlanner.resolveMediaUri(context, compiled.baseDir, ir.resumeFromPath)
                u.path?.takeIf { u.scheme == "file" }?.let { File(it) }
            }.getOrNull()
            val outRaw = spec.optString("outputPath", "").ifBlank { spec.optString("output", "") }.trim()
            val outFileCheck = outRaw.takeIf { it.isNotEmpty() }?.let {
                runCatching { MediaPathResolver.resolveOutputFile(context, it, "out.mp4") }.getOrNull()
            }
            if (resumeFile == null || !resumeFile.isFile || resumeFile.length() <= 0L) {
                allIssues.add(
                    StudioTimelineIr.LintIssue(
                        severity = "warning",
                        rule = "resume-source-missing",
                        message = "resumeFromPath 指向的文件不存在或为空（${ir.resumeFromPath}），将自动回退为全量导出。",
                    ),
                )
            } else if (outFileCheck != null && resumeFile.canonicalPath == outFileCheck.canonicalPath) {
                allIssues.add(
                    StudioTimelineIr.LintIssue(
                        severity = "warning",
                        rule = "resume-same-output-path",
                        message = "Media3 Transformer.resume 要求 outputPath 与 resumeFromPath 不同，相同路径将回退为全量导出。",
                    ),
                )
            } else if (outContainer != PiMuxerFactory.OutputContainer.MP4) {
                allIssues.add(
                    StudioTimelineIr.LintIssue(
                        severity = "warning",
                        rule = "resume-requires-mp4",
                        message = "Media3 Transformer.resume 仅支持 MP4 容器，当前容器为 ${outContainer.id}，将自动回退为全量导出。",
                    ),
                )
            }
        }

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

    fun still(context: Context, spec: JSONObject): JSONObject {
        val compiled = compileAndPlan(context, spec, previewMode = false)
        val ir = compiled.ir
        val enableUltraHdr = spec.optBoolean("enableUltraHdr", false)
        val explicitFormat = spec.optString("format", "").trim().lowercase(Locale.US)
        val format = explicitFormat.ifBlank {
            val hint = spec.optString("outputPath", "")
                .ifBlank { spec.optString("output", "") }
                .ifBlank { spec.optJSONArray("outputPaths")?.optString(0, "").orEmpty() }
                .trim().lowercase(Locale.US)
            when {
                hint.endsWith(".jpg") || hint.endsWith(".jpeg") -> "jpg"
                hint.endsWith(".webp") -> "webp"
                hint.endsWith(".png") -> "png"
                enableUltraHdr -> "jpg"
                else -> "png"
            }
        }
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
        val defaultQ = if (ext == "png") 100 else 92
        val rawQuality = when {
            spec.has("imageQuality") && !spec.isNull("imageQuality") -> spec.optInt("imageQuality", defaultQ)
            spec.opt("quality") is Number -> spec.optInt("quality", defaultQ)
            else -> defaultQ
        }
        val quality = rawQuality.coerceIn(10, 100)

        fun saveFrame(bmp: Bitmap, outFile: File, tMs: Long): JSONObject {
            val actualW = bmp.width
            val actualH = bmp.height
            val hasGainmap = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && bmp.hasGainmap()
            try {
                FileOutputStream(outFile).use { fos -> bmp.compress(compressFmt, quality, fos) }
            } finally {
                runCatching { if (!bmp.isRecycled) bmp.recycle() }
            }
            val guestOut = MediaPathResolver.toGuestPath(context, outFile)
            val fileLen = outFile.length()
            return JSONObject()
                .put("path", guestOut)
                .put("outputPath", guestOut)
                .put("hostPath", outFile.absolutePath)
                .put("bytes", fileLen)
                .put("sizeBytes", fileLen)
                .put("width", actualW)
                .put("height", actualH)
                .put("timeMs", tMs)
                .put("format", ext)
                .put("hasGainmap", hasGainmap)
        }

        val rawTimes = spec.optJSONArray("timesMs") ?: spec.optJSONArray("timestampsMs")
        if (rawTimes != null && rawTimes.length() > 0) {
            val reqTimes = (0 until min(rawTimes.length(), 60))
                .mapNotNull { rawTimes.optDouble(it, Double.NaN).takeIf { v -> !v.isNaN() && !v.isInfinite() }?.roundToLong()?.coerceAtLeast(0L) }
            if (reqTimes.isNotEmpty()) {
                val resolved = reqTimes.map { resolveStillTimeMs(it, ir) }
                val outPaths = spec.optJSONArray("outputPaths")
                val rawDir = spec.optString("outputDir", "").ifBlank { spec.optString("outputPath", "") }.trim()
                val outDir = MediaPathResolver.resolveOutputDir(
                    context = context,
                    raw = rawDir.ifBlank { null },
                    defaultSubdir = ".pi-studio-tmp/stills_${System.currentTimeMillis()}",
                )
                val framesArr = JSONArray()
                StudioStillAndPdfRenderer.renderDirectStillBatch(
                    context = context.applicationContext,
                    compiled = compiled,
                    timesMs = resolved.map { it.first },
                    enableUltraHdr = enableUltraHdr,
                ) { idx, tMs, bmp ->
                    val explicitItem = outPaths?.optString(idx, "")?.trim().orEmpty()
                    val file = if (explicitItem.isNotEmpty()) {
                        MediaPathResolver.resolveOutputFile(context, explicitItem, "frame-$idx.$ext").apply { parentFile?.mkdirs() }
                    } else {
                        File(outDir, String.format(Locale.US, "frame-%02d-at-%dms.%s", idx, tMs, ext))
                    }
                    framesArr.put(saveFrame(bmp, file, tMs))
                }
                val result = JSONObject()
                    .put("ok", true)
                    .put("outputDir", MediaPathResolver.toGuestPath(context, outDir))
                    .put("count", framesArr.length())
                    .put("frames", framesArr)
                StudioMedia3Pipeline.attachWarnings(result, ir, compiled.plan, resolved.mapNotNull { it.second }.distinct())
                return result
            }
        }

        val (timeMs, stillTimeWarning) = resolveStillTimeMs(spec.optLong("timeMs", 0L), ir)
        val explicitOut = spec.optString("outputPath", "").ifBlank { spec.optString("output", "") }.trim()
        val outFile = MediaPathResolver.resolveOutputFile(
            context = context,
            raw = explicitOut.ifBlank { ".pi-studio-tmp/studio_still_${System.currentTimeMillis()}.$ext" },
            defaultName = "studio_still_${System.currentTimeMillis()}.$ext",
        ).apply { parentFile?.mkdirs() }
        val bmp = StudioStillAndPdfRenderer.renderDirectStillBitmap(
            context.applicationContext,
            compiled,
            timeMs,
            enableUltraHdr = enableUltraHdr,
        )
        val result = saveFrame(bmp, outFile, timeMs)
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
        val wantsNative = spec.has("nativeScene") ||
            spec.optBoolean("nativeBench", false) ||
            spec.optString("engine", "").trim().equals("native", ignoreCase = true)
        if (wantsNative) {
            return startNativeRender(appContext, spec, previewMode, capturedCwd)
        }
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

    private fun startNativeRender(
        appContext: Context,
        spec: JSONObject,
        previewMode: Boolean,
        capturedCwd: String?,
    ): JSONObject {
        if (!StudioNativeRenderer.isSupported()) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.UNSUPPORTED, "Native HardwareRenderer 需要 Android 10 (API 29) 及以上。", stage = "render"),
            )
        }
        val sceneSpec = if (spec.optBoolean("nativeBench", false)) {
            StudioNativeRenderer.buildBenchmarkScene(
                width = spec.optInt("width", if (previewMode) 1280 else 1920),
                height = spec.optInt("height", if (previewMode) 720 else 1080),
                fps = spec.optInt("fps", 30),
                durationMs = spec.optLong("durationMs", 10_000L),
                enableOperatingRate = spec.optBoolean("enableOperatingRate", true),
            )
        } else {
            StudioNativeRenderer.parseSceneJson(spec.optJSONObject("nativeScene") ?: spec)
        }
        val rawOutPath = spec.optString("outputPath", "").ifBlank {
            spec.optJSONObject("output")?.optString("path", "").orEmpty()
        }.ifBlank { spec.optString("output", "") }.trim()
        val outFile = MediaPathResolver.resolveOutputFile(
            context = appContext,
            raw = rawOutPath.ifBlank { null },
            defaultName = "studio_native_${System.currentTimeMillis()}.mp4",
        )
        outFile.parentFile?.mkdirs()

        val job = MediaJobManager.create("studio_native_render")
        val waitSync = spec.optBoolean("sync", false)
        val task = Runnable {
            try {
                MediaPathResolver.withRequestCwd(appContext, capturedCwd) {
                    job.updateProgress(10, "native_hardware_renderer")
                    val res = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        StudioNativeRenderer.renderToMp4(sceneSpec, outFile)
                    } else {
                        throw IllegalStateException("Android 10+ required")
                    }
                    val guestOut = MediaPathResolver.toGuestPath(appContext, outFile)
                    val json = res.toJson()
                        .put("path", guestOut)
                        .put("outputPath", guestOut)
                        .put("hostPath", outFile.absolutePath)
                    job.complete(json)
                }
            } catch (t: Throwable) {
                job.fail(t.message ?: t.javaClass.simpleName)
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
            .put("tier", "tier1_5_native_hardware_renderer")
            .put("outputPath", MediaPathResolver.toGuestPath(appContext, outFile))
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
                StudioMedia3Pipeline.appendDecoupledClipAudioSequences(context, baseDir, sortedPairs, audioSeqs)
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
                compositionAudioProcessors = StudioMedia3Effects.buildAudioProcessors(ir.audioEffects),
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

        val resumeFile = ir.resumeFromPath?.takeIf { it.isNotBlank() && segmentOffsetMs == 0L }?.let { raw ->
            runCatching {
                val u = StudioSmartPlanner.resolveMediaUri(context, baseDir, raw)
                u.path?.takeIf { u.scheme == "file" }?.let { File(it) }?.takeIf { it.isFile && it.length() > 0L }
            }.getOrNull()
        }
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
            resumeFromFile = resumeFile,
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
        StudioSmartPlanner.clearProbeCache()
        if (aggressive) {
            runCatching {
                File(context.applicationContext.cacheDir, "studio_verify").deleteRecursively()
            }
        }
    }

    fun clearCache(context: Context): JSONObject {
        val freed = StudioSegmentCache.clear(context, aggressive = true)
        StudioSmartPlanner.clearProbeCache()
        runCatching {
            File(context.applicationContext.cacheDir, "studio_verify").deleteRecursively()
        }
        return JSONObject()
            .put("cleared", true)
            .put("freedBytes", freed)
    }
}
