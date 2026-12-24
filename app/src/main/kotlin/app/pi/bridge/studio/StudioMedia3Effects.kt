package app.pi.bridge.studio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableString
import android.text.style.AbsoluteSizeSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.audio.DefaultGainProvider
import androidx.media3.common.audio.GainProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.SpeedProviderUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.AlphaScale
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.Brightness
import androidx.media3.effect.Contrast
import androidx.media3.effect.Crop
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.GaussianBlur
import androidx.media3.effect.GaussianBlurWithFrameOverlaid
import androidx.media3.effect.GlEffect
import androidx.media3.effect.HslAdjustment
import androidx.media3.effect.LanczosResample
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.RgbAdjustment
import androidx.media3.effect.RgbFilter
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.effect.SingleColorLut
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.effect.TextOverlay
import androidx.media3.effect.TextureOverlay
import androidx.media3.effect.TimestampWrapper
import androidx.media3.exoplayer.audio.ChannelMappingAudioProcessor
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import app.pi.bridge.DeviceActionException
import app.pi.bridge.DeviceDenial
import app.pi.bridge.MediaPathResolver
import com.google.common.primitives.ImmutableIntArray
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure 1:1 passthrough to official Jetpack Media3 1.11.1 GPU effects (`androidx.media3.effect.*`),
 * audio processors (`androidx.media3.common.audio.*` / `exoplayer.audio.*`), and [SpeedProvider] /
 * [SpeedProviderUtil] — zero custom GLSL shaders, zero custom drawing, zero custom audio DSP.
 */
@OptIn(UnstableApi::class)
object StudioMedia3Effects {

    /** Media3 `OverlayShaderProgram.MAX_OVERLAY_SAMPLERS` hard limit per `OverlayEffect` instance. */
    internal const val MAX_SDR_OVERLAYS_PER_EFFECT = 15

    val SUPPORTED_VIDEO_EFFECT_TYPES = setOf(
        "crop", "scale_rotate", "lanczos", "brightness", "contrast", "hsl", "rgb",
        "filter", "lut", "blur", "blur_bg", "alpha", "fps", "text", "image",
    )

    val SUPPORTED_AUDIO_EFFECT_TYPES = setOf(
        "skip_silence", "pitch", "channel_mix", "channel_map", "gain_curve",
    )

    // Effects that drop frames or change frame size break TimestampWrapperShaderProgram's
    // FrameCache copy path / pending-frame counters (verified from Media3 1.11.1 source).
    private val UNWRAPPABLE_BY_TIMESTAMP = setOf("crop", "scale_rotate", "lanczos", "fps", "blur_bg")

    // Effects whose Media3 1.11.1 shader programs reject HDR (useHdr=true) or assume SDR range.
    // Static TextOverlay natively supports HDR (OverlayShaderProgram.HDR_TYPE_TEXT); SDR BitmapOverlay does not.
    private val SDR_ONLY_VIDEO_EFFECT_TYPES = setOf("brightness", "contrast", "hsl", "lut", "image")

    data class VideoEffectSpec(
        val type: String,
        val startMs: Long? = null,
        val endMs: Long? = null,
        val left: Float = -1f, val right: Float = 1f, val bottom: Float = -1f, val top: Float = 1f,
        val scaleX: Float = 1f, val scaleY: Float = 1f, val rotationDegrees: Float = 0f,
        val width: Int = 0, val height: Int = 0, val flexibleOrientation: Boolean = false,
        val value: Float = 0f,
        val hue: Float = 0f, val saturation: Float = 0f, val lightness: Float = 0f,
        val red: Float = 1f, val green: Float = 1f, val blue: Float = 1f,
        val mode: String = "",
        val path: String = "",
        val sigma: Float = 8f, val numStdDev: Float = 2f,
        val targetFps: Float = 24f,
        val inputFps: Float = 0f,
        val text: String = "", val color: String = "#FFFFFF", val backgroundColor: String = "",
        val sizePx: Int = 48, val bold: Boolean = false,
        val x: Float = 0f, val y: Float = 0f, val alpha: Float = 1f,
    ) {
        fun requiresSdrToneMap(): Boolean =
            type in SDR_ONLY_VIDEO_EFFECT_TYPES || (type == "filter" && mode == "inverted")

        fun isOverlay(): Boolean = type == "text" || type == "image"

        fun isActiveAt(timeMs: Long): Boolean {
            if (startMs == null && endMs == null) return true
            val s = startMs ?: 0L
            val e = endMs ?: Long.MAX_VALUE
            return timeMs in s..e
        }

        fun fingerprint(): String = toString()
    }

