package app.pi.bridge.studio

import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.HardwareRenderer
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.annotation.RequiresApi
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Zero-VSync, zero-WebView native GPU renderer for Pi Studio.
 *
 * Drives Android's built-in Skia/HWUI [HardwareRenderer] + [RenderNode] display-list hierarchy
 * directly into [MediaCodec.createInputSurface] in a tight offline loop with asynchronous
 * [MediaCodec.Callback] muxing. Eliminates Chromium IPC, VirtualDisplay, SurfaceFlinger, and
 * Choreographer VSync pacing so compatible scenes (titles, subtitles, charts, Ken Burns images,
 * transform/opacity keyframes) run straight at GPU + MediaCodec silicon throughput.
 */
object StudioNativeRenderer {

    enum class Easing(val id: String) {
        LINEAR("linear"),
        EASE_IN_CUBIC("easeInCubic"),
        EASE_OUT_CUBIC("easeOutCubic"),
        EASE_IN_OUT_CUBIC("easeInOutCubic"),
        EASE_OUT_QUART("easeOutQuart"),
        HOLD("hold");

        companion object {
            fun fromString(raw: String?): Easing = when (raw?.trim()?.lowercase(Locale.US)) {
                "easeincubic", "ease-in", "easein" -> EASE_IN_CUBIC
                "easeoutcubic", "ease-out", "easeout" -> EASE_OUT_CUBIC
                "easeinoutcubic", "ease-in-out", "easeinout" -> EASE_IN_OUT_CUBIC
                "easeoutquart" -> EASE_OUT_QUART
                "hold", "step" -> HOLD
                else -> LINEAR
            }
        }
    }

    data class Keyframe(
        val timeMs: Long,
        val value: Float,
        val easing: Easing = Easing.LINEAR,
    )

    data class LayerSpec(
        val id: String,
        val kind: String, // "rect", "text", "image"
        val width: Float,
        val height: Float,
        val x: Float = 0f,
        val y: Float = 0f,
        val scaleX: Float = 1f,
        val scaleY: Float = 1f,
        val rotationDeg: Float = 0f,
        val alpha: Float = 1f,
        val startMs: Long = 0L,
        val endMs: Long = Long.MAX_VALUE,
        val fillColor: Int = Color.WHITE,
        val gradientEndColor: Int? = null,
        val cornerRadius: Float = 0f,
        val text: String = "",
        val textSizePx: Float = 64f,
        val bold: Boolean = true,
        val textAlign: String = "center",
        val imagePath: String? = null,
        val animX: List<Keyframe> = emptyList(),
        val animY: List<Keyframe> = emptyList(),
        val animScaleX: List<Keyframe> = emptyList(),
        val animScaleY: List<Keyframe> = emptyList(),
        val animRotation: List<Keyframe> = emptyList(),
        val animAlpha: List<Keyframe> = emptyList(),
    )

    data class NativeSceneSpec(
        val width: Int,
        val height: Int,
        val fps: Int,
        val durationMs: Long,
        val bitrateBps: Int = 4_000_000,
        val mimeType: String = MediaFormat.MIMETYPE_VIDEO_AVC,
        val backgroundColor: Int = Color.BLACK,
        val iFrameIntervalSec: Int = 2,
        val enableOperatingRate: Boolean = true,
        val layers: List<LayerSpec> = emptyList(),
    ) {
        val totalFrames: Int
            get() = max(1, ((durationMs.toDouble() / 1000.0) * fps).roundToInt())
    }

    data class RenderResult(
        val outputPath: String,
        val width: Int,
        val height: Int,
        val fps: Int,
        val frames: Int,
        val totalMs: Long,
        val renderFps: Double,
        val avgFrameMs: Double,
        val bytes: Long,
        val operatingRateApplied: Boolean,
        val encoderName: String,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("ok", true)
            .put("engine", "native_hardware_renderer")
            .put("outputPath", outputPath)
            .put("width", width)
            .put("height", height)
            .put("fps", fps)
            .put("frames", frames)
            .put("totalMs", totalMs)
            .put("renderFps", ((renderFps * 100.0).roundToInt() / 100.0))
            .put("avgFrameMs", ((avgFrameMs * 100.0).roundToInt() / 100.0))
            .put("bytes", bytes)
            .put("operatingRateApplied", operatingRateApplied)
            .put("encoderName", encoderName)
    }

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    fun evalEasing(easing: Easing, t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return when (easing) {
            Easing.LINEAR -> x
            Easing.EASE_IN_CUBIC -> x * x * x
            Easing.EASE_OUT_CUBIC -> {
                val inv = 1f - x
                1f - inv * inv * inv
            }
            Easing.EASE_IN_OUT_CUBIC -> if (x < 0.5f) {
                4f * x * x * x
            } else {
                1f - (-2f * x + 2f).pow(3) / 2f
            }
            Easing.EASE_OUT_QUART -> {
                val inv = 1f - x
                1f - inv * inv * inv * inv
            }
            Easing.HOLD -> 0f
        }
    }

