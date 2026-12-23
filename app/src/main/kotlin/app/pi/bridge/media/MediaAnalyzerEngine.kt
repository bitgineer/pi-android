package app.pi.bridge.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.provider.MediaStore
import android.util.Size
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.GlTextureInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.util.Clock
import androidx.media3.common.util.GlRect
import androidx.media3.common.util.Size as Media3Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.ByteBufferGlEffect
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.inspector.MediaExtractorCompat
import androidx.media3.inspector.frame.FrameExtractor
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultAssetLoaderFactory
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExperimentalAnalyzerModeFactory
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import app.pi.bridge.MediaJobManager
import app.pi.bridge.MediaLibraryEngine
import app.pi.bridge.MediaPathResolver
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Official Media3 1.11.1 hardware perceptual analysis & lossless PCM/WAV engine:
 *  - [analyzeAudio] / [analyzeAudioSequences]: runs `ExperimentalAnalyzerModeFactory.buildAnalyzer()`
 *    with `sinkOnly` [AudioMetricsAnalyzerProcessor] (no video decode, no output copy, Hölder-gated
 *    4x True-Peak, decimated FFT/VAD, fingerprint LRU cache & in-flight coalescing).
 *  - [exportCompositionToWav]: runs `ExperimentalAnalyzerModeFactory.buildAnalyzer()` with
 *    [WavSinkAudioProcessor] writing mixed & mastered 16-bit PCM directly into official `WavMuxer`.
 *  - [generateContactSheet] / [generateTimelineStrip]: 4-route intelligent hardware frame extraction
 *    (system `loadThumbnail` cache, lock-free hardware `MMR` keyframe seek, single-pass hardware
 *    sequential decode with [TargetTimestampsDropGlEffect], and FIFO-locked hardware `FrameExtractor`).
 *  - [detectSceneCuts] / [scanVideo] / [analyzeVideoUnified]: single-pass hardware GPU pipelines
 *    with official `FrameDropEffect` / [TargetTimestampsDropGlEffect] before `ByteBufferGlEffect`.
 */
@OptIn(UnstableApi::class)
object MediaAnalyzerEngine {

    private const val ANALYZE_TIMEOUT_SEC = 180L
    private const val FRAME_TIMEOUT_SEC = 12L
    private const val MAX_BATCH_TILES = 64
    private const val SINGLE_PASS_MAX_SPAN_MS = 90_000L
    internal const val UNIFIED_SINGLE_PASS_MAX_DURATION_MS = 120_000L
    private const val DEFAULT_MAX_RETURNED_SHOTS = 60
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp", "avif")
    private const val COPY_BUFFER_BYTES = 64 * 1024

    private data class VideoTrackProbe(
        val hasVideo: Boolean,
        val durationMs: Long,
        val width: Int,
        val height: Int,
        val isHdr: Boolean = false,
        val mimeType: String? = null,
    )

    internal data class KeyframeCoverage(
        val uniqueSyncCount: Int,
        val totalRequested: Int,
        val sparseGop: Boolean,
        val resolvedSyncMsByIndex: LongArray? = null,
        val videoCodecMime: String? = null,
    )

    /** Pure-JVM helper determining whether keyframe-only seeks collapse too many requested buckets. */
    internal fun isSparseGop(uniqueSyncCount: Int, totalRequested: Int): Boolean {
        if (totalRequested < 2) return false
        val minDistinct = max(2, (totalRequested * 3 + 3) / 4)
        return uniqueSyncCount < minDistinct
    }

    /**
     * Pure-JVM guard deciding whether full-file single-pass sequential GPU decode is worthwhile
     * (`<= 120s`) vs fast keyframe sampling for long videos (e.g. 10-60 min 4K recordings).
     */
    internal fun shouldUseSinglePassForVideoDuration(durationMs: Long): Boolean =
        durationMs in 1L..UNIFIED_SINGLE_PASS_MAX_DURATION_MS

    // --------------------------------------------------- Audio Analysis ----

    /**
     * Analyzes a single audio or video file's audio track via official Media3
     * `ExperimentalAnalyzerModeFactory` + `sinkOnly` [AudioMetricsAnalyzerProcessor],
     * with file-fingerprint LRU caching and in-flight coalescing.
     */
    fun analyzeAudio(
        context: Context,
        source: String,
        startMs: Long = -1L,
        endMs: Long = -1L,
        silenceThresholdDb: Double = -38.0,
        minSilenceMs: Long = 350L,
        paddingMs: Long = 60L,
        waveformBuckets: Int = 96,
        computeBeats: Boolean = true,
        speechDetectionMode: String = "auto",
        cancelSignal: AtomicBoolean? = null,
        onCancelAction: (((() -> Unit)?) -> Unit)? = null,
    ): AudioAnalysisReport {
        val appContext = context.applicationContext
        validateClipRange(startMs, endMs)
        val uri = MediaPathResolver.resolveInputUri(appContext, source)

        val fingerprint = MediaExecutionScheduler.computeSourceFingerprint(appContext, uri)
        val cacheKey = if (fingerprint != null && cancelSignal == null && onCancelAction == null) {
            "aud|$fingerprint|$startMs|$endMs|$silenceThresholdDb|$minSilenceMs|$paddingMs|$waveformBuckets|$computeBeats|$speechDetectionMode"
        } else {
            null
        }
        if (cacheKey != null) {
            MediaExecutionScheduler.getCachedAudioReport(cacheKey)?.let { return it }
        }

        fun runFresh(): AudioAnalysisReport {
            val itemBuilder = MediaItem.Builder().setUri(uri)
            if (startMs >= 0L || endMs > 0L) {
                val clip = MediaItem.ClippingConfiguration.Builder()
                if (startMs >= 0L) clip.setStartPositionMs(startMs)
                if (endMs > 0L) clip.setEndPositionMs(endMs)
                itemBuilder.setClippingConfiguration(clip.build())
            }
            val edited = EditedMediaItem.Builder(itemBuilder.build())
                .setRemoveVideo(true)
                .build()
            val seq = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
                .addItem(edited)
                .build()
            val report = analyzeAudioSequences(
                context = appContext,
                sequences = listOf(seq),
                extraAudioProcessors = emptyList(),
                silenceThresholdDb = silenceThresholdDb,
                minSilenceMs = minSilenceMs,
                paddingMs = paddingMs,
                waveformBuckets = waveformBuckets,
                computeBeats = computeBeats,
                speechDetectionMode = speechDetectionMode,
                cancelSignal = cancelSignal,
                onCancelAction = onCancelAction,
            )
            if (cacheKey != null) {
                MediaExecutionScheduler.putCachedAudioReport(cacheKey, report)
            }
            return report
        }

        return if (cacheKey != null) {
            MediaExecutionScheduler.coalesce(cacheKey) {
                MediaExecutionScheduler.getCachedAudioReport(cacheKey) ?: runFresh()
            }
        } else {
            runFresh()
        }
    }

    /**
     * Batch audio analysis over multiple sources (up to 2-way parallel across dual analyzer loopers)
     * with per-item error isolation so a single silent or video-only file never aborts the batch.
     */
    fun analyzeAudioBatch(
        context: Context,
        sources: List<String>,
        startMs: Long = -1L,
        endMs: Long = -1L,
        silenceThresholdDb: Double = -38.0,
        minSilenceMs: Long = 350L,
        paddingMs: Long = 60L,
        waveformBuckets: Int = 96,
        computeBeats: Boolean = true,
        speechDetectionMode: String = "auto",
        summary: Boolean = true,
        maxBeats: Int? = null,
        maxOnsets: Int? = null,
        includeBeats: Boolean = !summary,
        includeOnsets: Boolean = !summary,
        includeWaveform: Boolean = !summary,
        includeTimeline: Boolean = false,
        maxTimelinePoints: Int? = null,
    ): JSONObject {
        val appContext = context.applicationContext
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        fun runSingle(src: String): Pair<Boolean, JSONObject> =
            try {
                val report = analyzeAudio(
                    context = appContext,
                    source = src,
                    startMs = startMs,
                    endMs = endMs,
                    silenceThresholdDb = silenceThresholdDb,
                    minSilenceMs = minSilenceMs,
                    paddingMs = paddingMs,
                    waveformBuckets = waveformBuckets,
                    computeBeats = computeBeats,
                    speechDetectionMode = speechDetectionMode,
                )
                val itemJson = report.toJson(
                    summary = summary,
                    maxBeats = maxBeats,
                    maxOnsets = maxOnsets,
                    includeBeats = includeBeats,
                    includeOnsets = includeOnsets,
                    includeWaveform = includeWaveform,
                    includeTimeline = includeTimeline,
                    maxTimelinePoints = maxTimelinePoints,
                ).put("ok", true).put("source", src)
                if (startMs >= 0L) {
                    itemJson.put("startMs", startMs)
                    itemJson.put("windowOffsetMs", startMs)
                }
                if (endMs > 0L) itemJson.put("endMs", endMs)
                true to itemJson
            } catch (err: Exception) {
                val msg = if (err is DeviceActionException) err.denial.toMessage() else (err.message ?: err::class.java.simpleName)
                false to JSONObject()
                    .put("ok", false)
                    .put("source", src)
                    .put("error", msg)
            }

        // Dispatch heavy audio decode batches on `jobPool` in 2-way waves (matching the 2 analyzer
        // loopers) so `lightPool` stays 100% responsive for gallery list/thumbnail/inspect calls.
        val itemsArr = JSONArray()
        var succeeded = 0
        var failed = 0
        val waveSize = 2
        var waveStart = 0
        while (waveStart < sources.size) {
            val waveEnd = min(sources.size, waveStart + waveSize)
            val waveResults: List<Pair<Boolean, JSONObject>> = if (waveEnd - waveStart <= 1) {
                listOf(runSingle(sources[waveStart]))
            } else {
                val futs = (waveStart until waveEnd).map { idx ->
                    val src = sources[idx]
                    MediaExecutionScheduler.submitJob(
                        Callable {
                            MediaPathResolver.withRequestCwd(appContext, capturedCwd) {
                                runSingle(src)
                            }
                        },
                    )
                }
                futs.mapIndexed { offset, fut ->
                    try {
                        fut.get(ANALYZE_TIMEOUT_SEC + 10L, TimeUnit.SECONDS)
                    } catch (err: Throwable) {
                        runCatching { fut.cancel(true) }
                        false to JSONObject()
                            .put("ok", false)
                            .put("source", sources[waveStart + offset])
                            .put("error", err.message ?: err::class.java.simpleName)
                    }
                }
            }
            for ((ok, obj) in waveResults) {
                itemsArr.put(obj)
                if (ok) succeeded++ else failed++
            }
            waveStart = waveEnd
        }
        return JSONObject()
            .put("mode", "batch")
            .put("total", sources.size)
            .put("count", sources.size)
            .put("succeeded", succeeded)
            .put("failed", failed)
            .put("items", itemsArr)
    }

    /**
     * Analyzes the mixed audio output of one or more [EditedMediaItemSequence]s + optional mastering
     * processors via official Media3 `ExperimentalAnalyzerModeFactory` (used for 2-pass exact LUFS
     * normalization and Track-0 auto-ducking speech detection).
     */
    fun analyzeAudioSequences(
        context: Context,
        sequences: List<EditedMediaItemSequence>,
        extraAudioProcessors: List<androidx.media3.common.audio.AudioProcessor>,
        silenceThresholdDb: Double = -38.0,
        minSilenceMs: Long = 350L,
        paddingMs: Long = 60L,
        waveformBuckets: Int = 96,
        computeBeats: Boolean = true,
        speechDetectionMode: String = "auto",
        cancelSignal: AtomicBoolean? = null,
        onCancelAction: (((() -> Unit)?) -> Unit)? = null,
    ): AudioAnalysisReport {
        val appContext = context.applicationContext
        val meter = AudioMetricsAnalyzerProcessor(
            silenceThresholdDb = silenceThresholdDb,
            minSilenceMs = minSilenceMs,
            paddingMs = paddingMs,
            waveformBuckets = waveformBuckets,
            computeBeats = computeBeats,
            speechDetectionMode = speechDetectionMode,
            sinkOnly = true,
        )
        val allProcessors = ArrayList<androidx.media3.common.audio.AudioProcessor>(extraAudioProcessors.size + 1).apply {
            addAll(extraAudioProcessors)
            add(meter)
        }
        val comp = Composition.Builder(sequences)
            .setEffects(Effects(allProcessors, emptyList()))
            .build()

        runAnalyzerComposition(
            appContext = appContext,
            composition = comp,
            label = "音频分析",
            videoPass = false,
            cancelSignal = cancelSignal,
            onCancelAction = onCancelAction,
        )
        return meter.buildReport()
    }

    /**
     * Lossless 16-bit PCM WAV export through official Media3 `ExperimentalAnalyzerModeFactory` +
     * [WavSinkAudioProcessor] + official `androidx.media3.muxer.WavMuxer`.
     */
    fun exportCompositionToWav(
        context: Context,
        sequences: List<EditedMediaItemSequence>,
        compositionAudioProcessors: List<androidx.media3.common.audio.AudioProcessor>,
        outputFile: File,
        job: MediaJobManager.JobHandle? = null,
        onCancelAction: (((() -> Unit)?) -> Unit)? = null,
    ): Long {
        val appContext = context.applicationContext
        val sink = WavSinkAudioProcessor(outputFile)
        val allProcessors = ArrayList<androidx.media3.common.audio.AudioProcessor>(compositionAudioProcessors.size + 1).apply {
            addAll(compositionAudioProcessors)
            add(sink)
        }
        val comp = Composition.Builder(sequences)
            .setEffects(Effects(allProcessors, emptyList()))
            .build()
        try {
            runAnalyzerComposition(
                appContext = appContext,
                composition = comp,
                label = "WAV 导出",
                videoPass = false,
                job = job,
                onCancelAction = onCancelAction,
            )
            sink.finishAndClose()
            return sink.durationMs
        } catch (err: Throwable) {
            sink.closeQuietly()
            runCatching { if (outputFile.exists()) outputFile.delete() }
            throw err
        }
    }