    data class FadeSpanSpec(val startMs: Long, val durationMs: Long, val mode: String)

    data class AudioEffectSpec(
        val type: String,
        val minSilenceMs: Long = 150L,
        val silenceRetentionRatio: Float = 0.2f,
        val maxSilenceToKeepMs: Long = 2_000L,
        val minVolumePct: Int = 10,
        val silenceThreshold: Int = 1024,
        val pitch: Float = 1f,
        val outputSampleRateHz: Int = SonicAudioProcessor.SAMPLE_RATE_NO_CHANGE,
        val mode: String = "",
        val inputChannels: Int = 2,
        val outputChannels: Int = 2,
        val matrix: List<Float> = emptyList(),
        val channels: List<Int> = emptyList(),
        val gain: Float = 1f,
        val fades: List<FadeSpanSpec> = emptyList(),
    ) {
        fun fingerprint(): String = toString()
    }

    data class SpeedSegmentSpec(val startMs: Long, val endMs: Long? = null, val speed: Float) {
        fun fingerprint(): String = toString()
    }

    // --------------------------------------------------- Helpers ----

    private fun MutableList<StudioTimelineIr.LintIssue>.err(rule: String, message: String) {
        add(StudioTimelineIr.LintIssue(severity = "error", rule = rule, message = message))
    }

    private fun JSONObject.optFloat(key: String, def: Float, minV: Float = -Float.MAX_VALUE, maxV: Float = Float.MAX_VALUE): Float {
        val raw = optDouble(key, def.toDouble())
        return (if (raw.isFinite()) raw.toFloat() else def).coerceIn(minV, maxV)
    }

    private fun JSONObject.optNonNegLong(key: String): Long? =
        if (has(key) && !isNull(key)) optLong(key, -1L).takeIf { it >= 0L } else null

    /**
     * Returns true when `inputFps / targetFps` is an integer >= 2 so Media3's official
     * `FrameDropEffect.createSimpleFrameDropEffect(inputFps, targetFps)` can be used.
     */
    internal fun shouldUseSimpleFrameDrop(inputFps: Float, targetFps: Float): Boolean {
        if (!inputFps.isFinite() || !targetFps.isFinite() || inputFps <= 0f || targetFps <= 0f) return false
        val ratio = inputFps / targetFps
        if (ratio < 1.98f) return false
        val nearest = ratio.roundToInt()
        return nearest >= 2 && abs(ratio - nearest.toFloat()) <= 0.02f
    }

    /** Returns true if any constant or segmented speed exceeds 1.01x (Media3 `EditedMediaItem.setFrameRate` cap). */
    internal fun hasSpeedUp(baseSpeed: Float, segments: List<SpeedSegmentSpec>): Boolean =
        baseSpeed > 1.01f || segments.any { it.speed > 1.01f }

    // --------------------------------------------------- JSON Parsers ----