    /** Zero-allocation keyframe interpolation over a time-sorted [keyframes] list. */
    fun sampleTrack(keyframes: List<Keyframe>, timeMs: Long, defaultValue: Float): Float {
        val size = keyframes.size
        if (size == 0) return defaultValue
        val first = keyframes[0]
        if (size == 1 || timeMs <= first.timeMs) return first.value
        val last = keyframes[size - 1]
        if (timeMs >= last.timeMs) return last.value
        for (i in 0 until size - 1) {
            val a = keyframes[i]
            val b = keyframes[i + 1]
            if (timeMs <= b.timeMs) {
                val span = b.timeMs - a.timeMs
                if (span <= 0L) return b.value
                val linearT = (timeMs - a.timeMs).toFloat() / span.toFloat()
                val eased = evalEasing(a.easing, linearT)
                return a.value + (b.value - a.value) * eased
            }
        }
        return last.value
    }

    /** Deterministic PTS in nanoseconds matching MediaCodec monotonic expectations. */
    fun framePtsNs(frameIndex: Int, fps: Int): Long {
        val safeFps = fps.coerceAtLeast(1).toLong()
        return (frameIndex.toLong() * 1_000_000_000L) / safeFps
    }

    /** Deterministic PTS in microseconds for MediaMuxer. */
    fun framePtsUs(frameIndex: Int, fps: Int): Long {
        val safeFps = fps.coerceAtLeast(1).toLong()
        return (frameIndex.toLong() * 1_000_000L) / safeFps
    }

    fun parseSceneJson(json: JSONObject): NativeSceneSpec {
        val width = alignEven(json.optInt("width", 1920).coerceIn(128, 4096))
        val height = alignEven(json.optInt("height", 1080).coerceIn(128, 4096))
        val fps = json.optInt("fps", 30).coerceIn(1, 240)
        val durationMs = json.optLong("durationMs", 3000L).coerceIn(100L, 600_000L)
        val bitrateBps = json.optInt("bitrateBps", 4_000_000).coerceIn(200_000, 120_000_000)
        val rawMime = json.optString("mimeType", MediaFormat.MIMETYPE_VIDEO_AVC).trim().lowercase(Locale.US)
        val mimeType = when (rawMime) {
            "hevc", "h265", "h.265", MediaFormat.MIMETYPE_VIDEO_HEVC -> MediaFormat.MIMETYPE_VIDEO_HEVC
            else -> MediaFormat.MIMETYPE_VIDEO_AVC
        }
        val bg = parseColorOrDefault(json.optString("backgroundColor", "#000000"), Color.BLACK)
        val iFrameSec = json.optInt("iFrameIntervalSec", 2).coerceIn(1, 10)
        val opRate = json.optBoolean("enableOperatingRate", true)
        val layersArr = json.optJSONArray("layers") ?: JSONArray()
        val layers = ArrayList<LayerSpec>(layersArr.length())
        for (i in 0 until layersArr.length()) {
            val obj = layersArr.optJSONObject(i) ?: continue
            layers.add(
                LayerSpec(
                    id = obj.optString("id", "layer_$i"),
                    kind = obj.optString("kind", "rect").trim().lowercase(Locale.US),
                    width = obj.optDouble("width", width.toDouble()).toFloat().coerceAtLeast(1f),
                    height = obj.optDouble("height", height.toDouble()).toFloat().coerceAtLeast(1f),
                    x = obj.optDouble("x", 0.0).toFloat(),
                    y = obj.optDouble("y", 0.0).toFloat(),
                    scaleX = obj.optDouble("scaleX", 1.0).toFloat(),
                    scaleY = obj.optDouble("scaleY", 1.0).toFloat(),
                    rotationDeg = obj.optDouble("rotationDeg", 0.0).toFloat(),
                    alpha = obj.optDouble("alpha", 1.0).toFloat().coerceIn(0f, 1f),
                    startMs = obj.optLong("startMs", 0L).coerceAtLeast(0L),
                    endMs = if (obj.has("endMs") && !obj.isNull("endMs")) obj.optLong("endMs", durationMs) else Long.MAX_VALUE,
                    fillColor = parseColorOrDefault(obj.optString("fillColor", "#FFFFFF"), Color.WHITE),
                    gradientEndColor = obj.optString("gradientEndColor", "").takeIf { it.isNotBlank() }?.let {
                        parseColorOrDefault(it, Color.TRANSPARENT)
                    },
                    cornerRadius = obj.optDouble("cornerRadius", 0.0).toFloat().coerceAtLeast(0f),
                    text = obj.optString("text", ""),
                    textSizePx = obj.optDouble("textSizePx", 64.0).toFloat().coerceIn(8f, 512f),
                    bold = obj.optBoolean("bold", true),
                    textAlign = obj.optString("textAlign", "center"),
                    imagePath = obj.optString("imagePath", "").takeIf { it.isNotBlank() },
                    animX = parseKeyframes(obj.optJSONArray("animX")),
                    animY = parseKeyframes(obj.optJSONArray("animY")),
                    animScaleX = parseKeyframes(obj.optJSONArray("animScaleX")),
                    animScaleY = parseKeyframes(obj.optJSONArray("animScaleY")),
                    animRotation = parseKeyframes(obj.optJSONArray("animRotation")),
                    animAlpha = parseKeyframes(obj.optJSONArray("animAlpha")),
                ),
            )
        }
        return NativeSceneSpec(
            width = width,
            height = height,
            fps = fps,
            durationMs = durationMs,
            bitrateBps = bitrateBps,
            mimeType = mimeType,
            backgroundColor = bg,
            iFrameIntervalSec = iFrameSec,
            enableOperatingRate = opRate,
            layers = layers,
        )
    }