    internal fun validateClipRange(startMs: Long, endMs: Long) {
        if (startMs >= 0L && endMs > 0L && endMs <= startMs) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "无效时间范围：endMs($endMs) 必须大于 startMs($startMs)。"),
            )
        }
    }

    private fun runAnalyzerComposition(
        appContext: Context,
        composition: Composition,
        label: String,
        videoPass: Boolean = true,
        job: MediaJobManager.JobHandle? = null,
        cancelSignal: AtomicBoolean? = null,
        onCancelAction: (((() -> Unit)?) -> Unit)? = null,
        earlyStopSignal: AtomicBoolean? = null,
        onEarlyStopAction: (((() -> Unit)?) -> Unit)? = null,
    ) {
        fun executeOnLooper(slot: MediaExecutionScheduler.AnalyzerLooperSlot) {
            val analyzerThread = slot.thread
            val analyzerHandler = slot.handler
            val latch = CountDownLatch(1)
            val failureRef = AtomicReference<Throwable?>(null)
            val activeRef = AtomicReference<Transformer?>(null)
            val pollRef = AtomicReference<Runnable?>(null)
            val dummyFile = File(appContext.cacheDir, "pi-analyzer-${UUID.randomUUID()}.tmp")

            fun isCancelledNow(): Boolean = (job?.isCancelled == true) || (cancelSignal?.get() == true)

            fun cancelOnAnalyzerThread(waitMs: Long = 0L) {
                val done = if (waitMs > 0L && Thread.currentThread() !== analyzerThread) CountDownLatch(1) else null
                val action = Runnable {
                    try {
                        pollRef.getAndSet(null)?.let { analyzerHandler.removeCallbacks(it) }
                        activeRef.getAndSet(null)?.let { runCatching { it.cancel() } }
                        latch.countDown()
                    } finally {
                        done?.countDown()
                    }
                }
                if (Thread.currentThread() === analyzerThread) {
                    action.run()
                } else {
                    analyzerHandler.post(action)
                    if (done != null) {
                        runCatching { done.await(waitMs, TimeUnit.MILLISECONDS) }
                    }
                }
            }

            val cancelNow: () -> Unit = { cancelOnAnalyzerThread(waitMs = 0L) }

            if (onCancelAction != null) {
                onCancelAction(cancelNow)
            } else if (job != null) {
                job.addCancelHook(cancelNow)
            }
            onEarlyStopAction?.invoke(cancelNow)

            try {
                if (isCancelledNow()) {
                    throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "$label 已取消。"))
                }

                analyzerHandler.post {
                    if (isCancelledNow()) {
                        latch.countDown()
                        return@post
                    }
                    try {
                        val decoderFactory = DefaultDecoderFactory.Builder(appContext)
                            .setEnableDecoderFallback(true)
                            .setShouldConfigureOperatingRate(true)
                            .build()
                        val assetLoaderFactory = DefaultAssetLoaderFactory(
                            appContext,
                            decoderFactory,
                            Clock.DEFAULT,
                            /* logSessionId= */ null,
                        )
                        val base = Transformer.Builder(appContext)
                            .setAssetLoaderFactory(assetLoaderFactory)
                            .setLooper(slot.looper)
                            .build()
                        val analyzer = ExperimentalAnalyzerModeFactory.buildAnalyzer(appContext, base)
                            .buildUpon()
                            .addListener(
                                object : Transformer.Listener {
                                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                        pollRef.getAndSet(null)?.let { analyzerHandler.removeCallbacks(it) }
                                        activeRef.set(null)
                                        latch.countDown()
                                    }

                                    override fun onError(
                                        composition: Composition,
                                        exportResult: ExportResult,
                                        exportException: ExportException,
                                    ) {
                                        pollRef.getAndSet(null)?.let { analyzerHandler.removeCallbacks(it) }
                                        activeRef.set(null)
                                        failureRef.set(exportException)
                                        latch.countDown()
                                    }
                                },
                            )
                            .build()
                        activeRef.set(analyzer)
                        if (isCancelledNow()) {
                            activeRef.set(null)
                            latch.countDown()
                            return@post
                        }
                        analyzer.start(composition, dummyFile.absolutePath)

                        if (job != null) {
                            val holder = ProgressHolder()
                            val poll = object : Runnable {
                                override fun run() {
                                    val t = activeRef.get() ?: return
                                    if (isCancelledNow() || latch.count == 0L) return
                                    val st = runCatching { t.getProgress(holder) }
                                        .getOrDefault(Transformer.PROGRESS_STATE_NOT_STARTED)
                                    if (st == Transformer.PROGRESS_STATE_AVAILABLE) {
                                        job.updateProgress(holder.progress.coerceIn(1, 98), "encoding")
                                    }
                                    analyzerHandler.postDelayed(this, 300L)
                                }
                            }
                            pollRef.set(poll)
                            analyzerHandler.postDelayed(poll, 300L)
                        }
                    } catch (err: Throwable) {
                        pollRef.getAndSet(null)?.let { analyzerHandler.removeCallbacks(it) }
                        activeRef.set(null)
                        failureRef.set(err)
                        latch.countDown()
                    }
                }

                val completed = try {
                    latch.await(ANALYZE_TIMEOUT_SEC, TimeUnit.SECONDS)
                } catch (ie: InterruptedException) {
                    cancelOnAnalyzerThread(waitMs = 3_000L)
                    Thread.currentThread().interrupt()
                    throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "$label 已中断。"))
                }
                // Intentional early-stop once all target frames / samples are captured: cancel cleanly
                // on the analyzer looper and return success without decoding the remainder of the video.
                if (earlyStopSignal?.get() == true && !isCancelledNow()) {
                    cancelOnAnalyzerThread(waitMs = 3_000L)
                    return
                }
                if (!completed) {
                    cancelOnAnalyzerThread(waitMs = 3_000L)
                    throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "$label 超时（>${ANALYZE_TIMEOUT_SEC}s）。"))
                }
                if (isCancelledNow()) {
                    cancelOnAnalyzerThread(waitMs = 3_000L)
                    throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "$label 已取消。"))
                }
                failureRef.get()?.let { err ->
                    throw DeviceActionException(
                        DeviceDenial(DeviceDenial.ERROR, "$label 失败：${err.message ?: err::class.java.simpleName}"),
                    )
                }
            } finally {
                onEarlyStopAction?.invoke(null)
                onCancelAction?.invoke(null)
                pollRef.getAndSet(null)?.let { r -> analyzerHandler.post { analyzerHandler.removeCallbacks(r) } }
                runCatching { if (dummyFile.exists()) dummyFile.delete() }
            }
        }

        if (videoPass) {
            MediaExecutionScheduler.withVideoDecodeSlot(appContext) {
                MediaExecutionScheduler.withAnalyzerLooper { slot -> executeOnLooper(slot) }
            }
        } else {
            MediaExecutionScheduler.withAnalyzerLooper { slot -> executeOnLooper(slot) }
        }
    }

    // --------------------------------------------------- Contact Sheet ----

    /**
     * Extracts [columns] × [rows] evenly spaced (or caller-specified) GPU-decoded frames via official
     * Media3 `FrameExtractor` and stitches them into a single crisp timestamped contact sheet image.
     * Streams 1 decoded frame at a time so even an 8×8 contact sheet uses O(1) transient RAM.
     */
    fun generateContactSheet(
        context: Context,
        source: String,
        columns: Int = 4,
        rows: Int = 4,
        tileWidth: Int = 320,
        startMs: Long = 0L,
        endMs: Long = -1L,
        timestampsMs: List<Long> = emptyList(),
        showTimestamps: Boolean = true,
        exact: Boolean = false,
        format: String = "jpg",
        quality: Int = 86,
        outputPath: String? = null,
        frameCount: Int = 0,
    ): JSONObject {
        val appContext = context.applicationContext
        val uri = MediaPathResolver.resolveInputUri(appContext, source)
        val probe = probeVideoTrack(appContext, uri)
        if (!probe.hasVideo) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "该媒体文件不包含视频轨，无法生成关键帧缩略图网格。"))
        }
        val durationMs = probe.durationMs
        val srcW = probe.width
        val srcH = probe.height
        val safeCols = columns.coerceIn(1, 8)
        val safeRows = rows.coerceIn(1, 8)
        val requestedTileW = roundToEven(tileWidth.coerceIn(120, 640))
        val aspect = if (srcW > 0 && srcH > 0) srcW.toFloat() / srcH.toFloat() else 16f / 9f
        val rawTileH = (requestedTileW / aspect).roundToInt()
        val (safeTileW, safeTileH) = when {
            rawTileH > 640 -> {
                val h = 640
                val w = roundToEven((h * aspect).roundToInt().coerceIn(80, 640))
                w to h
            }
            rawTileH < 80 -> {
                val h = 80
                val w = roundToEven((h * aspect).roundToInt().coerceIn(80, 640))
                w to h
            }
            else -> requestedTileW to roundToEven(rawTileH)
        }

        val effectiveStart = startMs.coerceAtLeast(0L)
        val effectiveEnd = if (endMs > effectiveStart) endMs else durationMs.coerceAtLeast(effectiveStart + 100L)

        val targetTimes = if (timestampsMs.isNotEmpty()) {
            timestampsMs.take(safeCols * safeRows)
        } else {
            val count = if (frameCount > 0) frameCount.coerceIn(1, 64) else (safeCols * safeRows)
            val span = (effectiveEnd - effectiveStart).coerceAtLeast(0L)
            if (count <= 1 || span <= 0L) {
                listOf(effectiveStart)
            } else {
                // Center-sample inside each equal segment to avoid pure black fade-in/out endpoints
                List(count) { i ->
                    effectiveStart + ((span * (i * 2L + 1L)) / (count * 2L))
                }
            }
        }

        val actualRows = ceil(targetTimes.size.toDouble() / safeCols.toDouble()).toInt().coerceAtLeast(1)
        val (ext, compressFmt, q) = resolveImageFormat(format, quality)
        val outFile = MediaPathResolver.resolveOutputFile(
            appContext,
            outputPath,
            "contact_sheet_${UUID.randomUUID().toString().take(8)}.$ext",
        )

        val gapPx = 6
        val sheetW = safeCols * safeTileW + (safeCols + 1) * gapPx
        val sheetH = actualRows * safeTileH + (actualRows + 1) * gapPx
        val sheet = Bitmap.createBitmap(sheetW, sheetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        canvas.drawColor(Color.rgb(16, 17, 20))

        val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        // Compact micro-badge so timestamps never obscure subjects during preview;
        // set showTimestamps=false for completely clean delivery sheets.
        val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 10, 11, 14) }
        val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(235, 255, 255, 255)
            textSize = (safeTileH * 0.068f).coerceIn(10f, 14f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }

        val warnings = ArrayList<String>()
        val clampedTimes = targetTimes.map { rawMs ->
            when {
                rawMs < 0L -> {
                    warnings.add("timestampsMs 包含负数 ${rawMs}ms，已钳制为 0ms。")
                    0L
                }
                durationMs > 0L && rawMs > durationMs -> {
                    warnings.add("请求时间戳 ${rawMs}ms 超出视频时长 ${durationMs}ms，已钳制到视频末尾。")
                    (durationMs - 1L).coerceAtLeast(0L)
                }
                else -> rawMs
            }
        }

        val tilesJson = JSONArray()
        try {
            val decodedCount = forEachDecodedFrame(
                appContext = appContext,
                uri = uri,
                timestampsMs = clampedTimes,
                dstW = safeTileW,
                dstH = safeTileH,
                exact = exact,
                probe = probe,
            ) { idx, actualMs, bmp ->
                val col = idx % safeCols
                val row = idx / safeCols
                val left = gapPx + col * (safeTileW + gapPx)
                val top = gapPx + row * (safeTileH + gapPx)
                val dstRect = RectF(left.toFloat(), top.toFloat(), (left + safeTileW).toFloat(), (top + safeTileH).toFloat())
                canvas.drawBitmap(bmp, null, dstRect, tilePaint)

                if (showTimestamps) {
                    val labelText = formatShortClock(actualMs)
                    val tw = badgeTextPaint.measureText(labelText)
                    val fm = badgeTextPaint.fontMetrics
                    val padX = 5f
                    val padY = 2.5f
                    val bx = left + 5f
                    val by = top + 5f
                    val bw = tw + padX * 2f
                    val bh = (fm.descent - fm.ascent) + padY * 2f
                    canvas.drawRoundRect(RectF(bx, by, bx + bw, by + bh), 4f, 4f, badgeBgPaint)
                    canvas.drawText(labelText, bx + padX, by + padY - fm.ascent, badgeTextPaint)
                }
                tilesJson.put(
                    JSONObject()
                        .put("index", idx)
                        .put("requestedMs", clampedTimes.getOrNull(idx) ?: actualMs)
                        .put("timestampMs", actualMs)
                        .put("col", col)
                        .put("row", row),
                )
            }
            if (decodedCount <= 0) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "未能从该视频中解码出任何有效画面帧。"))
            }
            if (decodedCount < clampedTimes.size) {
                warnings.add("请求生成 ${clampedTimes.size} 格，成功解码 $decodedCount 格。")
            }

            BufferedOutputStream(FileOutputStream(outFile), COPY_BUFFER_BYTES).use { stream ->
                sheet.compress(compressFmt, q, stream)
            }
        } catch (err: Throwable) {
            runCatching { if (outFile.exists()) outFile.delete() }
            throw err
        } finally {
            runCatching { if (!sheet.isRecycled) sheet.recycle() }
        }

        return JSONObject().apply {
            put("source", source)
            put("path", MediaPathResolver.toGuestPath(appContext, outFile))
            put("hostPath", outFile.absolutePath)
            put("bytes", outFile.length())
            put("width", sheetW)
            put("height", sheetH)
            put("columns", safeCols)
            put("rows", actualRows)
            put("frameCount", tilesJson.length())
            put("requestedFrameCount", clampedTimes.size)
            put("showTimestamps", showTimestamps)
            put("durationMs", durationMs)
            put("tiles", tilesJson)
            if (warnings.isNotEmpty()) put("warnings", JSONArray(warnings.distinct()))
        }
    }

    private data class DecodedBatchTile(
        val tileIndex: Int,
        val bitmap: Bitmap,
        val badgeText: String?,
    )

    private data class BatchSourceResult(
        val displayIndex: Int,
        val label: String,
        val rawSource: String,
        val canonicalPath: String?,
        val isImage: Boolean,
        val durationMs: Long,
        val mediaW: Int,
        val mediaH: Int,
        val firstTileIdx: Int,
        val firstCol: Int,
        val firstRow: Int,
        val tiles: List<DecodedBatchTile>,
        val sampledTimestamps: List<Long>,
        val error: String?,
    )

    /**
     * Builds a numbered hardware-accelerated contact sheet across multiple videos/images (`1..64`),
     * decoding tiles in bounded 4-way parallel waves on [MediaExecutionScheduler.lightPool].
     *
     * Fast path for `content://` + `framesPerSource == 1` reads Android's pre-cached hardware
     * `ContentResolver.loadThumbnail` + `MediaStore` metadata without spinning up a video decoder.
     * Each decoded tile is recycled immediately after drawing so peak RAM stays <= 4 tiles + 1 sheet.
     */
    fun generateBatchContactSheet(
        context: Context,
        sources: List<String>,
        framesPerSource: Int = 1,
        columns: Int = 0,
        tileWidth: Int = 240,
        showTimestamps: Boolean = true,
        format: String = "jpg",
        quality: Int = 86,
        outputPath: String? = null,
    ): JSONObject {
        val cleaned = sources.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "contact_sheet(sources) 至少需要 1 个有效路径或 URI。"))
        }
        val appContext = context.applicationContext
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        val safeFps = framesPerSource.coerceIn(1, 4)
        val maxSources = (MAX_BATCH_TILES / safeFps).coerceAtLeast(1)
        val effectiveSources = cleaned.take(maxSources)

        val safeCols = computeBatchGridColumns(
            sourceCount = effectiveSources.size,
            framesPerSource = safeFps,
            explicitColumns = columns,
        )
        val totalTiles = effectiveSources.size * safeFps
        val actualRows = ceil(totalTiles.toDouble() / safeCols.toDouble()).toInt().coerceAtLeast(1)

        val gapPx = 6
        val maxDimPx = 3200
        val maxAllowedTileW = ((maxDimPx - (safeCols + 1) * gapPx) / safeCols).coerceAtLeast(96)
        val maxAllowedTileH = ((maxDimPx - (actualRows + 1) * gapPx) / actualRows).coerceAtLeast(96)
        val safeTileSize = roundToEven(tileWidth.coerceIn(120, 640).coerceAtMost(min(maxAllowedTileW, maxAllowedTileH)))

        val (ext, compressFmt, q) = resolveImageFormat(format, quality)
        val outFile = MediaPathResolver.resolveOutputFile(
            appContext,
            outputPath,
            "batch_contact_sheet_${UUID.randomUUID().toString().take(8)}.$ext",
        )

        val sheetW = safeCols * safeTileSize + (safeCols + 1) * gapPx
        val sheetH = actualRows * safeTileSize + (actualRows + 1) * gapPx
        val sheet = Bitmap.createBitmap(sheetW, sheetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        canvas.drawColor(Color.rgb(16, 17, 20))

        val tileBgPaint = Paint().apply { color = Color.rgb(24, 26, 32) }
        val errorBgPaint = Paint().apply { color = Color.rgb(43, 20, 24) }
        val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(155, 10, 11, 14) }
        val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(235, 255, 255, 255)
            textSize = (safeTileSize * 0.068f).coerceIn(10f, 15f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }

        fun decodeOneSource(srcIdx: Int, rawSource: String, cancelSignal: CancellationSignal): BatchSourceResult {
            val displayIndex = srcIdx + 1
            val label = String.format(Locale.US, "#%02d", displayIndex)
            val firstTileIdx = srcIdx * safeFps
            val firstCol = firstTileIdx % safeCols
            val firstRow = firstTileIdx / safeCols

            val resolved = runCatching { MediaPathResolver.resolveInputUri(appContext, rawSource) }
            if (resolved.isFailure) {
                return BatchSourceResult(
                    displayIndex = displayIndex,
                    label = label,
                    rawSource = rawSource,
                    canonicalPath = null,
                    isImage = false,
                    durationMs = 0L,
                    mediaW = 0,
                    mediaH = 0,
                    firstTileIdx = firstTileIdx,
                    firstCol = firstCol,
                    firstRow = firstRow,
                    tiles = emptyList(),
                    sampledTimestamps = emptyList(),
                    error = resolved.exceptionOrNull()?.message ?: "无法解析媒体路径",
                )
            }

            val uri = resolved.getOrThrow()
            val filePath = uri.path?.takeIf { uri.scheme == "file" && it.isNotBlank() }
            val canonicalPath = if (filePath != null) {
                MediaPathResolver.toGuestPath(appContext, File(filePath))
            } else {
                uri.toString()
            }
            val mime = runCatching { appContext.contentResolver.getType(uri) }.getOrNull()
            val isImage = isLikelyImageSource(rawSource, mime)

            var durationMs = 0L
            var mediaW = 0
            var mediaH = 0
            val tiles = ArrayList<DecodedBatchTile>(safeFps)
            val sampledTimestamps = ArrayList<Long>(safeFps)
            var sourceError: String? = null

            if (isImage) {
                val bmp = runCatching { loadImageTileBitmap(appContext, rawSource, uri, safeTileSize, cancelSignal) }.getOrNull()
                if (bmp != null) {
                    mediaW = bmp.width
                    mediaH = bmp.height
                    tiles.add(DecodedBatchTile(firstTileIdx, bmp, if (showTimestamps) label else null))
                } else {
                    sourceError = "无法解码图片缩略图"
                }
            } else {
                if (safeFps == 1 && uri.scheme == "content") {
                    val meta = queryContentVideoMeta(appContext, uri)
                    durationMs = meta.durationMs
                    mediaW = meta.width
                    mediaH = meta.height
                    val cachedThumb = loadSystemContentThumbnail(appContext, uri, safeTileSize, cancelSignal)
                    if (cachedThumb != null) {
                        if (mediaW <= 0) mediaW = cachedThumb.width
                        if (mediaH <= 0) mediaH = cachedThumb.height
                        val badge = if (showTimestamps) formatBatchBadgeLabel(displayIndex, durationMs, isVideo = true) else null
                        tiles.add(DecodedBatchTile(firstTileIdx, cachedThumb, badge))
                    }
                }

                if (tiles.isEmpty()) {
                    val mmr = MediaMetadataRetriever()
                    try {
                        mmr.setDataSource(appContext, uri)
                        durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: durationMs
                        val rawW = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                        val rawH = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                        val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                        if (rawW > 0 && rawH > 0) {
                            mediaW = if (rot % 180 != 0) rawH else rawW
                            mediaH = if (rot % 180 != 0) rawW else rawH
                        }
                        val targetTs = computeBatchSampleTimestamps(durationMs, safeFps)
                        for ((frameOffset, tsMs) in targetTs.withIndex()) {
                            val tileIdx = firstTileIdx + frameOffset
                            var bmp = extractScaledMmrFrame(mmr, tsMs, safeTileSize)
                            if (bmp == null && frameOffset == 0 && uri.scheme == "file" && !uri.path.isNullOrBlank() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                bmp = uri.path?.let { path ->
                                    runCatching {
                                        ThumbnailUtils.createVideoThumbnail(File(path), Size(safeTileSize, safeTileSize), cancelSignal)
                                    }.getOrNull()
                                }
                            }
                            if (bmp != null) {
                                val badgeMs = if (safeFps > 1) tsMs else durationMs
                                val badge = if (showTimestamps) formatBatchBadgeLabel(displayIndex, badgeMs, isVideo = true) else null
                                tiles.add(DecodedBatchTile(tileIdx, bmp, badge))
                                sampledTimestamps.add(tsMs)
                            }
                        }
                        if (tiles.isEmpty()) {
                            sourceError = "未能解码视频缩略帧"
                        }
                    } catch (err: Throwable) {
                        sourceError = err.message ?: err::class.java.simpleName
                    } finally {
                        runCatching { mmr.release() }
                    }
                }
            }

            return BatchSourceResult(
                displayIndex = displayIndex,
                label = label,
                rawSource = rawSource,
                canonicalPath = canonicalPath,
                isImage = isImage,
                durationMs = durationMs,
                mediaW = mediaW,
                mediaH = mediaH,
                firstTileIdx = firstTileIdx,
                firstCol = firstCol,
                firstRow = firstRow,
                tiles = tiles,
                sampledTimestamps = sampledTimestamps,
                error = sourceError,
            )
        }

        val itemsJson = JSONArray()
        var decodedTiles = 0
        var failedSources = 0
        val waveSize = 4

        try {
            var waveStart = 0
            while (waveStart < effectiveSources.size) {
                val waveEnd = min(effectiveSources.size, waveStart + waveSize)
                val waveCount = waveEnd - waveStart
                val waveResults: List<BatchSourceResult> = if (waveCount <= 1) {
                    listOf(decodeOneSource(waveStart, effectiveSources[waveStart], CancellationSignal()))
                } else {
                    val pairs = (waveStart until waveEnd).map { idx ->
                        val rawSrc = effectiveSources[idx]
                        val sig = CancellationSignal()
                        val fut = MediaExecutionScheduler.submitLight(
                            Callable {
                                MediaPathResolver.withRequestCwd(appContext, capturedCwd) {
                                    decodeOneSource(idx, rawSrc, sig)
                                }
                            },
                        )
                        sig to fut
                    }
                    pairs.mapIndexed { offset, (sig, fut) ->
                        val srcIdx = waveStart + offset
                        try {
                            fut.get(FRAME_TIMEOUT_SEC * 2L, TimeUnit.SECONDS)
                        } catch (err: Throwable) {
                            runCatching { sig.cancel() }
                            runCatching { fut.cancel(true) }
                            val firstTileIdx = srcIdx * safeFps
                            BatchSourceResult(
                                displayIndex = srcIdx + 1,
                                label = String.format(Locale.US, "#%02d", srcIdx + 1),
                                rawSource = effectiveSources[srcIdx],
                                canonicalPath = null,
                                isImage = false,
                                durationMs = 0L,
                                mediaW = 0,
                                mediaH = 0,
                                firstTileIdx = firstTileIdx,
                                firstCol = firstTileIdx % safeCols,
                                firstRow = firstTileIdx / safeCols,
                                tiles = emptyList(),
                                sampledTimestamps = emptyList(),
                                error = err.message ?: err::class.java.simpleName,
                            )
                        }
                    }
                }

                for (res in waveResults) {
                    if (res.tiles.isEmpty()) {
                        failedSources++
                        drawBatchPlaceholderTile(
                            canvas = canvas,
                            tileIndex = res.firstTileIdx,
                            safeCols = safeCols,
                            tileSize = safeTileSize,
                            gapPx = gapPx,
                            bgPaint = errorBgPaint,
                            badgeBgPaint = badgeBgPaint,
                            badgeTextPaint = badgeTextPaint,
                            badgeText = "${res.label} ERR",
                        )
                    } else {
                        for (tile in res.tiles) {
                            try {
                                drawBatchBitmapTile(
                                    canvas = canvas,
                                    bmp = tile.bitmap,
                                    tileIndex = tile.tileIndex,
                                    safeCols = safeCols,
                                    tileSize = safeTileSize,
                                    gapPx = gapPx,
                                    tileBgPaint = tileBgPaint,
                                    tilePaint = tilePaint,
                                    badgeBgPaint = badgeBgPaint,
                                    badgeTextPaint = badgeTextPaint,
                                    badgeText = tile.badgeText,
                                )
                                decodedTiles++
                            } finally {
                                runCatching { if (!tile.bitmap.isRecycled) tile.bitmap.recycle() }
                            }
                        }
                    }

                    itemsJson.put(
                        JSONObject().apply {
                            put("index", res.displayIndex)
                            put("label", res.label)
                            put("source", res.rawSource)
                            if (res.canonicalPath != null) put("path", res.canonicalPath)
                            put("kind", if (res.isImage) "image" else "video")
                            if (res.durationMs > 0L) put("durationMs", res.durationMs)
                            if (res.mediaW > 0) put("width", res.mediaW)
                            if (res.mediaH > 0) put("height", res.mediaH)
                            put("col", res.firstCol)
                            put("row", res.firstRow)
                            if (res.sampledTimestamps.isNotEmpty()) put("timestampsMs", JSONArray(res.sampledTimestamps))
                            if (res.error != null) put("error", res.error)
                        },
                    )
                }
                waveStart = waveEnd
            }

            if (decodedTiles <= 0) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "未能从提供的素材中解码出任何有效缩略图。"))
            }

            BufferedOutputStream(FileOutputStream(outFile), COPY_BUFFER_BYTES).use { stream ->
                sheet.compress(compressFmt, q, stream)
            }
        } catch (err: Throwable) {
            runCatching { if (outFile.exists()) outFile.delete() }
            throw err
        } finally {
            runCatching { if (!sheet.isRecycled) sheet.recycle() }
        }

        return JSONObject().apply {
            put("mode", "batch")
            put("path", MediaPathResolver.toGuestPath(appContext, outFile))
            put("hostPath", outFile.absolutePath)
            put("bytes", outFile.length())
            put("width", sheetW)
            put("height", sheetH)
            put("columns", safeCols)
            put("rows", actualRows)
            put("framesPerSource", safeFps)
            put("sourceCount", effectiveSources.size)
            put("tileCount", decodedTiles)
            put("count", effectiveSources.size)
            put("decodedCount", decodedTiles)
            put("decodedSourceCount", effectiveSources.size - failedSources)
            put("failedCount", failedSources)
            if (cleaned.size > effectiveSources.size) {
                put("truncatedFrom", cleaned.size)
            }
            put("items", itemsJson)
        }
    }

    internal fun computeBatchGridColumns(
        sourceCount: Int,
        framesPerSource: Int = 1,
        explicitColumns: Int = 0,
    ): Int {
        if (explicitColumns > 0) return explicitColumns.coerceIn(1, 8)
        if (framesPerSource > 1) return framesPerSource.coerceIn(1, 8)
        return when {
            sourceCount <= 1 -> 1
            sourceCount <= 4 -> sourceCount
            sourceCount <= 9 -> 3
            sourceCount <= 16 -> 4
            sourceCount <= 25 -> 5
            sourceCount <= 36 -> 6
            sourceCount <= 49 -> 7
            else -> 8
        }
    }

    internal fun computeBatchSampleTimestamps(durationMs: Long, framesPerSource: Int): List<Long> {
        val count = framesPerSource.coerceIn(1, 4)
        val safeDur = durationMs.coerceAtLeast(0L)
        if (safeDur <= 0L) return List(count) { 0L }
        if (count == 1) {
            // 25% mark avoids black fade-in at 0ms while staying fast on keyframe seek
            return listOf((safeDur / 4L).coerceAtMost((safeDur - 100L).coerceAtLeast(0L)))
        }
        return List(count) { i ->
            (safeDur * (i * 2L + 1L)) / (count * 2L)
        }
    }

    internal fun formatBatchBadgeLabel(index: Int, durationOrTimeMs: Long, isVideo: Boolean): String {
        val prefix = String.format(Locale.US, "#%02d", index.coerceAtLeast(1))
        if (!isVideo || durationOrTimeMs <= 0L) return prefix
        val totalSec = (durationOrTimeMs + 500L) / 1000L
        val min = totalSec / 60L
        val sec = totalSec % 60L
        return String.format(Locale.US, "%s %d:%02d", prefix, min, sec)
    }

    internal fun isLikelyImageSource(rawSource: String, mimeType: String?): Boolean {
        if (!mimeType.isNullOrBlank()) {
            if (mimeType.startsWith("image/", ignoreCase = true)) return true
            if (mimeType.startsWith("video/", ignoreCase = true)) return false
        }
        val clean = rawSource.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        val ext = clean.substringAfterLast('.', "")
        return ext in IMAGE_EXTENSIONS
    }

    private fun loadSystemContentThumbnail(
        appContext: Context,
        uri: Uri,
        tileSize: Int,
        cancelSignal: CancellationSignal? = null,
    ): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return runCatching {
            appContext.contentResolver.loadThumbnail(uri, Size(tileSize, tileSize), cancelSignal)
        }.getOrNull()
    }

    private fun loadImageTileBitmap(
        appContext: Context,
        rawSource: String,
        uri: Uri,
        tileSize: Int,
        cancelSignal: CancellationSignal? = null,
    ): Bitmap? {
        if (uri.scheme == "content") {
            loadSystemContentThumbnail(appContext, uri, tileSize, cancelSignal)?.let { return it }
        }
        return MediaPathResolver.decodeBitmap(appContext, rawSource, maxSide = tileSize, allowHardware = false)
    }

    private fun queryContentVideoMeta(appContext: Context, uri: Uri): VideoTrackProbe {
        val durationCol = MediaStore.Video.Media.DURATION
        val projection = arrayOf(
            durationCol,
            MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT,
        )
        return runCatching {
            appContext.contentResolver.query(uri, projection, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val dur = c.getColumnIndex(durationCol).let { if (it >= 0 && !c.isNull(it)) c.getLong(it) else 0L }
                    val w = c.getColumnIndex(MediaStore.MediaColumns.WIDTH).let { if (it >= 0 && !c.isNull(it)) c.getInt(it) else 0 }
                    val h = c.getColumnIndex(MediaStore.MediaColumns.HEIGHT).let { if (it >= 0 && !c.isNull(it)) c.getInt(it) else 0 }
                    VideoTrackProbe(hasVideo = true, durationMs = dur, width = w, height = h)
                } else {
                    VideoTrackProbe(hasVideo = true, durationMs = 0L, width = 0, height = 0)
                }
            } ?: VideoTrackProbe(hasVideo = true, durationMs = 0L, width = 0, height = 0)
        }.getOrDefault(VideoTrackProbe(hasVideo = true, durationMs = 0L, width = 0, height = 0))
    }

    private fun extractScaledMmrFrame(mmr: MediaMetadataRetriever, tsMs: Long, tileSize: Int): Bitmap? {
        val us = tsMs.coerceAtLeast(0L) * 1000L
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            mmr.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, tileSize, tileSize)
        } else {
            mmr.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        }
    }

    private fun drawBatchBitmapTile(
        canvas: Canvas,
        bmp: Bitmap,
        tileIndex: Int,
        safeCols: Int,
        tileSize: Int,
        gapPx: Int,
        tileBgPaint: Paint,
        tilePaint: Paint,
        badgeBgPaint: Paint,
        badgeTextPaint: Paint,
        badgeText: String?,
    ) {
        val col = tileIndex % safeCols
        val row = tileIndex / safeCols
        val left = (gapPx + col * (tileSize + gapPx)).toFloat()
        val top = (gapPx + row * (tileSize + gapPx)).toFloat()
        val cellRect = RectF(left, top, left + tileSize, top + tileSize)
        canvas.drawRect(cellRect, tileBgPaint)

        // Guard against OEMs returning Bitmap.Config.HARDWARE from loadThumbnail/ThumbnailUtils,
        // which would throw IllegalArgumentException on a software Canvas.
        val swBmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bmp.config == Bitmap.Config.HARDWARE) {
            bmp.copy(Bitmap.Config.ARGB_8888, false) ?: bmp
        } else {
            bmp
        }
        try {
            // FIT_CENTER preserves full frame & shows portrait vs landscape orientation clearly
            val bw = swBmp.width.coerceAtLeast(1).toFloat()
            val bh = swBmp.height.coerceAtLeast(1).toFloat()
            val scale = min(tileSize / bw, tileSize / bh)
            val dw = bw * scale
            val dh = bh * scale
            val dx = left + (tileSize - dw) * 0.5f
            val dy = top + (tileSize - dh) * 0.5f
            canvas.drawBitmap(swBmp, null, RectF(dx, dy, dx + dw, dy + dh), tilePaint)
        } finally {
            if (swBmp !== bmp) runCatching { if (!swBmp.isRecycled) swBmp.recycle() }
        }

        if (!badgeText.isNullOrBlank()) {
            drawCornerBadge(canvas, left, top, tileSize, badgeText, badgeBgPaint, badgeTextPaint)
        }
    }

    private fun drawBatchPlaceholderTile(
        canvas: Canvas,
        tileIndex: Int,
        safeCols: Int,
        tileSize: Int,
        gapPx: Int,
        bgPaint: Paint,
        badgeBgPaint: Paint,
        badgeTextPaint: Paint,
        badgeText: String,
    ) {
        val col = tileIndex % safeCols
        val row = tileIndex / safeCols
        val left = (gapPx + col * (tileSize + gapPx)).toFloat()
        val top = (gapPx + row * (tileSize + gapPx)).toFloat()
        canvas.drawRect(RectF(left, top, left + tileSize, top + tileSize), bgPaint)
        drawCornerBadge(canvas, left, top, tileSize, badgeText, badgeBgPaint, badgeTextPaint)
    }

    private fun drawCornerBadge(
        canvas: Canvas,
        tileLeft: Float,
        tileTop: Float,
        tileSize: Int,
        text: String,
        bgPaint: Paint,
        textPaint: Paint,
    ) {
        val tw = textPaint.measureText(text)
        val fm = textPaint.fontMetrics
        val th = fm.descent - fm.ascent
        val padH = 6f
        val padV = 3f
        val bx = tileLeft + 6f
        val by = tileTop + tileSize - th - padV * 2f - 6f
        val pill = RectF(bx, by, bx + tw + padH * 2f, by + th + padV * 2f)
        canvas.drawRoundRect(pill, 5f, 5f, bgPaint)
        canvas.drawText(text, bx + padH, by + padV - fm.ascent, textPaint)
    }

    // ------------------------------------------------- Scene Cut Detection ----

    /**
     * Detects automatic shot boundaries using single-pass hardware Media3
     * `ExperimentalAnalyzerModeFactory` + official `FrameDropEffect` + `ByteBufferGlEffect`
     * + 3D HSV color histogram Bhattacharyya distance + flash-frame rejection.
     *
     * When [generateSheet] is true, compact JPEG thumbnails (~4-6 KB each) are captured during
     * the SAME single hardware decode pass and stitched directly into the midpoint contact sheet
     * with ZERO second-pass decoding.
     */
    fun detectSceneCuts(
        context: Context,
        source: String,
        sampleIntervalMs: Long = 0L,
        threshold: Double = 0.36,
        minShotDurationMs: Long = 800L,
        maxSamples: Int = 180,
        generateSheet: Boolean = false,
        showTimestamps: Boolean = true,
        exact: Boolean? = null,
        columns: Int = 0,
        tileWidth: Int = 320,
        format: String = "jpg",
        quality: Int = 86,
        outputPath: String? = null,
        maxReturnedShots: Int = DEFAULT_MAX_RETURNED_SHOTS,
    ): JSONObject {
        val appContext = context.applicationContext
        val uri = MediaPathResolver.resolveInputUri(appContext, source)

        val fingerprint = MediaExecutionScheduler.computeSourceFingerprint(appContext, uri)
        val cacheKey = if (fingerprint != null && !generateSheet) {
            "cuts|$fingerprint|$sampleIntervalMs|$threshold|$minShotDurationMs|$maxSamples|$exact|$maxReturnedShots"
        } else {
            null
        }
        if (cacheKey != null) {
            MediaExecutionScheduler.getCachedSceneCuts(cacheKey)?.let { cached ->
                cached.put("source", source)
                cached.put("cacheHit", true)
                return cached
            }
        }

        fun runDetection(): JSONObject {
            val probe = probeVideoTrack(appContext, uri)
            if (!probe.hasVideo || probe.durationMs <= 0L) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "无法获取有效视频轨或时长，无法执行分镜切点检测。"))
            }
            val durationMs = probe.durationMs
            val srcW = probe.width
            val srcH = probe.height

            val cap = maxSamples.coerceIn(12, 360)
            val stepMs = if (sampleIntervalMs > 0L) {
                sampleIntervalMs.coerceIn(100L, 10_000L)
            } else {
                // Auto-choose ~333ms..2000ms step so we inspect the whole video smoothly within `cap` frames
                max(333L, durationMs / cap)
            }

            val sampleTimes = ArrayList<Long>()
            var t = 0L
            while (t < durationMs && sampleTimes.size < cap) {
                sampleTimes.add(t)
                t += stepMs
            }
            val samplingTruncated = t < durationMs && sampleTimes.size >= cap
            if (sampleTimes.isEmpty()) sampleTimes.add(0L)

            val aspect = if (srcW > 0 && srcH > 0) srcW.toFloat() / srcH.toFloat() else 16f / 9f
            val histDstW = 160
            val histDstH = roundToEven((histDstW / aspect).roundToInt().coerceIn(64, 160))
            // When generating a shot contact sheet in the SAME single pass, decode directly at tileWidth (<=320px).
            val passDstW = if (generateSheet) roundToEven(tileWidth.coerceIn(160, 320)) else histDstW
            val passDstH = if (generateSheet) {
                roundToEven((passDstW / aspect).roundToInt().coerceIn(80, 320))
            } else {
                histDstH
            }

            val timestamps = ArrayList<Long>(sampleTimes.size)
            val histograms = ArrayList<DoubleArray>(sampleTimes.size)
            val lumas = ArrayList<Double>(sampleTimes.size)
            val capturedJpegs = if (generateSheet) ArrayList<ByteArray?>(sampleTimes.size) else null
            var pixelScratch = IntArray(histDstW * histDstH)

            fun runSinglePassGpuAnalyzer(): Int {
                timestamps.clear()
                histograms.clear()
                lumas.clear()
                capturedJpegs?.clear()
                val stepUs = stepMs * 1000L
                val earlyStopSignal = AtomicBoolean(false)
                val earlyStopRef = AtomicReference<(() -> Unit)?>(null)
                val processor = object : ByteBufferGlEffect.Processor<Unit> {
                    private var fullRect = GlRect(1, 1)
                    private var lastSampledUs = Long.MIN_VALUE

                    override fun configure(inputWidth: Int, inputHeight: Int): Media3Size {
                        fullRect = GlRect(inputWidth, inputHeight)
                        val inAspect = if (inputWidth > 0 && inputHeight > 0) inputWidth.toFloat() / inputHeight.toFloat() else aspect
                        val outW = passDstW
                        val outH = roundToEven((outW / inAspect).roundToInt().coerceIn(64, if (generateSheet) 320 else 160))
                        return Media3Size(outW, outH)
                    }

                    override fun getScaledRegion(presentationTimeUs: Long): GlRect = fullRect

                    override fun processImage(image: ByteBufferGlEffect.Image, presentationTimeUs: Long): ListenableFuture<Unit> {
                        if (timestamps.size >= cap) return Futures.immediateFuture(Unit)
                        if (lastSampledUs != Long.MIN_VALUE && (presentationTimeUs - lastSampledUs) < (stepUs - 2_000L)) {
                            return Futures.immediateFuture(Unit)
                        }
                        lastSampledUs = presentationTimeUs
                        val pxCount = image.width * image.height
                        if (pxCount <= 0) return Futures.immediateFuture(Unit)
                        val (hist, luma) = AudioDspMath.computeHsvHistogramRgba(image.pixelBuffer, pxCount)
                        timestamps.add((presentationTimeUs / 1000L).coerceAtLeast(0L))
                        histograms.add(hist)
                        lumas.add(luma)
                        if (capturedJpegs != null) {
                            val jpegBytes = runCatching {
                                val bmp = image.copyToBitmap()
                                try {
                                    ByteArrayOutputStream(8192).use { bos ->
                                        bmp.compress(Bitmap.CompressFormat.JPEG, 80, bos)
                                        bos.toByteArray()
                                    }
                                } finally {
                                    runCatching { if (!bmp.isRecycled) bmp.recycle() }
                                }
                            }.getOrNull()
                            capturedJpegs.add(jpegBytes)
                        }
                        if (timestamps.size >= cap && earlyStopSignal.compareAndSet(false, true)) {
                            earlyStopRef.get()?.invoke()
                        }
                        return Futures.immediateFuture(Unit)
                    }

                    override fun finishProcessingAndBlend(outputFrame: GlTextureInfo, presentationTimeUs: Long, result: Unit) = Unit

                    override fun release() = Unit
                }

                val itemBuilder = MediaItem.Builder().setUri(uri)
                if (samplingTruncated) {
                    val clipEndMs = min(durationMs, cap.toLong() * stepMs + stepMs)
                    if (clipEndMs in 100L until durationMs) {
                        itemBuilder.setClippingConfiguration(
                            MediaItem.ClippingConfiguration.Builder()
                                .setEndPositionMs(clipEndMs)
                                .build(),
                        )
                    }
                }
                // Prepend official Media3 FrameDropEffect BEFORE ByteBufferGlEffect so 95%+ of
                // decoded GPU frames are dropped with zero FBO downscale or CPU readback!
                val targetFps = (1000f / stepMs.coerceAtLeast(33L).toFloat()).coerceIn(0.25f, 30f)
                val videoEffects: List<Effect> = listOf(
                    FrameDropEffect.createDefaultFrameDropEffect(targetFps),
                    ByteBufferGlEffect(processor),
                )
                val edited = EditedMediaItem.Builder(itemBuilder.build())
                    .setRemoveAudio(true)
                    .setEffects(Effects(emptyList(), videoEffects))
                    .build()
                val comp = Composition.Builder(listOf(EditedMediaItemSequence.Builder(edited).build()))
                    .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
                    .build()

                runAnalyzerComposition(
                    appContext = appContext,
                    composition = comp,
                    label = "分镜切点 GPU 扫描",
                    videoPass = true,
                    earlyStopSignal = earlyStopSignal,
                    onEarlyStopAction = { earlyStopRef.set(it) },
                )
                return timestamps.size
            }

            fun runSamplingPass(timesToSample: List<Long>, useExact: Boolean): Int {
                timestamps.clear()
                histograms.clear()
                lumas.clear()
                capturedJpegs?.clear()
                return forEachDecodedFrame(
                    appContext = appContext,
                    uri = uri,
                    timestampsMs = timesToSample,
                    dstW = passDstW,
                    dstH = passDstH,
                    exact = useExact,
                    probe = probe,
                ) { _, actualMs, bmp ->
                    val need = bmp.width * bmp.height
                    if (pixelScratch.size != need) pixelScratch = IntArray(need)
                    bmp.getPixels(pixelScratch, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                    val (hist, luma) = AudioDspMath.computeHsvHistogram(pixelScratch)
                    timestamps.add(actualMs)
                    histograms.add(hist)
                    lumas.add(luma)
                    if (capturedJpegs != null) {
                        val jpegBytes = runCatching {
                            ByteArrayOutputStream(8192).use { bos ->
                                bmp.compress(Bitmap.CompressFormat.JPEG, 80, bos)
                                bos.toByteArray()
                            }
                        }.getOrNull()
                        capturedJpegs.add(jpegBytes)
                    }
                }
            }

            val preferSinglePassGpu = when (exact) {
                true -> true
                false -> false
                null -> shouldUseSinglePassForVideoDuration(durationMs)
            }
            var usedExact = preferSinglePassGpu
            var decodedCount = 0

            if (preferSinglePassGpu) {
                decodedCount = runCatching { runSinglePassGpuAnalyzer() }.getOrDefault(0)
                if (decodedCount > 0) {
                    usedExact = true
                }
            }

            if (decodedCount <= 0) {
                val initialExact = exact ?: false
                usedExact = initialExact
                decodedCount = runSamplingPass(sampleTimes, initialExact)
            }

            if (decodedCount <= 0) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "未能从该视频解码出有效画面帧，无法检测分镜切点。"))
            }

            val shots = AudioDspMath.detectSceneShots(
                timestampsMs = timestamps,
                histograms = histograms,
                meanLumas = lumas,
                totalDurationMs = durationMs,
                threshold = threshold.coerceIn(0.10, 0.90),
                minShotDurationMs = minShotDurationMs.coerceIn(200L, 10_000L),
            )

            val shotCap = maxReturnedShots.coerceIn(10, 240)
            val shotsTruncated = shots.size > shotCap
            val cutsMs = JSONArray()
            val shotsJson = JSONArray()
            for (shot in shots) {
                if (shot.index > 0) cutsMs.put(shot.startMs)
                if (shotsJson.length() < shotCap) {
                    shotsJson.put(
                        JSONObject()
                            .put("index", shot.index)
                            .put("startMs", shot.startMs)
                            .put("endMs", shot.endMs)
                            .put("durationMs", shot.durationMs)
                            .put("score", shot.score),
                    )
                }
            }

            val result = JSONObject().apply {
                put("source", source)
                put("durationMs", durationMs)
                put("sampledFrames", timestamps.size)
                put("uniqueSampledFrames", timestamps.distinct().size)
                put("requestedSamples", sampleTimes.size)
                put("sampleIntervalMs", stepMs)
                put("truncated", samplingTruncated)
                put("exact", usedExact)
                put("threshold", threshold)
                put("totalShots", shots.size)
                if (shotsTruncated) put("shotsTruncated", true)
                put("cutCount", cutsMs.length())
                put("cutsMs", cutsMs)
                put("shots", shotsJson)
            }

            if (generateSheet && shots.isNotEmpty()) {
                val midpoints = shots.take(25).map { s -> (s.startMs + s.endMs) / 2L }
                val cols = if (columns > 0) columns.coerceIn(1, 8) else min(4, midpoints.size).coerceAtLeast(1)
                val sheetJson = if (capturedJpegs != null && capturedJpegs.any { it != null }) {
                    stitchCapturedJpegsSheet(
                        appContext = appContext,
                        source = source,
                        durationMs = durationMs,
                        aspect = aspect,
                        sampleTimestamps = timestamps,
                        capturedJpegs = capturedJpegs,
                        targetMidpoints = midpoints,
                        columns = cols,
                        tileWidth = tileWidth,
                        showTimestamps = showTimestamps,
                        format = format,
                        quality = quality,
                        outputPath = outputPath,
                    )
                } else {
                    val rows = ceil(midpoints.size.toDouble() / cols.toDouble()).toInt().coerceAtLeast(1)
                    generateContactSheet(
                        context = appContext,
                        source = source,
                        columns = cols,
                        rows = rows,
                        tileWidth = tileWidth,
                        timestampsMs = midpoints,
                        showTimestamps = showTimestamps,
                        exact = false,
                        format = format,
                        quality = quality,
                        outputPath = outputPath,
                    )
                }
                capturedJpegs?.clear()
                result.put("contactSheet", sheetJson)
                result.put("path", sheetJson.optString("path"))
                result.put("hostPath", sheetJson.optString("hostPath"))
            }

            if (cacheKey != null) {
                MediaExecutionScheduler.putCachedSceneCuts(cacheKey, result)
            }
            return result
        }

        return if (cacheKey != null) {
            MediaExecutionScheduler.coalesce(cacheKey) {
                MediaExecutionScheduler.getCachedSceneCuts(cacheKey)?.apply {
                    put("source", source)
                    put("cacheHit", true)
                } ?: runDetection()
            }
        } else {
            runDetection()
        }
    }

    /**
     * Stitches shot midpoint thumbnails directly from in-memory JPEG frames captured during Pass-1
     * (~30ms CPU Canvas stitch, ZERO Pass-2 video decoding).
     */
    private fun stitchCapturedJpegsSheet(
        appContext: Context,
        source: String,
        durationMs: Long,
        aspect: Float,
        sampleTimestamps: List<Long>,
        capturedJpegs: List<ByteArray?>,
        targetMidpoints: List<Long>,
        columns: Int,
        tileWidth: Int,
        showTimestamps: Boolean,
        format: String,
        quality: Int,
        outputPath: String?,
    ): JSONObject {
        val safeCols = columns.coerceIn(1, 8)
        val actualRows = ceil(targetMidpoints.size.toDouble() / safeCols.toDouble()).toInt().coerceAtLeast(1)
        val reqTileW = roundToEven(tileWidth.coerceIn(120, 640))
        val rawTileH = (reqTileW / aspect).roundToInt()
        val (safeTileW, safeTileH) = when {
            rawTileH > 640 -> roundToEven((640 * aspect).roundToInt().coerceIn(80, 640)) to 640
            rawTileH < 80 -> roundToEven((80 * aspect).roundToInt().coerceIn(80, 640)) to 80
            else -> reqTileW to roundToEven(rawTileH)
        }
        val (ext, compressFmt, q) = resolveImageFormat(format, quality)
        val outFile = MediaPathResolver.resolveOutputFile(
            appContext,
            outputPath,
            "scene_cuts_sheet_${UUID.randomUUID().toString().take(8)}.$ext",
        )
        val gapPx = 6
        val sheetW = safeCols * safeTileW + (safeCols + 1) * gapPx
        val sheetH = actualRows * safeTileH + (actualRows + 1) * gapPx
        val sheet = Bitmap.createBitmap(sheetW, sheetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        canvas.drawColor(Color.rgb(16, 17, 20))
        val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 10, 11, 14) }
        val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(235, 255, 255, 255)
            textSize = (safeTileH * 0.068f).coerceIn(10f, 14f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        val tilesJson = JSONArray()
        try {
            for ((idx, targetMs) in targetMidpoints.withIndex()) {
                val nearestIdx = findNearestValidSampleIndex(sampleTimestamps, capturedJpegs, targetMs)
                if (nearestIdx < 0) continue
                val bytes = capturedJpegs[nearestIdx] ?: continue
                val actualMs = sampleTimestamps[nearestIdx]
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
                try {
                    val col = idx % safeCols
                    val row = idx / safeCols
                    val left = gapPx + col * (safeTileW + gapPx)
                    val top = gapPx + row * (safeTileH + gapPx)
                    val dstRect = RectF(left.toFloat(), top.toFloat(), (left + safeTileW).toFloat(), (top + safeTileH).toFloat())
                    canvas.drawBitmap(bmp, null, dstRect, tilePaint)
                    if (showTimestamps) {
                        val labelText = formatShortClock(actualMs)
                        val tw = badgeTextPaint.measureText(labelText)
                        val fm = badgeTextPaint.fontMetrics
                        val padX = 5f
                        val padY = 2.5f
                        val bx = left + 5f
                        val by = top + 5f
                        val bw = tw + padX * 2f
                        val bh = (fm.descent - fm.ascent) + padY * 2f
                        canvas.drawRoundRect(RectF(bx, by, bx + bw, by + bh), 4f, 4f, badgeBgPaint)
                        canvas.drawText(labelText, bx + padX, by + padY - fm.ascent, badgeTextPaint)
                    }
                    tilesJson.put(
                        JSONObject()
                            .put("index", idx)
                            .put("requestedMs", targetMs)
                            .put("timestampMs", actualMs)
                            .put("col", col)
                            .put("row", row),
                    )
                } finally {
                    runCatching { if (!bmp.isRecycled) bmp.recycle() }
                }
            }
            BufferedOutputStream(FileOutputStream(outFile), COPY_BUFFER_BYTES).use { stream ->
                sheet.compress(compressFmt, q, stream)
            }
        } catch (err: Throwable) {
            runCatching { if (outFile.exists()) outFile.delete() }
            throw err
        } finally {
            runCatching { if (!sheet.isRecycled) sheet.recycle() }
        }
        return JSONObject().apply {
            put("source", source)
            put("path", MediaPathResolver.toGuestPath(appContext, outFile))
            put("hostPath", outFile.absolutePath)
            put("bytes", outFile.length())
            put("width", sheetW)
            put("height", sheetH)
            put("columns", safeCols)
            put("rows", actualRows)
            put("frameCount", tilesJson.length())
            put("requestedFrameCount", targetMidpoints.size)
            put("showTimestamps", showTimestamps)
            put("durationMs", durationMs)
            put("singlePass", true)
            put("tiles", tilesJson)
        }
    }

    private fun findNearestValidSampleIndex(
        sampleTimestamps: List<Long>,
        capturedJpegs: List<ByteArray?>,
        targetMs: Long,
    ): Int {
        var bestIdx = -1
        var bestDist = Long.MAX_VALUE
        val limit = min(sampleTimestamps.size, capturedJpegs.size)
        for (i in 0 until limit) {
            if (capturedJpegs[i] == null) continue
            val d = kotlin.math.abs(sampleTimestamps[i] - targetMs)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return bestIdx
    }

    // --------------------------------------------------- Internal Helpers ----

    /**
     * Reads container sync-sample timestamps via official Media3 [MediaExtractorCompat] in <5ms
     * (ZERO frame decoding) to decide whether keyframe-only seeks cover enough distinct buckets
     * or if a long-GOP video should route straight to single-pass hardware sequential decode.
     */
    private fun probeKeyframeCoverage(
        appContext: Context,
        uri: Uri,
        timestampsMs: List<Long>,
    ): KeyframeCoverage {
        val total = timestampsMs.distinct().size
        if (timestampsMs.isEmpty()) return KeyframeCoverage(0, 0, false)
        val extractor = MediaExtractorCompat(appContext)
        return try {
            extractor.setDataSource(uri, 0L)
            var videoTrack = -1
            var codecMime: String? = null
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.trim()?.lowercase(Locale.US).orEmpty()
                if (mime.startsWith("video/")) {
                    videoTrack = i
                    if (!MediaExecutionScheduler.isContainerVideoMime(mime)) {
                        codecMime = mime
                    }
                    break
                }
            }
            if (videoTrack < 0) return KeyframeCoverage(total, total, false)
            extractor.selectTrack(videoTrack)
            val syncTimes = HashSet<Long>(total.coerceAtLeast(1))
            val resolvedSyncMs = LongArray(timestampsMs.size) { -1L }
            for ((idx, tsMs) in timestampsMs.withIndex()) {
                extractor.seekTo(tsMs.coerceAtLeast(0L) * 1000L, MediaExtractorCompat.SEEK_TO_CLOSEST_SYNC)
                val sampleUs = extractor.sampleTime
                if (sampleUs >= 0L) {
                    val syncMs = sampleUs / 1000L
                    resolvedSyncMs[idx] = syncMs
                    syncTimes.add(syncMs)
                }
            }
            val unique = syncTimes.size
            val sparse = if (total >= 2) isSparseGop(unique, total) else false
            KeyframeCoverage(
                uniqueSyncCount = unique,
                totalRequested = total,
                sparseGop = sparse,
                resolvedSyncMsByIndex = resolvedSyncMs,
                videoCodecMime = codecMime,
            )
        } catch (_: Throwable) {
            KeyframeCoverage(total, total, false)
        } finally {
            runCatching { extractor.release() }
        }
    }

    /**
     * 4-route hardware-accelerated frame extraction engine:
     *  - **Route B (Fast HW Keyframe Seek)**: `!exact` with healthy GOP density ->
     *    SDR uses lock-free independent hardware `MediaMetadataRetriever(OPTION_CLOSEST_SYNC)`
     *    (zero singleton lock, true multi-video parallelism); HDR uses FIFO-locked hardware
     *    `FrameExtractor(MediaCodecSelector.DEFAULT, CLOSEST_SYNC)` for accurate BT.709 tone-map.
     *  - **Route C (Single-Pass HW Sequential Decode)**: `exact` (or sparse GOP) with span <= 90s ->
     *    1 hardware `ExperimentalAnalyzerModeFactory` pass + [TargetTimestampsDropGlEffect] +
     *    `ByteBufferGlEffect` (zero flushes, zero singleton contention, 300-600fps HW decode).
     *  - **Route D (FIFO-Locked HW `FrameExtractor`)**: single frame or >90s exact seeks ->
     *    holds [MediaExecutionScheduler.withFrameExtractorLock] for the full video batch,
     *    uses `MediaCodecSelector.DEFAULT` with automatic per-MIME `PREFER_SOFTWARE` fallback
     *    ONLY on OEM codec error, and fast `OPTION_CLOSEST_SYNC` gap-fill on timeout.
     */
    private fun forEachDecodedFrame(
        appContext: Context,
        uri: Uri,
        timestampsMs: List<Long>,
        dstW: Int,
        dstH: Int,
        exact: Boolean,
        probe: VideoTrackProbe? = null,
        onFrame: (index: Int, actualMs: Long, bitmap: Bitmap) -> Unit,
    ): Int {
        if (timestampsMs.isEmpty()) return 0
        val evenW = roundToEven(dstW)
        val evenH = roundToEven(dstH)
        val effectiveProbe = probe ?: probeVideoTrack(appContext, uri)
        val clamped = timestampsMs.map { it.coerceAtLeast(0L) }

        val coverage = if (!exact) {
            probeKeyframeCoverage(appContext, uri, clamped)
        } else {
            KeyframeCoverage(clamped.size, clamped.size, false)
        }
        val needExactDecode = exact || coverage.sparseGop
        val effectiveCodecMime = coverage.videoCodecMime ?: effectiveProbe.mimeType

        // Route B: Fast hardware keyframe seek (SDR lock-free parallel MMR; HDR locked HW FrameExtractor).
        if (!needExactDecode && !effectiveProbe.isHdr) {
            val emitted = extractViaHardwareMmrSync(
                appContext = appContext,
                uri = uri,
                timestampsMs = clamped,
                precomputedSyncMs = coverage.resolvedSyncMsByIndex,
                evenW = evenW,
                evenH = evenH,
                onFrame = onFrame,
            )
            if (emitted > 0) return emitted
        }

        // Route C: Single-pass hardware sequential decode for exact or sparse-GOP short/medium spans (<=90s).
        val minTs = clamped.minOrNull() ?: 0L
        val maxTs = clamped.maxOrNull() ?: 0L
        val spanMs = (maxTs - minTs).coerceAtLeast(0L)
        if (needExactDecode && clamped.size >= 2 && spanMs <= SINGLE_PASS_MAX_SPAN_MS && effectiveProbe.durationMs > 0L) {
            val singlePassEmitted = runCatching {
                extractViaSinglePassGpu(
                    appContext = appContext,
                    uri = uri,
                    timestampsMs = clamped,
                    durationMs = effectiveProbe.durationMs,
                    evenW = evenW,
                    evenH = evenH,
                    onFrame = onFrame,
                )
            }.getOrDefault(0)
            if (singlePassEmitted >= clamped.size || (singlePassEmitted > 0 && singlePassEmitted >= (clamped.size + 1) / 2)) {
                return singlePassEmitted
            }
        }

        // Route D: FIFO-locked hardware Media3 FrameExtractor (DEFAULT -> auto PREFER_SOFTWARE fallback).
        return extractViaLockedFrameExtractor(
            appContext = appContext,
            uri = uri,
            timestampsMs = clamped,
            evenW = evenW,
            evenH = evenH,
            exact = needExactDecode,
            mimeHint = effectiveCodecMime,
            onFrame = onFrame,
        )
    }

    /**
     * Route B (SDR): Independent per-call hardware `MediaMetadataRetriever(OPTION_CLOSEST_SYNC)`.
     * Reuses [precomputedSyncMs] from [probeKeyframeCoverage] so we never open a duplicate
     * `MediaExtractor` or repeat N keyframe seeks.
     */
    private fun extractViaHardwareMmrSync(
        appContext: Context,
        uri: Uri,
        timestampsMs: List<Long>,
        precomputedSyncMs: LongArray?,
        evenW: Int,
        evenH: Int,
        onFrame: (index: Int, actualMs: Long, bitmap: Bitmap) -> Unit,
    ): Int {
        var emitted = 0
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(appContext, uri)
            for ((idx, ts) in timestampsMs.withIndex()) {
                val bmp = runCatching {
                    when {
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                            val params = MediaMetadataRetriever.BitmapParams().apply {
                                preferredConfig = Bitmap.Config.ARGB_8888
                            }
                            mmr.getScaledFrameAtTime(ts * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, evenW, evenH, params)
                        }
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 ->
                            mmr.getScaledFrameAtTime(ts * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, evenW, evenH)
                        else ->
                            mmr.getFrameAtTime(ts * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    }
                }.getOrNull() ?: continue
                try {
                    val pre = if (precomputedSyncMs != null && idx < precomputedSyncMs.size) precomputedSyncMs[idx] else -1L
                    val actualMs = if (pre >= 0L) pre else ts
                    onFrame(idx, actualMs, bmp)
                    emitted++
                } finally {
                    runCatching { if (!bmp.isRecycled) bmp.recycle() }
                }
            }
        } catch (_: Throwable) {
            return emitted
        } finally {
            runCatching { mmr.release() }
        }
        return emitted
    }

    /**
     * Route C: Single-pass sequential hardware decode using Media3 `ExperimentalAnalyzerModeFactory`
     * + [TargetTimestampsDropGlEffect] + `ByteBufferGlEffect`.
     * Decodes at full SoC hardware speed (300-600fps) with zero flushes and GPU->CPU readback ONLY
     * on the matched target frames.
     */
    private fun extractViaSinglePassGpu(
        appContext: Context,
        uri: Uri,
        timestampsMs: List<Long>,
        durationMs: Long,
        evenW: Int,
        evenH: Int,
        onFrame: (index: Int, actualMs: Long, bitmap: Bitmap) -> Unit,
    ): Int {
        // Pair each caller index with its effective target timestamp; clamp tail targets slightly
        // inside durationMs so the last decoded video frame cleanly triggers the match.
        val safeEndClamp = (durationMs - 40L).coerceAtLeast(0L)
        data class TargetSlot(val origIdx: Int, val targetUs: Long)
        val sortedSlots = timestampsMs.mapIndexed { idx, ms ->
            val clampedMs = if (durationMs > 80L) ms.coerceIn(0L, safeEndClamp) else ms.coerceAtLeast(0L)
            TargetSlot(idx, clampedMs * 1000L)
        }.sortedBy { it.targetUs }

        val minTargetMs = (sortedSlots.first().targetUs / 1000L).coerceAtLeast(0L)
        val maxTargetMs = (sortedSlots.last().targetUs / 1000L).coerceAtLeast(minTargetMs)
        val clipStartMs = if (minTargetMs > 3_000L) (minTargetMs - 600L).coerceAtLeast(0L) else 0L
        val clipEndMs = min(durationMs, maxTargetMs + 600L)
        val clipStartUs = clipStartMs * 1000L

        val relativeTargetsUs = LongArray(sortedSlots.size) { i ->
            (sortedSlots[i].targetUs - clipStartUs).coerceAtLeast(0L)
        }
        val capturedByOrigIdx = arrayOfNulls<Pair<Long, Bitmap>>(timestampsMs.size)
        var nextSlot = 0
        val earlyStopSignal = AtomicBoolean(false)
        val earlyStopRef = AtomicReference<(() -> Unit)?>(null)

        val processor = object : ByteBufferGlEffect.Processor<Unit> {
            private var fullRect = GlRect(1, 1)

            override fun configure(inputWidth: Int, inputHeight: Int): Media3Size {
                fullRect = GlRect(inputWidth, inputHeight)
                return Media3Size(evenW, evenH)
            }

            override fun getScaledRegion(presentationTimeUs: Long): GlRect = fullRect

            override fun processImage(image: ByteBufferGlEffect.Image, presentationTimeUs: Long): ListenableFuture<Unit> {
                if (nextSlot >= sortedSlots.size) return Futures.immediateFuture(Unit)
                val absPtsUs = presentationTimeUs + clipStartUs
                val matchStart = nextSlot
                while (nextSlot < sortedSlots.size && absPtsUs + TargetTimestampMatcher.DEFAULT_TOLERANCE_US >= sortedSlots[nextSlot].targetUs) {
                    nextSlot++
                }
                if (nextSlot > matchStart) {
                    val bmp = runCatching { image.copyToBitmap() }.getOrNull()
                    if (bmp != null) {
                        val actualMs = (absPtsUs / 1000L).coerceAtLeast(0L)
                        for (k in matchStart until nextSlot) {
                            val orig = sortedSlots[k].origIdx
                            val copyForSlot = if (k == matchStart) bmp else bmp.copy(Bitmap.Config.ARGB_8888, false)
                            if (copyForSlot != null) {
                                capturedByOrigIdx[orig] = actualMs to copyForSlot
                            }
                        }
                    }
                    if (nextSlot >= sortedSlots.size && earlyStopSignal.compareAndSet(false, true)) {
                        earlyStopRef.get()?.invoke()
                    }
                }
                return Futures.immediateFuture(Unit)
            }

            override fun finishProcessingAndBlend(outputFrame: GlTextureInfo, presentationTimeUs: Long, result: Unit) = Unit

            override fun release() = Unit
        }

        val itemBuilder = MediaItem.Builder().setUri(uri)
        if (clipStartMs > 0L || (clipEndMs in 100L until durationMs)) {
            val clipCfg = MediaItem.ClippingConfiguration.Builder().apply {
                if (clipStartMs > 0L) setStartPositionMs(clipStartMs)
                if (clipEndMs in 100L until durationMs) setEndPositionMs(clipEndMs)
            }.build()
            itemBuilder.setClippingConfiguration(clipCfg)
        }

        val videoEffects: List<Effect> = listOf(
            TargetTimestampsDropGlEffect(sortedTargetsUs = relativeTargetsUs),
            ByteBufferGlEffect(processor),
        )
        val edited = EditedMediaItem.Builder(itemBuilder.build())
            .setRemoveAudio(true)
            .setEffects(Effects(emptyList(), videoEffects))
            .build()
        val comp = Composition.Builder(listOf(EditedMediaItemSequence.Builder(edited).build()))
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()

        try {
            runAnalyzerComposition(
                appContext = appContext,
                composition = comp,
                label = "单遍硬件抽帧",
                videoPass = true,
                earlyStopSignal = earlyStopSignal,
                onEarlyStopAction = { earlyStopRef.set(it) },
            )
            val capturedCount = capturedByOrigIdx.count { it != null }
            val minAcceptable = (timestampsMs.size + 1) / 2
            if (capturedCount < timestampsMs.size && capturedCount < minAcceptable) {
                return 0
            }
            var emitted = 0
            for (i in capturedByOrigIdx.indices) {
                val entry = capturedByOrigIdx[i] ?: continue
                capturedByOrigIdx[i] = null
                try {
                    onFrame(i, entry.first, entry.second)
                    emitted++
                } finally {
                    runCatching { if (!entry.second.isRecycled) entry.second.recycle() }
                }
            }
            return emitted
        } finally {
            for (i in capturedByOrigIdx.indices) {
                val entry = capturedByOrigIdx[i]
                if (entry != null) {
                    capturedByOrigIdx[i] = null
                    runCatching { if (!entry.second.isRecycled) entry.second.recycle() }
                }
            }
        }
    }

    /**
     * Route D: FIFO-locked official Media3 [FrameExtractor] configured with
     * `MediaCodecSelector.DEFAULT` (hardware first!) and automatic single-video retry on
     * `MediaCodecSelector.PREFER_SOFTWARE` ONLY when an OEM hardware decoder throws a seek error.
     *
     * IMPORTANT: Never recycles `FrameExtractor`-owned Bitmaps (Media3 caches `lastSeekDedupeFrame`).
     */
    private fun extractViaLockedFrameExtractor(
        appContext: Context,
        uri: Uri,
        timestampsMs: List<Long>,
        evenW: Int,
        evenH: Int,
        exact: Boolean,
        mimeHint: String?,
        onFrame: (index: Int, actualMs: Long, bitmap: Bitmap) -> Unit,
    ): Int {
        fun buildExtractor(useSoftware: Boolean): FrameExtractor? = runCatching {
            FrameExtractor.Builder(appContext, MediaItem.fromUri(uri))
                .setMediaCodecSelector(if (useSoftware) MediaCodecSelector.PREFER_SOFTWARE else MediaCodecSelector.DEFAULT)
                .setSeekParameters(if (exact) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC)
                .setEffects(listOf(Presentation.createForWidthAndHeight(evenW, evenH, Presentation.LAYOUT_SCALE_TO_FIT)))
                .build()
        }.getOrNull()

        return MediaExecutionScheduler.withVideoDecodeSlot(appContext) {
            MediaExecutionScheduler.withFrameExtractorLock {
                var emitted = 0
                var usingSoftware = MediaExecutionScheduler.isHwFrameExtractorMimeBlacklisted(mimeHint)
                var extractor: FrameExtractor? = buildExtractor(usingSoftware)
                var lazyMmr: MediaMetadataRetriever? = null
                var mmrInitFailed = false

                try {
                    for ((idx, ts) in timestampsMs.withIndex()) {
                        var decodedByMedia3 = false
                        var attempts = 0
                        while (!decodedByMedia3 && attempts < 2) {
                            attempts++
                            val active = extractor
                            if (active != null) {
                                val future = runCatching { active.getFrame(ts) }.getOrNull()
                                if (future != null) {
                                    try {
                                        val frame = future.get(FRAME_TIMEOUT_SEC, TimeUnit.SECONDS)
                                        val bmp = frame.bitmap
                                        if (!bmp.isRecycled) {
                                            onFrame(idx, frame.presentationTimeMs.coerceAtLeast(0L), bmp)
                                            emitted++
                                            decodedByMedia3 = true
                                        }
                                    } catch (err: Throwable) {
                                        runCatching { future.cancel(true) }
                                        if (!usingSoftware) {
                                            // Only blacklist genuine elementary codec/GL errors (never timeouts/container MIMEs).
                                            if (MediaExecutionScheduler.isBlacklistableDecodeError(err)) {
                                                MediaExecutionScheduler.markHwFrameExtractorMimeUnsupported(mimeHint)
                                            }
                                            runCatching { active.close() }
                                            usingSoftware = true
                                            extractor = buildExtractor(useSoftware = true)
                                            continue
                                        }
                                    }
                                }
                            }
                            break
                        }
                        if (decodedByMedia3) continue

                        // Fast OPTION_CLOSEST_SYNC gap-fill on timeout/failure (never OPTION_CLOSEST avalanche).
                        if (!mmrInitFailed && lazyMmr == null) {
                            lazyMmr = runCatching {
                                MediaMetadataRetriever().apply { setDataSource(appContext, uri) }
                            }.onFailure { mmrInitFailed = true }.getOrNull()
                        }
                        val mmr = lazyMmr ?: continue
                        val bmp = runCatching {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                                mmr.getScaledFrameAtTime(ts * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, evenW, evenH)
                            } else {
                                mmr.getFrameAtTime(ts * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            }
                        }.getOrNull()
                        if (bmp != null) {
                            try {
                                onFrame(idx, ts, bmp)
                                emitted++
                            } finally {
                                runCatching { if (!bmp.isRecycled) bmp.recycle() }
                            }
                        }
                    }
                } finally {
                    runCatching { extractor?.close() }
                    runCatching { lazyMmr?.release() }
                }
                emitted
            }
        }
    }

    private fun probeVideoTrack(context: Context, uri: Uri): VideoTrackProbe {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(context, uri)
            val hasVideoMeta = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
            val dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val hasVideo = hasVideoMeta.equals("yes", ignoreCase = true) || (w > 0 && h > 0)
            val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val (effW, effH) = if (rot % 180 != 0) h to w else w to h
            val transfer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER)?.toIntOrNull()
            } else {
                null
            }
            val isHdr = transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG
            val codecMime = if (hasVideo) MediaLibraryEngine.probeVideoCodecMime(context, uri) else null
            VideoTrackProbe(hasVideo = hasVideo, durationMs = dur, width = effW, height = effH, isHdr = isHdr, mimeType = codecMime)
        } catch (_: Throwable) {
            VideoTrackProbe(hasVideo = false, durationMs = 0L, width = 0, height = 0)
        } finally {
            runCatching { mmr.release() }
        }
    }


    /**
     * Full-frame hardware-accelerated video scan via official Media3 1.11.1
     * `ExperimentalAnalyzerModeFactory.buildAnalyzer()` + `ByteBufferGlEffect`.
     *
     * Runs a single zero-encode, zero-disk-I/O GPU decode pass with hardware `GlRect` region
     * cropping and scaling, returning a compact 2D numeric time-series (`samples`), sliding-window
     * Z-score `anomalies`, and optional `black` / `freeze` / `scene` interval detectors.
     */
    fun scanVideo(
        context: Context,
        source: String,
        stepMs: Long = 33L,
        regionSpec: Any? = null,
        maxWidth: Int = 480,
        detectors: Set<String> = setOf("black", "freeze", "scene"),
        zThreshold: Double = 3.5,
        startMs: Long = -1L,
        endMs: Long = -1L,
        darkThreshold: Int = 16,
        brightThreshold: Int = 240,
        blackLumaThreshold: Double = 12.0,
        minBlackMs: Long = 250L,
        freezeDiffThreshold: Double = 0.8,
        minFreezeMs: Long = 400L,
        sceneDiffThreshold: Double = 18.0,
        minShotMs: Long = 500L,
        maxSamples: Int = 180,
    ): JSONObject {
        val appContext = context.applicationContext
        validateClipRange(startMs, endMs)
        val uri = MediaPathResolver.resolveInputUri(appContext, source)
        val mimeGuess = runCatching { appContext.contentResolver.getType(uri) }.getOrNull()
        if (isLikelyImageSource(source, mimeGuess)) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "scan 仅支持视频文件，不支持静态图片（$source）；图片请直接使用 inspect 或直接查看。"),
            )
        }
        val safeStepUs = if (stepMs <= 0L) 0L else stepMs.coerceAtLeast(1L) * 1000L
        val safeMaxW = if (maxWidth <= 0) 0 else maxWidth.coerceIn(64, 2160)
        val safeDark = darkThreshold.coerceIn(0, 128)
        val safeBright = brightThreshold.coerceIn(128, 255)
        val safeZ = zThreshold.coerceIn(1.5, 10.0)

        val regionObj = regionSpec as? JSONObject

        val samples = ArrayList<DoubleArray>(1024)
        var configuredInputW = 0
        var configuredInputH = 0
        var configuredScanW = 0
        var configuredScanH = 0
        var totalDecodedFrames = 0

        val processor = object : ByteBufferGlEffect.Processor<Unit> {
            private var cropRect = GlRect(1, 1)
            private var lastSampledUs = Long.MIN_VALUE
            private var prevThumb: FloatArray? = null

            override fun configure(inputWidth: Int, inputHeight: Int): Media3Size {
                configuredInputW = inputWidth
                configuredInputH = inputHeight
                val (regX, regY, regW, regH) = parseScanRegionNormalized(regionObj, inputWidth, inputHeight)
                val pxLeft = (regX * inputWidth).roundToInt().coerceIn(0, (inputWidth - 2).coerceAtLeast(0))
                val pxTop = (regY * inputHeight).roundToInt().coerceIn(0, (inputHeight - 2).coerceAtLeast(0))
                val pxRight = ((regX + regW) * inputWidth).roundToInt().coerceIn(pxLeft + 1, inputWidth)
                val pxBottom = ((regY + regH) * inputHeight).roundToInt().coerceIn(pxTop + 1, inputHeight)
                // OpenGL GlRect uses bottom-to-top Y axis!
                val glBottom = (inputHeight - pxBottom).coerceIn(0, inputHeight - 1)
                val glTop = (inputHeight - pxTop).coerceIn(glBottom + 1, inputHeight)
                cropRect = GlRect(pxLeft, glBottom, pxRight, glTop)

                val cropW = (pxRight - pxLeft).coerceAtLeast(2)
                val cropH = (pxBottom - pxTop).coerceAtLeast(2)
                val (outW, outH) = if (safeMaxW > 0 && cropW > safeMaxW) {
                    val scale = safeMaxW.toDouble() / cropW.toDouble()
                    val tw = roundToEven(safeMaxW)
                    val th = roundToEven((cropH * scale).roundToInt().coerceAtLeast(2))
                    tw to th
                } else {
                    cropW to cropH
                }
                configuredScanW = outW
                configuredScanH = outH
                return Media3Size(outW, outH)
            }

            override fun getScaledRegion(presentationTimeUs: Long): GlRect = cropRect

            override fun processImage(image: ByteBufferGlEffect.Image, presentationTimeUs: Long): ListenableFuture<Unit> {
                totalDecodedFrames++
                if (safeStepUs > 0L && lastSampledUs != Long.MIN_VALUE && (presentationTimeUs - lastSampledUs) < (safeStepUs - 2_000L)) {
                    return Futures.immediateFuture(Unit)
                }
                lastSampledUs = presentationTimeUs

                val w = image.width
                val h = image.height
                val buf = image.pixelBuffer
                val totalPx = w * h
                if (totalPx <= 0 || buf.capacity() < totalPx * 4) {
                    return Futures.immediateFuture(Unit)
                }

                // Sample every pixel for small regions/scaled frames; stride only on huge native 4K frames
                val stride = if (totalPx <= 300_000) 1 else maxOf(1, kotlin.math.sqrt(totalPx / 250_000.0).toInt())
                var sum = 0.0
                var sumSq = 0.0
                var minY = 255.0
                var maxY = 0.0
                var darkCount = 0
                var brightCount = 0
                var sampledCount = 0

                val thumbGrid = 16
                val curThumb = FloatArray(thumbGrid * thumbGrid)
                val thumbCounts = IntArray(thumbGrid * thumbGrid)

                var y = 0
                while (y < h) {
                    val ty = ((y * thumbGrid) / h).coerceIn(0, thumbGrid - 1)
                    val rowOff = y * w * 4
                    var x = 0
                    while (x < w) {
                        val off = rowOff + x * 4
                        val r = buf.get(off).toInt() and 0xFF
                        val g = buf.get(off + 1).toInt() and 0xFF
                        val b = buf.get(off + 2).toInt() and 0xFF
                        val luma = 0.2126 * r + 0.7152 * g + 0.0722 * b
                        sum += luma
                        sumSq += luma * luma
                        if (luma < minY) minY = luma
                        if (luma > maxY) maxY = luma
                        if (luma <= safeDark) darkCount++
                        if (luma >= safeBright) brightCount++
                        sampledCount++

                        val tx = ((x * thumbGrid) / w).coerceIn(0, thumbGrid - 1)
                        val ti = ty * thumbGrid + tx
                        curThumb[ti] += luma.toFloat()
                        thumbCounts[ti]++
                        x += stride
                    }
                    y += stride
                }

                if (sampledCount <= 0) return Futures.immediateFuture(Unit)
                for (i in curThumb.indices) {
                    if (thumbCounts[i] > 0) curThumb[i] /= thumbCounts[i].toFloat()
                }

                val diff = prevThumb?.let { prev ->
                    var dSum = 0.0
                    var validCells = 0
                    for (i in curThumb.indices) {
                        if (thumbCounts[i] > 0) {
                            dSum += kotlin.math.abs(curThumb[i] - prev[i]).toDouble()
                            validCells++
                        }
                    }
                    if (validCells > 0) dSum / validCells.toDouble() else 0.0
                } ?: Double.NaN
                prevThumb = curThumb

                val mean = sum / sampledCount.toDouble()
                val variance = (sumSq / sampledCount.toDouble() - mean * mean).coerceAtLeast(0.0)
                val stddev = kotlin.math.sqrt(variance)
                val darkPct = (darkCount * 100.0) / sampledCount.toDouble()
                val brightPct = (brightCount * 100.0) / sampledCount.toDouble()
                val tMs = (presentationTimeUs / 1000L).toDouble() + (if (startMs > 0L) startMs.toDouble() else 0.0)
                if (samples.size < 20_000) {
                    samples.add(doubleArrayOf(tMs, mean, minY, maxY, stddev, darkPct, brightPct, diff))
                }
                return Futures.immediateFuture(Unit)
            }

            override fun finishProcessingAndBlend(outputFrame: GlTextureInfo, presentationTimeUs: Long, result: Unit) = Unit

            override fun release() {
                prevThumb = null
            }
        }

        val itemBuilder = MediaItem.Builder().setUri(uri)
        if (startMs >= 0L || endMs > 0L) {
            val clipCfg = MediaItem.ClippingConfiguration.Builder().apply {
                if (startMs >= 0L) setStartPositionMs(startMs)
                if (endMs > 0L) setEndPositionMs(endMs)
            }.build()
            itemBuilder.setClippingConfiguration(clipCfg)
        }
        val videoEffects = ArrayList<Effect>(2).apply {
            if (stepMs >= 50L) {
                val targetFps = (1000f / stepMs.toFloat()).coerceIn(0.25f, 25f)
                add(FrameDropEffect.createDefaultFrameDropEffect(targetFps))
            }
            add(ByteBufferGlEffect(processor))
        }
        val edited = EditedMediaItem.Builder(itemBuilder.build())
            .setRemoveAudio(true)
            .setEffects(Effects(emptyList(), videoEffects))
            .build()
        val comp = Composition.Builder(listOf(EditedMediaItemSequence.Builder(edited).build()))
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()

        val startedNs = System.nanoTime()
        runAnalyzerComposition(
            appContext = appContext,
            composition = comp,
            label = "视频全帧扫描",
            videoPass = true,
        )
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)

        // Sliding-window Z-score anomaly detection across mean(1), darkPct(5), brightPct(6), diff(7)
        val anomalies = ArrayList<JSONObject>()
        val metricCols = listOf(1 to "mean", 5 to "darkPct", 6 to "brightPct", 7 to "diff")
        val halfWin = 10
        if (samples.size >= 5) {
            for (i in samples.indices) {
                val lo = (i - halfWin).coerceAtLeast(0)
                val hi = (i + halfWin).coerceAtMost(samples.lastIndex)
                for ((colIdx, metricName) in metricCols) {
                    val v = samples[i][colIdx]
                    if (v.isNaN()) continue
                    var wSum = 0.0
                    var wSq = 0.0
                    var wCnt = 0
                    for (j in lo..hi) {
                        if (j == i) continue
                        val x = samples[j][colIdx]
                        if (!x.isNaN()) {
                            wSum += x
                            wSq += x * x
                            wCnt++
                        }
                    }
                    if (wCnt < 4) continue
                    val wMean = wSum / wCnt.toDouble()
                    val wStd = kotlin.math.sqrt((wSq / wCnt.toDouble() - wMean * wMean).coerceAtLeast(0.0))
                    val effectiveStd = maxOf(wStd, if (metricName == "darkPct" || metricName == "brightPct") 0.15 else 1.0)
                    val z = (v - wMean) / effectiveStd
                    val absZ = kotlin.math.abs(z)
                    if (absZ >= safeZ && kotlin.math.abs(v - wMean) >= (if (metricName == "darkPct" || metricName == "brightPct") 0.5 else 4.0)) {
                        anomalies.add(
                            JSONObject()
                                .put("tMs", samples[i][0].toLong())
                                .put("metric", metricName)
                                .put("value", (v * 100.0).roundToInt() / 100.0)
                                .put("baseline", (wMean * 100.0).roundToInt() / 100.0)
                                .put("zScore", (z * 100.0).roundToInt() / 100.0),
                        )
                    }
                }
            }
        }
        val topAnomalies = anomalies
            .sortedByDescending { kotlin.math.abs(it.optDouble("zScore", 0.0)) }
            .take(64)
            .sortedBy { it.optLong("tMs", 0L) }

        // Interval detectors: black / freeze / scene (0 extra decode cost!)
        val events = JSONArray()
        if ("black" in detectors && samples.isNotEmpty()) {
            var runStart = -1L
            var minSeen = 255.0
            for (i in samples.indices) {
                val t = samples[i][0].toLong()
                val m = samples[i][1]
                if (m <= blackLumaThreshold) {
                    if (runStart < 0L) { runStart = t; minSeen = m } else if (m < minSeen) minSeen = m
                } else if (runStart >= 0L) {
                    val endT = samples[i - 1][0].toLong()
                    if (endT - runStart >= minBlackMs) {
                        events.put(JSONObject().put("type", "black").put("startMs", runStart).put("endMs", endT).put("durationMs", endT - runStart).put("score", (minSeen * 100.0).roundToInt() / 100.0))
                    }
                    runStart = -1L
                }
            }
            if (runStart >= 0L) {
                val endT = samples.last()[0].toLong()
                if (endT - runStart >= minBlackMs) {
                    events.put(JSONObject().put("type", "black").put("startMs", runStart).put("endMs", endT).put("durationMs", endT - runStart).put("score", (minSeen * 100.0).roundToInt() / 100.0))
                }
            }
        }
        if ("freeze" in detectors && samples.size >= 2) {
            var runStart = -1L
            var sumDiff = 0.0
            var cnt = 0
            for (i in 1 until samples.size) {
                val t = samples[i][0].toLong()
                val d = samples[i][7]
                if (!d.isNaN() && d <= freezeDiffThreshold) {
                    if (runStart < 0L) { runStart = samples[i - 1][0].toLong(); sumDiff = d; cnt = 1 } else { sumDiff += d; cnt++ }
                } else if (runStart >= 0L) {
                    val endT = samples[i - 1][0].toLong()
                    if (endT - runStart >= minFreezeMs) {
                        events.put(JSONObject().put("type", "freeze").put("startMs", runStart).put("endMs", endT).put("durationMs", endT - runStart).put("score", ((sumDiff / cnt.coerceAtLeast(1)) * 100.0).roundToInt() / 100.0))
                    }
                    runStart = -1L
                }
            }
            if (runStart >= 0L) {
                val endT = samples.last()[0].toLong()
                if (endT - runStart >= minFreezeMs) {
                    events.put(JSONObject().put("type", "freeze").put("startMs", runStart).put("endMs", endT).put("durationMs", endT - runStart).put("score", ((sumDiff / cnt.coerceAtLeast(1)) * 100.0).roundToInt() / 100.0))
                }
            }
        }
        if ("scene" in detectors && samples.size >= 2) {
            var lastCutMs = -minShotMs
            for (i in 1 until samples.size) {
                val t = samples[i][0].toLong()
                val d = samples[i][7]
                if (!d.isNaN() && d >= sceneDiffThreshold && (t - lastCutMs) >= minShotMs) {
                    events.put(JSONObject().put("type", "scene").put("tMs", t).put("score", (d * 100.0).roundToInt() / 100.0))
                    lastCutMs = t
                }
            }
        }

        val safeMaxSamples = maxSamples.coerceIn(16, 2000)
        val emitRows: List<DoubleArray> = if (samples.size <= safeMaxSamples) {
            samples
        } else {
            val stride = samples.size.toDouble() / safeMaxSamples.toDouble()
            List(safeMaxSamples) { i ->
                samples[(i * stride).toInt().coerceIn(0, samples.lastIndex)]
            }
        }
        val samplesDownsampled = emitRows.size < samples.size
        val samplesJson = JSONArray()
        for (row in emitRows) {
            val r = JSONArray()
            r.put(row[0].toLong())
            r.put((row[1] * 10.0).roundToInt() / 10.0)
            r.put(row[2].roundToInt())
            r.put(row[3].roundToInt())
            r.put((row[4] * 10.0).roundToInt() / 10.0)
            r.put((row[5] * 100.0).roundToInt() / 100.0)
            r.put((row[6] * 100.0).roundToInt() / 100.0)
            if (row[7].isNaN()) r.put(JSONObject.NULL) else r.put((row[7] * 100.0).roundToInt() / 100.0)
            samplesJson.put(r)
        }

        return JSONObject().apply {
            put("source", source)
            put("inputWidth", configuredInputW)
            put("inputHeight", configuredInputH)
            put("scanWidth", configuredScanW)
            put("scanHeight", configuredScanH)
            put("decodedFrames", totalDecodedFrames)
            put("totalSampledFrames", samples.size)
            put("sampleCount", emitRows.size)
            put("samplesDownsampled", samplesDownsampled)
            put("elapsedMs", elapsedMs)
            put("columns", JSONArray(listOf("tMs", "mean", "min", "max", "stddev", "darkPct", "brightPct", "diff")))
            put("samples", samplesJson)
            put("anomalies", JSONArray(topAnomalies))
            put("events", events)
        }
    }

    private fun resolveImageFormat(format: String, quality: Int): Triple<String, Bitmap.CompressFormat, Int> {
        val q = quality.coerceIn(1, 100)
        return when (format.trim().lowercase(Locale.US)) {
            "png" -> Triple("png", Bitmap.CompressFormat.PNG, 100)
            "webp" -> {
                val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
                Triple("webp", fmt, q)
            }
            else -> Triple("jpg", Bitmap.CompressFormat.JPEG, q)
        }
    }

    private fun roundToEven(v: Int): Int {
        val clamped = v.coerceAtLeast(16)
        return if (clamped % 2 == 0) clamped else clamped + 1
    }

    private fun formatShortClock(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val totalSec = safe / 1000L
        val tenths = (safe % 1000L) / 100L
        val min = totalSec / 60L
        val sec = totalSec % 60L
        return String.format(Locale.US, "%02d:%02d.%d", min, sec, tenths)
    }

    internal data class NormalizedScanRegion(
        val x: Double,
        val y: Double,
        val w: Double,
        val h: Double,
    )

    internal fun parseScanRegionNormalized(
        regionObj: JSONObject?,
        inputWidth: Int,
        inputHeight: Int,
    ): NormalizedScanRegion {
        if (regionObj == null || inputWidth <= 0 || inputHeight <= 0) {
            return NormalizedScanRegion(0.0, 0.0, 1.0, 1.0)
        }
        val rawX = regionObj.optDouble("x", 0.0)
        val rawY = regionObj.optDouble("y", 0.0)
        val hasW = regionObj.has("w") || regionObj.has("width")
        val hasH = regionObj.has("h") || regionObj.has("height")
        val rawW = if (hasW) regionObj.optDouble("w", regionObj.optDouble("width", 1.0)) else Double.NaN
        val rawH = if (hasH) regionObj.optDouble("h", regionObj.optDouble("height", 1.0)) else Double.NaN
        val isPixels = rawX > 1.0 || rawY > 1.0 || (!rawW.isNaN() && rawW > 1.0) || (!rawH.isNaN() && rawH > 1.0)
        val nx = (if (isPixels) rawX / inputWidth.toDouble() else rawX).coerceIn(0.0, 0.99)
        val ny = (if (isPixels) rawY / inputHeight.toDouble() else rawY).coerceIn(0.0, 0.99)
        val nw = if (rawW.isNaN()) (1.0 - nx) else (if (isPixels) rawW / inputWidth.toDouble() else rawW).coerceIn(0.01, 1.0 - nx)
        val nh = if (rawH.isNaN()) (1.0 - ny) else (if (isPixels) rawH / inputHeight.toDouble() else rawH).coerceIn(0.01, 1.0 - ny)
        return NormalizedScanRegion(nx, ny, nw, nh)
    }

    internal fun computeBalancedStripColumns(count: Int, requestedColumns: Int = 0): Int {
        if (count <= 1) return 1
        if (requestedColumns > 0) return requestedColumns.coerceIn(1, 12)
        if (count <= 6) return count
        var bestCols = 4
        var bestWaste = Int.MAX_VALUE
        for (c in 6 downTo 2) {
            val rem = count % c
            val waste = if (rem == 0) 0 else (c - rem)
            if (waste < bestWaste) {
                bestWaste = waste
                bestCols = c
            }
        }
        return bestCols
    }

    fun generateTimelineStrip(
        context: Context,
        source: String,
        buckets: Int = 12,
        timestampsMs: List<Long> = emptyList(),
        beatAligned: Boolean = false,
        tileWidth: Int = 240,
        columns: Int = 0,
        showTimestamps: Boolean = true,
        measureLuma: Boolean = false,
        exact: Boolean = false,
        format: String = "jpg",
        quality: Int = 88,
        outputPath: String? = null,
        outputDir: String? = null,
    ): JSONObject {
        val appContext = context.applicationContext
        val uri = MediaPathResolver.resolveInputUri(appContext, source)
        val mimeGuess = runCatching { appContext.contentResolver.getType(uri) }.getOrNull()
        if (isLikelyImageSource(source, mimeGuess)) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "strip 仅支持视频文件，不支持静态图片（$source）。"),
            )
        }
        val probe = probeVideoTrack(appContext, uri)
        val durationMs = probe.durationMs
        val warnings = ArrayList<String>()
        val targetTimes: List<Long> = when {
            timestampsMs.isNotEmpty() -> {
                var clampedNeg = false
                val cleaned = timestampsMs.map { raw ->
                    if (raw < 0L) {
                        clampedNeg = true
                        0L
                    } else if (durationMs > 0L && raw > durationMs) {
                        (durationMs - 1L).coerceAtLeast(0L)
                    } else {
                        raw
                    }
                }.distinct().take(48)
                if (clampedNeg) warnings.add("timestampsMs 包含负数，已钳制为 0ms。")
                if (cleaned.isNotEmpty()) cleaned else listOf(0L)
            }
            beatAligned -> {
                val count = buckets.coerceIn(2, 48)
                val beats = runCatching {
                    analyzeAudio(appContext, source, computeBeats = true).beatsMs
                }.onFailure {
                    warnings.add("该素材无可用音轨或节拍分析失败（${it.message}），已自动回退为等间隔抽帧。")
                }.getOrDefault(emptyList())
                if (beats.isEmpty()) {
                    if (warnings.isEmpty()) warnings.add("未检测到明显节拍，已自动回退为等间隔抽帧。")
                    uniformStripTimestamps(durationMs, count)
                } else if (beats.size <= count) {
                    beats
                } else {
                    val step = beats.size.toDouble() / count.toDouble()
                    (0 until count).map { idx -> beats[(idx * step).toInt().coerceIn(0, beats.lastIndex)] }.distinct()
                }
            }
            else -> uniformStripTimestamps(durationMs, buckets.coerceIn(2, 48))
        }

        val aspect = if (probe.width > 0 && probe.height > 0) probe.width.toFloat() / probe.height.toFloat() else 16f / 9f
        val reqTileW = roundToEven(tileWidth.coerceIn(96, 640))
        val rawTileH = (reqTileW / aspect).roundToInt()
        val (safeTileW, safeTileH) = when {
            rawTileH > 640 -> roundToEven((640 * aspect).roundToInt().coerceIn(64, 640)) to 640
            rawTileH < 64 -> roundToEven((64 * aspect).roundToInt().coerceIn(64, 640)) to 64
            else -> reqTileW to roundToEven(rawTileH)
        }

        val cols = computeBalancedStripColumns(targetTimes.size, columns)
        val rows = ceil(targetTimes.size.toDouble() / cols.toDouble()).toInt().coerceAtLeast(1)
        val pad = 4
        val totalW = cols * safeTileW + (cols + 1) * pad
        val totalH = rows * safeTileH + (rows + 1) * pad

        val (safeExt, compressFmt, q) = resolveImageFormat(format, quality)
        val defaultName = "strip_${System.currentTimeMillis()}.$safeExt"
        val outFile = if (!outputPath.isNullOrBlank()) {
            MediaPathResolver.resolveOutputFile(appContext, outputPath, defaultName)
        } else if (!outputDir.isNullOrBlank()) {
            File(MediaPathResolver.resolveOutputDir(appContext, outputDir, "strips"), defaultName)
        } else {
            MediaPathResolver.resolveOutputFile(appContext, null, defaultName)
        }

        val tileMeta = JSONArray()
        val sheet = Bitmap.createBitmap(totalW, totalH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        canvas.drawColor(Color.rgb(16, 16, 18))
        val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(175, 0, 0, 0) }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = (safeTileW * 0.085f).coerceIn(13f, 22f)
            typeface = Typeface.MONOSPACE
            isFakeBoldText = true
        }
        val fm = textPaint.fontMetrics

        try {
            var decodedCount = 0
            forEachDecodedFrame(
                appContext = appContext,
                uri = uri,
                timestampsMs = targetTimes,
                dstW = safeTileW,
                dstH = safeTileH,
                exact = exact,
                probe = probe,
            ) { idx, actualMs, bmp ->
                val lumaObj = if (measureLuma) computeSimpleBitmapLuma(bmp) else null
                val col = decodedCount % cols
                val row = decodedCount / cols
                val left = pad + col * (safeTileW + pad)
                val top = pad + row * (safeTileH + pad)
                canvas.drawBitmap(bmp, null, Rect(left, top, left + safeTileW, top + safeTileH), tilePaint)
                if (showTimestamps) {
                    val label = String.format(Locale.US, "#%d %.2fs", decodedCount + 1, actualMs / 1000.0)
                    val tw = textPaint.measureText(label)
                    val ph = (fm.descent - fm.ascent) + 8f
                    val rect = RectF(left + 6f, top + 6f, left + 6f + tw + 12f, top + 6f + ph)
                    canvas.drawRoundRect(rect, 5f, 5f, pillPaint)
                    canvas.drawText(label, rect.left + 6f, rect.top + 4f - fm.ascent, textPaint)
                }
                tileMeta.put(
                    JSONObject().apply {
                        put("requestedMs", targetTimes.getOrNull(idx) ?: actualMs)
                        put("actualMs", actualMs)
                        if (lumaObj != null) put("luma", lumaObj)
                    },
                )
                decodedCount++
            }

            if (decodedCount <= 0) {
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "未能从该视频解码出任何有效画面帧，无法生成时间轴条带图。"))
            }
            if (decodedCount < targetTimes.size) {
                warnings.add("请求生成 ${targetTimes.size} 格，成功解码 $decodedCount 格。")
            }

            outFile.parentFile?.mkdirs()
            BufferedOutputStream(FileOutputStream(outFile)).use { bos ->
                sheet.compress(compressFmt, q, bos)
            }
            val finalRows = ceil(decodedCount.toDouble() / cols.toDouble()).toInt().coerceAtLeast(1)
            return JSONObject().apply {
                put("source", source)
                put("path", MediaPathResolver.toGuestPath(appContext, outFile))
                put("hostPath", outFile.absolutePath)
                put("bytes", outFile.length())
                put("width", totalW)
                put("height", totalH)
                put("columns", cols)
                put("rows", finalRows)
                put("count", decodedCount)
                put("beatAligned", beatAligned)
                put("tiles", tileMeta)
                if (warnings.isNotEmpty()) put("warnings", JSONArray(warnings))
            }
        } catch (err: Throwable) {
            runCatching { if (outFile.exists()) outFile.delete() }
            throw err
        } finally {
            runCatching { if (!sheet.isRecycled) sheet.recycle() }
        }
    }

    /**
     * One-shot unified hardware video analysis (`action = "analyze"`):
     *  - Runs `inspect` metadata probe (cached)
     *  - Runs **ONE single hardware video decode pass** via `ExperimentalAnalyzerModeFactory` +
     *    [TargetTimestampsDropGlEffect] (union of `strip` targets + `scene_cuts` interval) so
     *    BOTH the timeline strip image AND HSV shot cuts are produced without decoding twice
     *  - Runs `analyze_audio` **in parallel** on the second analyzer looper (LUFS, True-Peak,
     *    BPM, VAD speech/silence ranges)
     *
     * Eliminates the anti-pattern of calling `strip`, `scene_cuts`, and `analyze_audio` in
     * parallel on the same video (which used to decode the same video 3+ times).
     */
    fun analyzeVideoUnified(
        context: Context,
        source: String,
        include: Set<String> = setOf("inspect", "strip", "scene_cuts", "audio"),
        buckets: Int = 12,
        tileWidth: Int = 240,
        columns: Int = 0,
        showTimestamps: Boolean = true,
        threshold: Double = 0.36,
        minShotDurationMs: Long = 800L,
        maxSamples: Int = 180,
        computeBeats: Boolean = true,
        speechDetectionMode: String = "auto",
        format: String = "jpg",
        quality: Int = 86,
        outputPath: String? = null,
    ): JSONObject {
        val appContext = context.applicationContext
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        val uri = MediaPathResolver.resolveInputUri(appContext, source)
        val startedNs = System.nanoTime()

        val wantInspect = "inspect" in include || include.isEmpty()
        val wantStrip = "strip" in include || include.isEmpty()
        val wantCuts = "scene_cuts" in include || include.isEmpty()
        val wantAudio = "audio" in include || include.isEmpty()

        val warnings = ArrayList<String>()

        // Kick off inspect on lightPool and audio analysis on jobPool (keeps lightPool free for fast gallery queries!).
        val inspectFuture: Future<JSONObject?>? = if (wantInspect) {
            MediaExecutionScheduler.submitLight(
                Callable {
                    MediaPathResolver.withRequestCwd(appContext, capturedCwd) {
                        runCatching { MediaLibraryEngine.inspect(appContext, source) }.getOrNull()
                    }
                },
            )
        } else {
            null
        }

        val audioFuture: Future<Pair<JSONObject?, String?>>? = if (wantAudio) {
            MediaExecutionScheduler.jobPool.submit(
                Callable {
                    MediaPathResolver.withRequestCwd(appContext, capturedCwd) {
                        try {
                            val report = analyzeAudio(
                                context = appContext,
                                source = source,
                                computeBeats = computeBeats,
                                speechDetectionMode = speechDetectionMode,
                            )
                            report.toJson(summary = true) to null
                        } catch (err: Throwable) {
                            null to (err.message ?: err::class.java.simpleName)
                        }
                    }
                },
            )
        } else {
            null
        }

        val probe = probeVideoTrack(appContext, uri)
        val durationMs = probe.durationMs
        var stripJson: JSONObject? = null
        var sceneCutsJson: JSONObject? = null
        var usedSingleVideoPass = false

        if ((wantStrip || wantCuts) && probe.hasVideo && durationMs > 0L) {
            val stripTargets = if (wantStrip) uniformStripTimestamps(durationMs, buckets.coerceIn(2, 48)) else emptyList()
            val cap = maxSamples.coerceIn(12, 360)
            val stepMs = max(333L, durationMs / cap)
            val aspect = if (probe.width > 0 && probe.height > 0) probe.width.toFloat() / probe.height.toFloat() else 16f / 9f
            val reqTileW = roundToEven(tileWidth.coerceIn(120, 360))
            val rawTileH = (reqTileW / aspect).roundToInt()
            val (safeTileW, safeTileH) = when {
                rawTileH > 360 -> roundToEven((360 * aspect).roundToInt().coerceIn(80, 360)) to 360
                rawTileH < 80 -> roundToEven((80 * aspect).roundToInt().coerceIn(80, 360)) to 80
                else -> reqTileW to roundToEven(rawTileH)
            }

            if (wantStrip && wantCuts && shouldUseSinglePassForVideoDuration(durationMs)) {
                // TRUE SINGLE HARDWARE VIDEO PASS (<= 120s): produces BOTH timeline strip AND HSV scene cuts!
                val safeEndClamp = (durationMs - 40L).coerceAtLeast(0L)
                val stripTargetsUs = LongArray(stripTargets.size) { i ->
                    (if (durationMs > 80L) stripTargets[i].coerceIn(0L, safeEndClamp) else stripTargets[i]) * 1000L
                }
                val stripBitmaps = arrayOfNulls<Pair<Long, Bitmap>>(stripTargets.size)
                var stripCursor = 0
                val sceneTimestamps = ArrayList<Long>(cap)
                val sceneHistograms = ArrayList<DoubleArray>(cap)
                val sceneLumas = ArrayList<Double>(cap)
                val stepUs = stepMs * 1000L
                var lastSceneUs = Long.MIN_VALUE
                val earlyStopSignal = AtomicBoolean(false)
                val earlyStopRef = AtomicReference<(() -> Unit)?>(null)

                val processor = object : ByteBufferGlEffect.Processor<Unit> {
                    private var fullRect = GlRect(1, 1)

                    override fun configure(inputWidth: Int, inputHeight: Int): Media3Size {
                        fullRect = GlRect(inputWidth, inputHeight)
                        return Media3Size(safeTileW, safeTileH)
                    }

                    override fun getScaledRegion(presentationTimeUs: Long): GlRect = fullRect

                    override fun processImage(image: ByteBufferGlEffect.Image, presentationTimeUs: Long): ListenableFuture<Unit> {
                        val ptsMs = (presentationTimeUs / 1000L).coerceAtLeast(0L)
                        // 1. Capture any strip targets reached by this frame
                        val matchStart = stripCursor
                        while (stripCursor < stripTargetsUs.size &&
                            presentationTimeUs + TargetTimestampMatcher.DEFAULT_TOLERANCE_US >= stripTargetsUs[stripCursor]
                        ) {
                            stripCursor++
                        }
                        if (stripCursor > matchStart) {
                            val bmp = runCatching { image.copyToBitmap() }.getOrNull()
                            if (bmp != null) {
                                for (k in matchStart until stripCursor) {
                                    val copyForSlot = if (k == matchStart) bmp else bmp.copy(Bitmap.Config.ARGB_8888, false)
                                    if (copyForSlot != null) {
                                        stripBitmaps[k] = ptsMs to copyForSlot
                                    }
                                }
                            }
                        }
                        // 2. Sample HSV histogram for scene cuts at stepMs cadence
                        if (sceneTimestamps.size < cap &&
                            (lastSceneUs == Long.MIN_VALUE || (presentationTimeUs - lastSceneUs) >= (stepUs - 2_000L))
                        ) {
                            lastSceneUs = presentationTimeUs
                            val pxCount = image.width * image.height
                            if (pxCount > 0) {
                                val (hist, luma) = AudioDspMath.computeHsvHistogramRgba(image.pixelBuffer, pxCount)
                                sceneTimestamps.add(ptsMs)
                                sceneHistograms.add(hist)
                                sceneLumas.add(luma)
                            }
                        }
                        if (stripCursor >= stripTargetsUs.size &&
                            sceneTimestamps.size >= cap &&
                            earlyStopSignal.compareAndSet(false, true)
                        ) {
                            earlyStopRef.get()?.invoke()
                        }
                        return Futures.immediateFuture(Unit)
                    }

                    override fun finishProcessingAndBlend(outputFrame: GlTextureInfo, presentationTimeUs: Long, result: Unit) = Unit
                    override fun release() = Unit
                }

                val videoEffects: List<Effect> = listOf(
                    TargetTimestampsDropGlEffect(
                        sortedTargetsUs = stripTargetsUs,
                        minIntervalUs = stepUs,
                    ),
                    ByteBufferGlEffect(processor),
                )
                val edited = EditedMediaItem.Builder(MediaItem.fromUri(uri))
                    .setRemoveAudio(true)
                    .setEffects(Effects(emptyList(), videoEffects))
                    .build()
                val comp = Composition.Builder(listOf(EditedMediaItemSequence.Builder(edited).build()))
                    .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
                    .build()

                val singlePassOk = runCatching {
                    runAnalyzerComposition(
                        appContext = appContext,
                        composition = comp,
                        label = "一站式单遍硬件视频剖析",
                        videoPass = true,
                        earlyStopSignal = earlyStopSignal,
                        onEarlyStopAction = { earlyStopRef.set(it) },
                    )
                    true
                }.getOrDefault(false)
                usedSingleVideoPass = singlePassOk

                try {
                    if (singlePassOk && stripBitmaps.any { it != null }) {
                        stripJson = renderStripFromBitmaps(
                            appContext = appContext,
                            source = source,
                            targetTimes = stripTargets,
                            captured = stripBitmaps,
                            safeTileW = safeTileW,
                            safeTileH = safeTileH,
                            columns = columns,
                            showTimestamps = showTimestamps,
                            format = format,
                            quality = quality,
                            outputPath = outputPath,
                        )
                    } else {
                        stripJson = runCatching {
                            generateTimelineStrip(
                                context = appContext,
                                source = source,
                                buckets = buckets,
                                tileWidth = tileWidth,
                                columns = columns,
                                showTimestamps = showTimestamps,
                                exact = false,
                                format = format,
                                quality = quality,
                                outputPath = outputPath,
                            )
                        }.onFailure { warnings.add("strip 生成失败：${it.message}") }.getOrNull()
                    }
                } finally {
                    for (i in stripBitmaps.indices) {
                        stripBitmaps[i]?.second?.let { b -> runCatching { if (!b.isRecycled) b.recycle() } }
                        stripBitmaps[i] = null
                    }
                }

                if (singlePassOk && sceneTimestamps.isNotEmpty()) {
                    val shots = AudioDspMath.detectSceneShots(
                        timestampsMs = sceneTimestamps,
                        histograms = sceneHistograms,
                        meanLumas = sceneLumas,
                        totalDurationMs = durationMs,
                        threshold = threshold.coerceIn(0.10, 0.90),
                        minShotDurationMs = minShotDurationMs.coerceIn(200L, 10_000L),
                    )
                    val shotCap = DEFAULT_MAX_RETURNED_SHOTS
                    val cutsMs = JSONArray()
                    val shotsJson = JSONArray()
                    for (s in shots) {
                        if (s.index > 0) cutsMs.put(s.startMs)
                        if (shotsJson.length() < shotCap) {
                            shotsJson.put(
                                JSONObject()
                                    .put("index", s.index)
                                    .put("startMs", s.startMs)
                                    .put("endMs", s.endMs)
                                    .put("durationMs", s.durationMs)
                                    .put("score", s.score),
                            )
                        }
                    }
                    sceneCutsJson = JSONObject().apply {
                        put("sampledFrames", sceneTimestamps.size)
                        put("sampleIntervalMs", stepMs)
                        put("totalShots", shots.size)
                        if (shots.size > shotCap) put("shotsTruncated", true)
                        put("cutCount", cutsMs.length())
                        put("cutsMs", cutsMs)
                        put("shots", shotsJson)
                    }
                } else {
                    sceneCutsJson = runCatching {
                        detectSceneCuts(
                            context = appContext,
                            source = source,
                            threshold = threshold,
                            minShotDurationMs = minShotDurationMs,
                            maxSamples = maxSamples,
                            generateSheet = false,
                        )
                    }.onFailure { warnings.add("scene_cuts 失败：${it.message}") }.getOrNull()
                }
            } else {
                // Either only one of strip/scene_cuts was requested, OR video exceeds 120s where
                // fast hardware keyframe sampling is 5-50x faster than full-file sequential decode.
                if (wantStrip) {
                    stripJson = runCatching {
                        generateTimelineStrip(
                            context = appContext,
                            source = source,
                            buckets = buckets,
                            tileWidth = tileWidth,
                            columns = columns,
                            showTimestamps = showTimestamps,
                            exact = false,
                            format = format,
                            quality = quality,
                            outputPath = outputPath,
                        )
                    }.onFailure { warnings.add("strip 生成失败：${it.message}") }.getOrNull()
                }
                if (wantCuts) {
                    sceneCutsJson = runCatching {
                        detectSceneCuts(
                            context = appContext,
                            source = source,
                            threshold = threshold,
                            minShotDurationMs = minShotDurationMs,
                            maxSamples = maxSamples,
                            generateSheet = false,
                            exact = if (shouldUseSinglePassForVideoDuration(durationMs)) null else false,
                        )
                    }.onFailure { warnings.add("scene_cuts 失败：${it.message}") }.getOrNull()
                }
            }
        } else if (wantStrip || wantCuts) {
            warnings.add("该素材无有效视频轨，已跳过视频时间轴与分镜检测。")
        }

        val inspectObj = inspectFuture?.let { fut ->
            runCatching { fut.get(30L, TimeUnit.SECONDS) }.onFailure { fut.cancel(true) }.getOrNull()
        }
        val audioPair = audioFuture?.let { fut ->
            try {
                fut.get(ANALYZE_TIMEOUT_SEC, TimeUnit.SECONDS)
            } catch (err: Throwable) {
                runCatching { fut.cancel(true) }
                null to (err.message ?: err::class.java.simpleName)
            }
        }
        val audioJson = audioPair?.first
        if (audioPair?.second != null) {
            warnings.add("音频分析未产出结果（可能无音轨）：${audioPair.second}")
        }

        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
        return JSONObject().apply {
            put("source", source)
            put("mode", "unified_analyze")
            put("singleVideoPass", usedSingleVideoPass)
            put("durationMs", durationMs)
            put("elapsedMs", elapsedMs)
            if (inspectObj != null) put("inspect", inspectObj)
            if (stripJson != null) {
                put("strip", stripJson)
                put("path", stripJson.optString("path"))
                put("hostPath", stripJson.optString("hostPath"))
            }
            if (sceneCutsJson != null) put("sceneCuts", sceneCutsJson)
            if (audioJson != null) put("audio", audioJson)
            if (warnings.isNotEmpty()) put("warnings", JSONArray(warnings))
        }
    }

    private fun renderStripFromBitmaps(
        appContext: Context,
        source: String,
        targetTimes: List<Long>,
        captured: Array<Pair<Long, Bitmap>?>,
        safeTileW: Int,
        safeTileH: Int,
        columns: Int,
        showTimestamps: Boolean,
        format: String,
        quality: Int,
        outputPath: String?,
    ): JSONObject {
        val validCount = captured.count { it != null }.coerceAtLeast(1)
        val cols = computeBalancedStripColumns(validCount, columns)
        val rows = ceil(validCount.toDouble() / cols.toDouble()).toInt().coerceAtLeast(1)
        val pad = 4
        val totalW = cols * safeTileW + (cols + 1) * pad
        val totalH = rows * safeTileH + (rows + 1) * pad
        val (safeExt, compressFmt, q) = resolveImageFormat(format, quality)
        val outFile = MediaPathResolver.resolveOutputFile(
            appContext,
            outputPath,
            "analyze_strip_${UUID.randomUUID().toString().take(8)}.$safeExt",
        )
        val sheet = Bitmap.createBitmap(totalW, totalH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        canvas.drawColor(Color.rgb(16, 16, 18))
        val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(175, 0, 0, 0) }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = (safeTileW * 0.085f).coerceIn(13f, 22f)
            typeface = Typeface.MONOSPACE
            isFakeBoldText = true
        }
        val fm = textPaint.fontMetrics
        val tileMeta = JSONArray()
        var decodedCount = 0
        try {
            for (idx in captured.indices) {
                val entry = captured[idx] ?: continue
                val (actualMs, bmp) = entry
                val col = decodedCount % cols
                val row = decodedCount / cols
                val left = pad + col * (safeTileW + pad)
                val top = pad + row * (safeTileH + pad)
                canvas.drawBitmap(bmp, null, Rect(left, top, left + safeTileW, top + safeTileH), tilePaint)
                if (showTimestamps) {
                    val label = String.format(Locale.US, "#%d %.2fs", decodedCount + 1, actualMs / 1000.0)
                    val tw = textPaint.measureText(label)
                    val ph = (fm.descent - fm.ascent) + 8f
                    val rect = RectF(left + 6f, top + 6f, left + 6f + tw + 12f, top + 6f + ph)
                    canvas.drawRoundRect(rect, 5f, 5f, pillPaint)
                    canvas.drawText(label, rect.left + 6f, rect.top + 4f - fm.ascent, textPaint)
                }
                tileMeta.put(
                    JSONObject()
                        .put("requestedMs", targetTimes.getOrNull(idx) ?: actualMs)
                        .put("actualMs", actualMs),
                )
                decodedCount++
            }
            outFile.parentFile?.mkdirs()
            BufferedOutputStream(FileOutputStream(outFile)).use { bos ->
                sheet.compress(compressFmt, q, bos)
            }
            val finalRows = ceil(decodedCount.toDouble() / cols.toDouble()).toInt().coerceAtLeast(1)
            return JSONObject().apply {
                put("source", source)
                put("path", MediaPathResolver.toGuestPath(appContext, outFile))
                put("hostPath", outFile.absolutePath)
                put("bytes", outFile.length())
                put("width", totalW)
                put("height", totalH)
                put("columns", cols)
                put("rows", finalRows)
                put("count", decodedCount)
                put("singlePass", true)
                put("tiles", tileMeta)
            }
        } catch (err: Throwable) {
            runCatching { if (outFile.exists()) outFile.delete() }
            throw err
        } finally {
            runCatching { if (!sheet.isRecycled) sheet.recycle() }
        }
    }

    private fun uniformStripTimestamps(durationMs: Long, count: Int): List<Long> {
        val n = count.coerceIn(1, 64)
        if (durationMs <= 0L || n == 1) return listOf(0L)
        return (0 until n).map { i ->
            ((durationMs * (i + 0.5)) / n.toDouble()).toLong().coerceIn(0L, (durationMs - 1L).coerceAtLeast(0L))
        }.distinct()
    }

    private fun computeSimpleBitmapLuma(bmp: Bitmap): JSONObject {
        val w = bmp.width.coerceAtLeast(1)
        val h = bmp.height.coerceAtLeast(1)
        val step = maxOf(1, minOf(w, h) / 64)
        var sum = 0.0
        var count = 0
        var dark = 0
        var bright = 0
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val px = bmp.getPixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val luma = 0.2126 * r + 0.7152 * g + 0.0722 * b
                sum += luma
                if (luma < 16.0) dark++
                if (luma > 240.0) bright++
                count++
                x += step
            }
            y += step
        }
        val mean = if (count > 0) sum / count else 0.0
        return JSONObject()
            .put("mean", (mean * 10.0).roundToInt() / 10.0)
            .put("darkPct", if (count > 0) ((dark * 10000.0) / count).roundToInt() / 100.0 else 0.0)
            .put("brightPct", if (count > 0) ((bright * 10000.0) / count).roundToInt() / 100.0 else 0.0)
    }

}