    fun parseVideoEffects(
        arr: JSONArray?,
        scope: String,
        issues: MutableList<StudioTimelineIr.LintIssue>,
    ): List<VideoEffectSpec> {
        if (arr == null || arr.length() == 0) return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val type = o.optString("type", "").trim().lowercase(Locale.US)
                if (type !in SUPPORTED_VIDEO_EFFECT_TYPES) {
                    issues.err("unsupported-video-effect", "$scope[$i] 不支持的 Media3 视频特效：'$type'。")
                    continue
                }
                val startMs = o.optNonNegLong("startMs")
                val endMs = o.optNonNegLong("endMs")
                if (startMs != null && endMs != null && endMs <= startMs) {
                    issues.err("invalid-effect-range", "$scope[$i]($type) 区间无效：startMs($startMs) >= endMs($endMs)。")
                    continue
                }
                if ((startMs != null || endMs != null) && type in UNWRAPPABLE_BY_TIMESTAMP) {
                    issues.err("invalid-timestamp-wrapper", "$scope[$i]($type) 改变尺寸或抽帧，不支持 startMs/endMs 区间包装。")
                    continue
                }
                val left = o.optFloat("left", -1f, -1f, 1f)
                val right = o.optFloat("right", 1f, -1f, 1f)
                val bottom = o.optFloat("bottom", -1f, -1f, 1f)
                val top = o.optFloat("top", 1f, -1f, 1f)
                if (type == "crop" && (right <= left || top <= bottom)) {
                    issues.err("invalid-crop-bounds", "$scope[$i](crop) 需要 -1 <= left < right <= 1 且 -1 <= bottom < top <= 1。")
                    continue
                }
                val path = o.optString("path", "").trim()
                if ((type == "lut" || type == "image") && path.isEmpty()) {
                    issues.err("missing-effect-path", "$scope[$i]($type) 缺少 path 文件路径。")
                    continue
                }
                val text = o.optString("text", "")
                if (type == "text" && text.isBlank()) {
                    issues.err("missing-effect-text", "$scope[$i](text) 缺少 text 文本内容。")
                    continue
                }
                val mode = o.optString("mode", "").trim().lowercase(Locale.US)
                if (type == "filter" && mode != "grayscale" && mode != "inverted") {
                    issues.err("invalid-filter-mode", "$scope[$i](filter) 的 mode 无效：'$mode'（支持 grayscale / inverted）。")
                    continue
                }
                val w = o.optInt("width", 0)
                val h = o.optInt("height", 0)
                if (type == "lanczos" && (w <= 0 || h <= 0)) {
                    issues.err("invalid-lanczos-size", "$scope[$i](lanczos) 需要正整数 width 与 height。")
                    continue
                }
                val scaleMin = 0.05f
                val scaleMax = if (type == "blur_bg") 1.0f else 8.0f
                val scaleDef = if (type == "blur_bg") 0.75f else 1.0f
                val valDef = if (type == "alpha") 1f else 0f
                val value = when (type) {
                    "brightness", "contrast" -> o.optFloat("value", valDef, -1f, 1f)
                    "alpha" -> o.optFloat("value", valDef, 0f, 1f)
                    else -> o.optFloat("value", valDef)
                }
                add(
                    VideoEffectSpec(
                        type = type, startMs = startMs, endMs = endMs,
                        left = left, right = right, bottom = bottom, top = top,
                        scaleX = o.optFloat("scaleX", scaleDef, scaleMin, scaleMax),
                        scaleY = o.optFloat("scaleY", scaleDef, scaleMin, scaleMax),
                        rotationDegrees = o.optFloat("rotationDegrees", 0f),
                        width = w.coerceIn(0, 4096), height = h.coerceIn(0, 4096),
                        flexibleOrientation = o.optBoolean("flexibleOrientation", false),
                        value = value,
                        hue = o.optFloat("hue", 0f),
                        saturation = o.optFloat("saturation", 0f, -100f, 100f),
                        lightness = o.optFloat("lightness", 0f, -100f, 100f),
                        red = o.optFloat("red", 1f, 0f, 4f),
                        green = o.optFloat("green", 1f, 0f, 4f),
                        blue = o.optFloat("blue", 1f, 0f, 4f),
                        mode = mode, path = path,
                        sigma = o.optFloat("sigma", if (type == "blur_bg") 20f else 8f, 0.1f, 64f),
                        numStdDev = o.optFloat("numStdDev", 2f, 0.5f, 4f),
                        targetFps = o.optFloat("targetFps", 24f, 0.5f, 120f),
                        inputFps = o.optFloat("inputFps", 0f, 0f, 240f),
                        text = text,
                        color = o.optString("color", "#FFFFFF").trim().ifEmpty { "#FFFFFF" },
                        backgroundColor = o.optString("backgroundColor", "").trim(),
                        sizePx = o.optInt("sizePx", 48).coerceIn(10, 256),
                        bold = o.optBoolean("bold", false),
                        x = o.optFloat("x", 0f, -1f, 1f),
                        y = o.optFloat("y", 0f, -1f, 1f),
                        alpha = o.optFloat("alpha", 1f, 0f, 1f),
                    ),
                )
            }
        }
    }

    fun parseAudioEffects(
        arr: JSONArray?,
        scope: String,
        issues: MutableList<StudioTimelineIr.LintIssue>,
    ): List<AudioEffectSpec> {
        if (arr == null || arr.length() == 0) return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val type = o.optString("type", "").trim().lowercase(Locale.US)
                if (type !in SUPPORTED_AUDIO_EFFECT_TYPES) {
                    issues.err("unsupported-audio-effect", "$scope[$i] 不支持的 Media3 音频处理器：'$type'。")
                    continue
                }
                val matrix = o.optJSONArray("matrix")?.let { m ->
                    (0 until m.length()).mapNotNull { m.optDouble(it, Double.NaN).takeIf(Double::isFinite)?.toFloat() }
                }.orEmpty()
                val channels = o.optJSONArray("channels")?.let { c ->
                    (0 until c.length()).map { c.optInt(it, 0).coerceAtLeast(0) }
                }.orEmpty()
                if (type == "channel_map" && channels.isEmpty()) {
                    issues.err("missing-channel-map", "$scope[$i](channel_map) 缺少非空 channels 索引数组。")
                    continue
                }
                val mode = o.optString("mode", "stereo").trim().lowercase(Locale.US).ifEmpty { "stereo" }
                val inCh = o.optInt("inputChannels", 2).coerceIn(1, 8)
                val outCh = o.optInt("outputChannels", 2).coerceIn(1, 8)
                if (type == "channel_mix") {
                    if (mode != "mono" && mode != "stereo" && mode != "matrix") {
                        issues.err("invalid-channel-mix-mode", "$scope[$i](channel_mix) 的 mode 无效：'$mode'（支持 mono / stereo / matrix）。")
                        continue
                    }
                    if (mode == "matrix" && (matrix.size != inCh * outCh || matrix.any { it < 0f })) {
                        issues.err("invalid-channel-matrix", "$scope[$i](channel_mix) 需要长度为 ${inCh * outCh} 的非负增益矩阵。")
                        continue
                    }
                }
                if (type == "gain_curve") {
                    val rawGain = o.optDouble("gain", 1.0)
                    if (!rawGain.isFinite() || rawGain < 0.0 || rawGain > 1.0) {
                        issues.err(
                            "invalid-gain-curve",
                            "$scope[$i](gain_curve) 的 gain 必须在 0..1.0 范围内（Media3 GainProcessor 对 16-bit PCM 不做超 1.0 限幅）；如需放大音量请使用片段或音轨的 gain（0..4.0）。",
                        )
                        continue
                    }
                }
                val fades = o.optJSONArray("fades")?.let { fArr ->
                    (0 until fArr.length()).mapNotNull { k ->
                        val f = fArr.optJSONObject(k) ?: return@mapNotNull null
                        val dur = f.optLong("durationMs", 0L)
                        if (dur <= 0L) null else FadeSpanSpec(
                            startMs = f.optLong("startMs", 0L).coerceAtLeast(0L),
                            durationMs = dur,
                            mode = f.optString("mode", "in_equal_power").trim().lowercase(Locale.US),
                        )
                    }
                }.orEmpty()
                val resampleHz = if (o.has("outputSampleRateHz") && !o.isNull("outputSampleRateHz")) {
                    o.optInt("outputSampleRateHz", SonicAudioProcessor.SAMPLE_RATE_NO_CHANGE).coerceIn(8_000, 192_000)
                } else {
                    SonicAudioProcessor.SAMPLE_RATE_NO_CHANGE
                }
                add(
                    AudioEffectSpec(
                        type = type,
                        minSilenceMs = o.optLong("minSilenceMs", 150L).coerceIn(20L, 10_000L),
                        silenceRetentionRatio = o.optFloat("silenceRetentionRatio", 0.2f, 0f, 1f),
                        maxSilenceToKeepMs = o.optLong("maxSilenceToKeepMs", 2_000L).coerceIn(0L, 30_000L),
                        minVolumePct = o.optInt("minVolumePct", 10).coerceIn(0, 100),
                        silenceThreshold = o.optInt("silenceThreshold", 1024).coerceIn(1, 32767),
                        pitch = o.optFloat("pitch", 1f, 0.25f, 4f),
                        outputSampleRateHz = resampleHz,
                        mode = mode,
                        inputChannels = inCh, outputChannels = outCh,
                        matrix = matrix, channels = channels,
                        gain = o.optFloat("gain", 1f, 0f, 1f),
                        fades = fades,
                    ),
                )
            }
        }
    }

    fun parseSpeedSegments(
        arr: JSONArray?,
        scope: String,
        issues: MutableList<StudioTimelineIr.LintIssue>,
    ): List<SpeedSegmentSpec> {
        if (arr == null || arr.length() == 0) return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val startMs = o.optLong("startMs", -1L)
                val endMs = if (o.has("endMs") && !o.isNull("endMs")) o.optLong("endMs", -1L) else null
                val speed = o.optDouble("speed", Double.NaN)
                if (startMs < 0L || !speed.isFinite() || speed < 0.25 || speed > 8.0 || (endMs != null && endMs <= startMs)) {
                    issues.err("invalid-speed-segment", "$scope[$i] 变速段无效（需要 0 <= startMs < endMs 且 speed 在 0.25..8.0）。")
                    continue
                }
                add(SpeedSegmentSpec(startMs = startMs, endMs = endMs, speed = speed.toFloat()))
            }
        }.sortedBy { it.startMs }
    }

    // --------------------------------------------------- Official SpeedProvider ----

    /** Builds a strictly-monotonic Media3 [SpeedProvider]; returns `null` when speed is uniformly 1.0x. */
    fun buildSpeedProvider(baseSpeed: Float, segments: List<SpeedSegmentSpec>): SpeedProvider? {
        val base = baseSpeed.coerceIn(0.25f, 8f)
        if (segments.isEmpty()) {
            if (abs(base - 1f) <= 0.01f) return null
            return object : SpeedProvider {
                override fun getSpeed(timeUs: Long): Float = base
                override fun getNextSpeedChangeTimeUs(timeUs: Long): Long = C.TIME_UNSET
            }
        }
        val sorted = segments.sortedBy { it.startMs }
        val pts = sortedSetOf(0L).apply {
            for (seg in sorted) {
                add(seg.startMs.coerceAtLeast(0L) * 1000L)
                seg.endMs?.takeIf { it > seg.startMs }?.let { add(it * 1000L) }
            }
        }.toList()
        val changeTimes = ArrayList<Long>(pts.size)
        val changeSpeeds = ArrayList<Float>(pts.size)
        for (tUs in pts) {
            var s = base
            for (seg in sorted) {
                val endUs = seg.endMs?.let { it * 1000L } ?: Long.MAX_VALUE
                if (tUs in (seg.startMs * 1000L) until endUs) s = seg.speed.coerceIn(0.25f, 8f)
            }
            if (changeSpeeds.isEmpty() || abs(changeSpeeds.last() - s) > 1e-4f) {
                changeTimes.add(tUs)
                changeSpeeds.add(s)
            }
        }
        if (changeSpeeds.size == 1 && abs(changeSpeeds[0] - 1f) <= 0.01f) return null
        val timesArr = changeTimes.toLongArray()
        val speedsArr = changeSpeeds.toFloatArray()
        return object : SpeedProvider {
            override fun getSpeed(timeUs: Long): Float {
                val t = timeUs.coerceAtLeast(0L)
                var idx = timesArr.binarySearch(t)
                if (idx < 0) idx = (-idx - 2).coerceAtLeast(0)
                return speedsArr[idx]
            }

            override fun getNextSpeedChangeTimeUs(timeUs: Long): Long {
                val t = timeUs.coerceAtLeast(0L)
                val idx = timesArr.binarySearch(t)
                val nextIdx = if (idx >= 0) idx + 1 else -idx - 1
                return if (nextIdx < timesArr.size) timesArr[nextIdx] else C.TIME_UNSET
            }
        }
    }

    /** Delegates exact duration mapping directly to Media3's official [SpeedProviderUtil]. */
    fun computeSpeedMappedDurationMs(
        rawDurationMs: Long,
        baseSpeed: Float,
        segments: List<SpeedSegmentSpec>,
    ): Long {
        if (rawDurationMs <= 0L) return 0L
        val provider = buildSpeedProvider(baseSpeed, segments) ?: return rawDurationMs
        val mappedUs = SpeedProviderUtil.getDurationAfterSpeedProviderApplied(provider, rawDurationMs * 1000L)
        return ((mappedUs + 500L) / 1000L).coerceAtLeast(1L)
    }

    /** Maps a clip-local output timestamp back to source media ms via official [SpeedProviderUtil.SpeedProviderMapper]. */
    fun mapOutputTimeToSourceMs(
        outputLocalMs: Long,
        baseSpeed: Float,
        segments: List<SpeedSegmentSpec>,
    ): Long {
        val safeMs = outputLocalMs.coerceAtLeast(0L)
        val provider = buildSpeedProvider(baseSpeed, segments) ?: return safeMs
        return SpeedProviderUtil.SpeedProviderMapper(provider).getOriginalTimeUs(safeMs * 1000L) / 1000L
    }

    // --------------------------------------------------- Official Media3 GPU Effects ----

    /**
     * Converts [VideoEffectSpec] list directly into official Media3 1.11.1 [Effect] instances.
     *
     * @param sourceFps Probed source frame rate so exact integer divisors use `FrameDropEffect.createSimpleFrameDropEffect`.
     * @param activeAtMs When non-null (single-frame `FrameExtractor` still), evaluates `startMs`/`endMs`
     *   against the timeline timestamp directly without `TimestampWrapper` PTS mismatch.
     */
    fun buildVideoEffects(
        context: Context,
        specs: List<VideoEffectSpec>,
        baseDir: File?,
        sourceFps: Float = 0f,
        activeAtMs: Long? = null,
    ): List<Effect> {
        if (specs.isEmpty()) return emptyList()
        val effects = ArrayList<Effect>(specs.size)
        val pendingUntimedOverlays = ArrayList<TextureOverlay>()
        fun flushOverlays() {
            if (pendingUntimedOverlays.isNotEmpty()) {
                effects.add(OverlayEffect(ArrayList(pendingUntimedOverlays)))
                pendingUntimedOverlays.clear()
            }
        }

        for (spec in specs) {
            if (activeAtMs != null && !spec.isActiveAt(activeAtMs)) continue
            val isTimed = activeAtMs == null && (spec.startMs != null || spec.endMs != null)
            val startUs = (spec.startMs ?: 0L).coerceAtLeast(0L) * 1000L
            val endUs = spec.endMs?.let { it * 1000L } ?: Long.MAX_VALUE
            if (isTimed && endUs <= startUs) continue

            if (spec.isOverlay()) {
                val overlay = buildTextureOverlay(context, spec, baseDir)
                if (isTimed) {
                    flushOverlays()
                    effects.add(TimestampWrapper(OverlayEffect(listOf(overlay)), startUs, endUs))
                } else {
                    if (pendingUntimedOverlays.size >= MAX_SDR_OVERLAYS_PER_EFFECT) flushOverlays()
                    pendingUntimedOverlays.add(overlay)
                }
                continue
            }
            flushOverlays()

            val glEffect: GlEffect = when (spec.type) {
                "crop" -> Crop(spec.left, spec.right, spec.bottom, spec.top)
                "scale_rotate" -> ScaleAndRotateTransformation.Builder()
                    .setScale(spec.scaleX, spec.scaleY)
                    .setRotationDegrees(spec.rotationDegrees)
                    .build()
                "lanczos" -> if (spec.flexibleOrientation) {
                    LanczosResample.scaleToFitWithFlexibleOrientation(spec.width, spec.height)
                } else {
                    LanczosResample.scaleToFit(spec.width, spec.height)
                }
                "brightness" -> Brightness(spec.value)
                "contrast" -> Contrast(spec.value)
                "hsl" -> HslAdjustment.Builder()
                    .adjustHue(spec.hue)
                    .adjustSaturation(spec.saturation)
                    .adjustLightness(spec.lightness)
                    .build()
                "rgb" -> RgbAdjustment.Builder()
                    .setRedScale(spec.red)
                    .setGreenScale(spec.green)
                    .setBlueScale(spec.blue)
                    .build()
                "filter" -> if (spec.mode == "inverted") RgbFilter.createInvertedFilter() else RgbFilter.createGrayscaleFilter()
                "lut" -> buildSingleColorLut(context, spec.path, baseDir)
                "blur" -> GaussianBlur(spec.sigma, spec.numStdDev)
                "blur_bg" -> GaussianBlurWithFrameOverlaid(spec.sigma, spec.numStdDev, spec.scaleX, spec.scaleY)
                "alpha" -> AlphaScale(spec.value)
                "fps" -> {
                    val effInFps = if (spec.inputFps > 0f) spec.inputFps else sourceFps
                    if (shouldUseSimpleFrameDrop(effInFps, spec.targetFps)) {
                        FrameDropEffect.createSimpleFrameDropEffect(effInFps, spec.targetFps)
                    } else {
                        FrameDropEffect.createDefaultFrameDropEffect(spec.targetFps)
                    }
                }
                else -> continue
            }
            effects.add(if (isTimed) TimestampWrapper(glEffect, startUs, endUs) else glEffect)
        }
        flushOverlays()
        return effects
    }

    private fun buildTextureOverlay(
        context: Context,
        spec: VideoEffectSpec,
        baseDir: File?,
    ): TextureOverlay {
        val settings = StaticOverlaySettings.Builder()
            .setBackgroundFrameAnchor(spec.x.coerceIn(-1f, 1f), spec.y.coerceIn(-1f, 1f))
            .setOverlayFrameAnchor(0f, 0f)
            .setScale(spec.scaleX, spec.scaleY)
            .setRotationDegrees(spec.rotationDegrees)
            .setAlphaScale(spec.alpha.coerceIn(0f, 1f))
            .build()
        if (spec.type == "image") {
            val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, spec.path)
            val sourceSpec = uri.path?.takeIf { uri.scheme == "file" && !uri.path.isNullOrBlank() } ?: uri.toString()
            val bmp = runCatching {
                MediaPathResolver.decodeBitmap(
                    context = context,
                    rawSource = sourceSpec,
                    maxSide = 4096,
                    allowHardware = false,
                )
            }.getOrNull() ?: throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "无法解码叠加图片：${spec.path}"),
            )
            return BitmapOverlay.createStaticBitmapOverlay(bmp, settings)
        }
        val span = SpannableString(spec.text)
        span.setSpan(ForegroundColorSpan(StudioTimelineIr.parseColorArgb(spec.color, 0xFFFFFFFF.toInt())), 0, span.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        span.setSpan(AbsoluteSizeSpan(spec.sizePx, false), 0, span.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (spec.bold) span.setSpan(StyleSpan(Typeface.BOLD), 0, span.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (spec.backgroundColor.isNotBlank()) {
            val bg = StudioTimelineIr.parseColorArgb(spec.backgroundColor, 0)
            if (bg != 0) span.setSpan(BackgroundColorSpan(bg), 0, span.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return TextOverlay.createStaticTextOverlay(span, settings)
    }

    private fun buildSingleColorLut(context: Context, path: String, baseDir: File?): GlEffect {
        val uri = StudioSmartPlanner.resolveMediaUri(context, baseDir, path)
        if (path.lowercase(Locale.US).endsWith(".cube")) {
            val text = if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                File(requireNotNull(uri.path)).readText(Charsets.UTF_8)
            } else {
                context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: throw DeviceActionException(DeviceDenial(DeviceDenial.NOT_FOUND, "无法读取 3D LUT 文件：$path"))
            }
            return SingleColorLut.createFromCube(parseAdobeCubeLut(text))
        }
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val bmp = if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
            BitmapFactory.decodeFile(MediaPathResolver.resolveExistingFile(context, requireNotNull(uri.path)).absolutePath, opts)
        } else {
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        } ?: throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "无法解码 LUT 图片：$path"))
        val argb = if (bmp.config == Bitmap.Config.ARGB_8888) bmp else bmp.copy(Bitmap.Config.ARGB_8888, false)
        if (argb.width !in 2..65 || argb.width * argb.width != argb.height) {
            throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.BAD_REQUEST,
                    "Media3 SingleColorLut 图片必须为 N × N²（实测 ${argb.width}×${argb.height}），或直接传入 .cube 3D LUT。",
                ),
            )
        }
        return SingleColorLut.createFromBitmap(argb)
    }

    /**
     * Parses a standard Adobe `.cube` 3D LUT (`LUT_3D_SIZE N`, R-fastest -> G -> B-slowest) directly
     * into Media3 `SingleColorLut.createFromCube(cube[r][g][b])` layout without altering cube precision.
     */
    internal fun parseAdobeCubeLut(content: String): Array<Array<IntArray>> {
        var size = -1
        var saw1D = false
        val ws = Regex("""\s+""")
        val triplets = ArrayList<Int>(4096)
        for (raw in content.lineSequence()) {
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) continue
            val parts = line.split(ws)
            when (parts[0].uppercase(Locale.US)) {
                "LUT_3D_SIZE" -> { size = parts.getOrNull(1)?.toIntOrNull() ?: -1; continue }
                "LUT_1D_SIZE" -> { saw1D = true; continue }
                "TITLE", "DOMAIN_MIN", "DOMAIN_MAX" -> continue
            }
            if (parts.size < 3) continue
            val r = parts[0].toFloatOrNull() ?: continue
            val g = parts[1].toFloatOrNull() ?: continue
            val b = parts[2].toFloatOrNull() ?: continue
            val ri = (r.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
            val gi = (g.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
            val bi = (b.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
            triplets.add((0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi)
        }
        if (size == -1 && saw1D) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "仅支持 3D LUT（LUT_3D_SIZE），不支持 1D LUT。"))
        }
        if (size !in 2..65) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, ".cube 缺少有效 LUT_3D_SIZE（支持 2..65，实测 $size）。"))
        }
        val expected = size * size * size
        if (triplets.size != expected) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, ".cube LUT 数据行数不匹配：期望 $expected，实际 ${triplets.size}。"))
        }
        val cube = Array(size) { Array(size) { IntArray(size) } }
        var idx = 0
        for (b in 0 until size) {
            for (g in 0 until size) {
                for (r in 0 until size) {
                    cube[r][g][b] = triplets[idx++]
                }
            }
        }
        return cube
    }

    // --------------------------------------------------- Official Media3 Audio Processors ----

    /** Directly instantiates official Media3 1.11.1 audio processors (zero custom DSP or matrices). */
    fun buildAudioProcessors(specs: List<AudioEffectSpec>): List<AudioProcessor> {
        if (specs.isEmpty()) return emptyList()
        return buildList(specs.size) {
            for (spec in specs) {
                when (spec.type) {
                    "skip_silence" -> add(
                        SilenceSkippingAudioProcessor(
                            spec.minSilenceMs * 1000L,
                            spec.silenceRetentionRatio,
                            spec.maxSilenceToKeepMs * 1000L,
                            spec.minVolumePct,
                            spec.silenceThreshold.coerceIn(1, 32767).toShort(),
                        ).apply { setEnabled(true) },
                    )
                    "pitch" -> add(
                        SonicAudioProcessor().apply {
                            setPitch(spec.pitch)
                            if (spec.outputSampleRateHz != SonicAudioProcessor.SAMPLE_RATE_NO_CHANGE) {
                                setOutputSampleRateHz(spec.outputSampleRateHz)
                            }
                        },
                    )
                    "channel_mix" -> add(buildChannelMixingProcessor(spec))
                    "channel_map" -> if (spec.channels.isNotEmpty()) {
                        add(ChannelMappingAudioProcessor().apply { setChannelMap(ImmutableIntArray.copyOf(spec.channels)) })
                    }
                    "gain_curve" -> addAll(buildGainCurveProcessors(spec))
                }
            }
        }
    }

    private fun buildChannelMixingProcessor(spec: AudioEffectSpec): ChannelMixingAudioProcessor {
        val mixer = ChannelMixingAudioProcessor()
        when (spec.mode) {
            "mono" -> for (inCh in 1..6) mixer.putChannelMixingMatrix(ChannelMixingMatrix.createForConstantPower(inCh, 1))
            "matrix" -> if (spec.matrix.size == spec.inputChannels * spec.outputChannels) {
                val coeffs = FloatArray(spec.matrix.size) { spec.matrix[it].coerceAtLeast(0f) }
                mixer.putChannelMixingMatrix(ChannelMixingMatrix(spec.inputChannels, spec.outputChannels, coeffs))
            }
            else -> for (inCh in 1..6) mixer.putChannelMixingMatrix(ChannelMixingMatrix.createForConstantPower(inCh, 2))
        }
        return mixer
    }

    /**
     * Media3's official DefaultGainProvider.FADE_* constants ramp across [0, 1].
     * When baseGain is in (0, 1) with fades, chain a unity-gain fade processor followed by a
     * constant baseGain processor so fade endpoints match baseGain with zero volume jump and
     * zero custom FadeProvider math.
     */
    private fun buildGainCurveProcessors(spec: AudioEffectSpec): List<GainProcessor> {
        val baseGain = spec.gain.coerceIn(0f, 1f)
        val validFades = spec.fades.filter { it.durationMs * 1000L > 1L }
        if (validFades.isEmpty() || baseGain == 0f) {
            return listOf(GainProcessor(DefaultGainProvider.Builder(baseGain).build()))
        }
        val fadeBuilder = DefaultGainProvider.Builder(1f)
        for (fade in validFades) {
            val provider = when (fade.mode) {
                "in_linear" -> DefaultGainProvider.FADE_IN_LINEAR
                "out_linear" -> DefaultGainProvider.FADE_OUT_LINEAR
                "out_equal_power" -> DefaultGainProvider.FADE_OUT_EQUAL_POWER
                else -> DefaultGainProvider.FADE_IN_EQUAL_POWER
            }
            fadeBuilder.addFadeAt(fade.startMs.coerceAtLeast(0L) * 1000L, fade.durationMs * 1000L, provider)
        }
        val fadeProcessor = GainProcessor(fadeBuilder.build())
        return if (baseGain < 1f) {
            listOf(fadeProcessor, GainProcessor(DefaultGainProvider.Builder(baseGain).build()))
        } else {
            listOf(fadeProcessor)
        }
    }
}