    private fun parseKeyframes(arr: JSONArray?): List<Keyframe> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<Keyframe>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                Keyframe(
                    timeMs = o.optLong("timeMs", 0L).coerceAtLeast(0L),
                    value = o.optDouble("value", 0.0).toFloat(),
                    easing = Easing.fromString(o.optString("easing", "linear")),
                ),
            )
        }
        out.sortBy { it.timeMs }
        return out
    }

    private fun parseColorOrDefault(raw: String, defaultColor: Int): Int {
        val clean = raw.trim()
        if (clean.isEmpty()) return defaultColor
        return runCatching { Color.parseColor(clean) }.getOrDefault(defaultColor)
    }

    private fun alignEven(v: Int): Int = if ((v and 1) != 0) v + 1 else v

    /** Built-in 1080p/30fps 10s (300 frames) title + card motion benchmark for silicon ceiling verification. */
    fun buildBenchmarkScene(
        width: Int = 1920,
        height: Int = 1080,
        fps: Int = 30,
        durationMs: Long = 10_000L,
        enableOperatingRate: Boolean = true,
    ): NativeSceneSpec {
        val w = alignEven(width.coerceIn(128, 4096))
        val h = alignEven(height.coerceIn(128, 4096))
        val cardW = (w * 0.72f)
        val cardH = (h * 0.34f)
        val cardX = (w - cardW) * 0.5f
        val cardY = (h - cardH) * 0.5f
        return NativeSceneSpec(
            width = w,
            height = h,
            fps = fps.coerceIn(1, 240),
            durationMs = durationMs.coerceIn(100L, 120_000L),
            bitrateBps = 4_000_000,
            backgroundColor = Color.rgb(14, 17, 23),
            enableOperatingRate = enableOperatingRate,
            layers = listOf(
                LayerSpec(
                    id = "bg_card",
                    kind = "rect",
                    width = cardW,
                    height = cardH,
                    x = cardX,
                    y = cardY,
                    fillColor = Color.rgb(30, 41, 59),
                    gradientEndColor = Color.rgb(51, 65, 85),
                    cornerRadius = 32f,
                    animScaleX = listOf(
                        Keyframe(0L, 0.88f, Easing.EASE_OUT_CUBIC),
                        Keyframe(1200L, 1.0f, Easing.LINEAR),
                        Keyframe(durationMs, 1.04f, Easing.LINEAR),
                    ),
                    animScaleY = listOf(
                        Keyframe(0L, 0.88f, Easing.EASE_OUT_CUBIC),
                        Keyframe(1200L, 1.0f, Easing.LINEAR),
                        Keyframe(durationMs, 1.04f, Easing.LINEAR),
                    ),
                    animAlpha = listOf(
                        Keyframe(0L, 0f, Easing.EASE_OUT_CUBIC),
                        Keyframe(500L, 1f, Easing.LINEAR),
                    ),
                ),
                LayerSpec(
                    id = "title_text",
                    kind = "text",
                    width = cardW * 0.9f,
                    height = cardH * 0.7f,
                    x = cardX + cardW * 0.05f,
                    y = cardY + cardH * 0.15f,
                    fillColor = Color.WHITE,
                    text = "Pi Studio Native HardwareRenderer",
                    textSizePx = max(36f, h * 0.06f),
                    bold = true,
                    animY = listOf(
                        Keyframe(0L, cardY + cardH * 0.25f, Easing.EASE_OUT_QUART),
                        Keyframe(900L, cardY + cardH * 0.15f, Easing.LINEAR),
                    ),
                    animAlpha = listOf(
                        Keyframe(0L, 0f, Easing.EASE_OUT_CUBIC),
                        Keyframe(700L, 1f, Easing.LINEAR),
                    ),
                ),
            ),
        )
    }

    /**
     * Renders [spec] straight into [outFile] using zero-VSync [HardwareRenderer] + [RenderNode]
     * piped into [MediaCodec.createInputSurface] with asynchronous muxing.
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    fun renderToMp4(spec: NativeSceneSpec, outFile: File): RenderResult {
        val width = alignEven(spec.width.coerceIn(128, 4096))
        val height = alignEven(spec.height.coerceIn(128, 4096))
        val fps = spec.fps.coerceIn(1, 240)
        val totalFrames = spec.totalFrames
        outFile.parentFile?.mkdirs()
        if (outFile.exists()) outFile.delete()

        val codec = MediaCodec.createEncoderByType(spec.mimeType)
        val encoderName = runCatching { codec.name }.getOrDefault("unknown")
        var operatingRateApplied = false
        val format = MediaFormat.createVideoFormat(spec.mimeType, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, spec.bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, spec.iFrameIntervalSec)
            if (spec.enableOperatingRate) {
                setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
        }
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            operatingRateApplied = spec.enableOperatingRate
        } catch (_: Throwable) {
            if (!spec.enableOperatingRate) {
                codec.release()
                throw IllegalStateException("MediaCodec configure failed for ${spec.mimeType} ${width}x${height}")
            }
            val fallbackFormat = MediaFormat.createVideoFormat(spec.mimeType, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, spec.bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, spec.iFrameIntervalSec)
            }
            codec.configure(fallbackFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }

        val drainThread = HandlerThread("PiNativeEncDrain", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        val drainHandler = Handler(drainThread.looper)
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val eosLatch = CountDownLatch(1)
        val codecError = AtomicReference<Throwable?>(null)
        var trackIndex = -1
        var muxerStarted = false

        codec.setCallback(
            object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(mc: MediaCodec, index: Int) = Unit

                override fun onOutputBufferAvailable(
                    mc: MediaCodec,
                    index: Int,
                    info: MediaCodec.BufferInfo,
                ) {
                    try {
                        val outBuf = mc.getOutputBuffer(index)
                        if (outBuf != null && info.size > 0 && muxerStarted) {
                            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                muxer.writeSampleData(trackIndex, outBuf, info)
                            }
                        }
                        mc.releaseOutputBuffer(index, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            eosLatch.countDown()
                        }
                    } catch (t: Throwable) {
                        codecError.compareAndSet(null, t)
                        eosLatch.countDown()
                    }
                }

                override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) {
                    codecError.compareAndSet(null, e)
                    eosLatch.countDown()
                }

                override fun onOutputFormatChanged(mc: MediaCodec, newFormat: MediaFormat) {
                    if (!muxerStarted) {
                        trackIndex = muxer.addTrack(newFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                }
            },
            drainHandler,
        )

        val inputSurface = codec.createInputSurface()
        val renderer = HardwareRenderer()
        val rootNode = RenderNode("PiNativeRoot").apply {
            setPosition(0, 0, width, height)
            clipToBounds = true
        }
        val childNodes = ArrayList<Pair<LayerSpec, RenderNode>>(spec.layers.size)
        for (layer in spec.layers) {
            val node = recordLayerNode(layer)
            childNodes.add(layer to node)
        }

        val startNs = System.nanoTime()
        try {
            renderer.setSurface(inputSurface)
            renderer.setContentRoot(rootNode)
            codec.start()

            for (i in 0 until totalFrames) {
                codecError.get()?.let { throw it }
                val timeMs = framePtsUs(i, fps) / 1000L
                val rootCanvas = rootNode.beginRecording(width, height)
                rootCanvas.drawColor(spec.backgroundColor)
                for (j in 0 until childNodes.size) {
                    val (layer, node) = childNodes[j]
                    if (timeMs < layer.startMs || timeMs > layer.endMs) continue
                    node.translationX = sampleTrack(layer.animX, timeMs, layer.x)
                    node.translationY = sampleTrack(layer.animY, timeMs, layer.y)
                    node.scaleX = sampleTrack(layer.animScaleX, timeMs, layer.scaleX)
                    node.scaleY = sampleTrack(layer.animScaleY, timeMs, layer.scaleY)
                    node.rotationZ = sampleTrack(layer.animRotation, timeMs, layer.rotationDeg)
                    node.alpha = sampleTrack(layer.animAlpha, timeMs, layer.alpha).coerceIn(0f, 1f)
                    rootCanvas.drawRenderNode(node)
                }
                rootNode.endRecording()

                val syncResult = renderer.createRenderRequest()
                    .setVsyncTime(framePtsNs(i, fps))
                    .setWaitForPresent(false)
                    .syncAndDraw()
                if (syncResult == HardwareRenderer.SYNC_CONTEXT_IS_STOPPED) {
                    break
                }
            }

            codec.signalEndOfInputStream()
            val finished = eosLatch.await(30, TimeUnit.SECONDS)
            if (!finished) {
                throw IllegalStateException("MediaCodec EOS timed out after 30s")
            }
            codecError.get()?.let { throw it }
        } finally {
            runCatching { renderer.destroy() }
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { inputSurface.release() }
            if (muxerStarted) {
                runCatching { muxer.stop() }
            }
            runCatching { muxer.release() }
            runCatching { drainThread.quitSafely() }
        }

        val elapsedNs = System.nanoTime() - startNs
        val totalMs = (elapsedNs / 1_000_000L).coerceAtLeast(1L)
        val renderFps = totalFrames.toDouble() / (elapsedNs.toDouble() / 1_000_000_000.0)
        val avgFrameMs = totalMs.toDouble() / totalFrames.toDouble()
        return RenderResult(
            outputPath = outFile.absolutePath,
            width = width,
            height = height,
            fps = fps,
            frames = totalFrames,
            totalMs = totalMs,
            renderFps = renderFps,
            avgFrameMs = avgFrameMs,
            bytes = outFile.length(),
            operatingRateApplied = operatingRateApplied,
            encoderName = encoderName,
        )
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun recordLayerNode(layer: LayerSpec): RenderNode {
        val w = max(1, layer.width.roundToInt())
        val h = max(1, layer.height.roundToInt())
        val node = RenderNode(layer.id).apply {
            setPosition(0, 0, w, h)
            pivotX = w * 0.5f
            pivotY = h * 0.5f
        }
        val canvas: Canvas = node.beginRecording(w, h)
        when (layer.kind) {
            "text" -> {
                val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = layer.fillColor
                    textSize = layer.textSizePx
                    typeface = if (layer.bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                }
                val align = when (layer.textAlign.trim().lowercase(Locale.US)) {
                    "left", "start" -> Layout.Alignment.ALIGN_NORMAL
                    "right", "end" -> Layout.Alignment.ALIGN_OPPOSITE
                    else -> Layout.Alignment.ALIGN_CENTER
                }
                val layout = StaticLayout.Builder
                    .obtain(layer.text, 0, layer.text.length, tp, w)
                    .setAlignment(align)
                    .setIncludePad(false)
                    .build()
                val dy = max(0f, (h - layout.height) * 0.5f)
                canvas.save()
                canvas.translate(0f, dy)
                layout.draw(canvas)
                canvas.restore()
            }
            "image" -> {
                val path = layer.imagePath
                val bmp = if (!path.isNullOrBlank()) {
                    runCatching { BitmapFactory.decodeFile(path) }.getOrNull()
                } else {
                    null
                }
                if (bmp != null) {
                    val dst = RectF(0f, 0f, w.toFloat(), h.toFloat())
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                    canvas.drawBitmap(bmp, null, dst, paint)
                    bmp.recycle()
                }
            }
            else -> {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    val gradEnd = layer.gradientEndColor
                    if (gradEnd != null) {
                        shader = LinearGradient(
                            0f,
                            0f,
                            w.toFloat(),
                            h.toFloat(),
                            layer.fillColor,
                            gradEnd,
                            Shader.TileMode.CLAMP,
                        )
                    } else {
                        color = layer.fillColor
                    }
                }
                val rect = RectF(0f, 0f, w.toFloat(), h.toFloat())
                if (layer.cornerRadius > 0f) {
                    canvas.drawRoundRect(rect, layer.cornerRadius, layer.cornerRadius, paint)
                } else {
                    canvas.drawRect(rect, paint)
                }
            }
        }
        node.endRecording()
        return node
    }
}
