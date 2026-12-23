package app.pi.bridge.studio

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Pi Media Architecture v4 (Streamlined Media3 + HyperFrames) — Unified Strongly-Typed
 * Intermediate Representation ([TimelineIr]) + HyperFrames HTML compiler + declarative
 * Media3 Timeline JSON parser.
 *
 * Clear separation of responsibilities:
 * - **Media3 hardware pipeline**: lossless passthrough cutting/concat, `<video>` hardware decode
 *   (trim/speed/scale), multi-track `<audio>` mixing (gain/fade/loop/duck), zero-copy WebView OES
 *   overlay, and `MediaCodec` H.264/HEVC encoding.
 * - **HyperFrames (HTML/CSS/SVG/GSAP/Lottie/WebGL + 456 offline components)**: all visual
 *   typography, captions, color looks (CSS filters/blend modes), transitions, cards, and motion.
 */
object StudioTimelineIr {

    enum class RenderTier(val id: String) {
        /** Media3 lossless stream copy / concat / remux (zero re-encode). */
        TIER_0_PASSTHROUGH("tier0_passthrough"),
        /** Media3 hardware `<video>` decode + audio mix + optional single-paint static HTML texture + MediaCodec encode. */
        TIER_1_MEDIA3_HARDWARE("tier1_media3_hardware"),
        /** Media3 hardware `<video>` decode + audio mix + deterministic zero-copy WebView OES HyperFrames overlay + MediaCodec encode. */
        TIER_2_HYPERFRAMES_OES("tier2_hyperframes_oes"),
    }

    data class NormalizedRect(
        val x: Float = 0f,
        val y: Float = 0f,
        val w: Float = 1f,
        val h: Float = 1f,
    ) {
        fun isFullFrame(): Boolean =
            abs(x) < 0.002f && abs(y) < 0.002f && abs(w - 1f) < 0.002f && abs(h - 1f) < 0.002f

        fun toJson(): JSONObject = JSONObject()
            .put("x", x.toDouble())
            .put("y", y.toDouble())
            .put("w", w.toDouble())
            .put("h", h.toDouble())
    }

    data class VideoClipIr(
        val id: String,
        val src: String,
        val isImage: Boolean = false,
        val timelineStartMs: Long = 0L,
        val hasExplicitTimelineStart: Boolean = false,
        val inMs: Long = 0L,
        val outMs: Long? = null,
        val durationMs: Long? = null,
        val hasExplicitDuration: Boolean = false,
        val speed: Float = 1f,
        val speedSegments: List<StudioMedia3Effects.SpeedSegmentSpec> = emptyList(),
        val maintainPitch: Boolean = true,
        val flattenSlowMotion: Boolean = false,
        val hasAudio: Boolean = true,
        val volume: Float = 1f,
        val fadeInMs: Long = 0L,
        val fadeOutMs: Long = 0L,
        val rect: NormalizedRect? = null,
        val zIndex: Int = 0,
        val videoEffects: List<StudioMedia3Effects.VideoEffectSpec> = emptyList(),
        val audioEffects: List<StudioMedia3Effects.AudioEffectSpec> = emptyList(),
    )

    data class AudioTrackIr(
        val id: String,
        val src: String,
        val timelineStartMs: Long = 0L,
        val inMs: Long = 0L,
        val outMs: Long? = null,
        val durationMs: Long? = null,
        val volume: Float = 1f,
        val fadeInMs: Long = 0L,
        val fadeOutMs: Long = 0L,
        val loop: Boolean = false,
        val autoDuck: Boolean = false,
        val duckDb: Double = -14.0,
        val duckWindowsMs: List<LongRange> = emptyList(),
        val audioEffects: List<StudioMedia3Effects.AudioEffectSpec> = emptyList(),
    )

    data class SceneSlotIr(
        val id: String,
        val startMs: Long,
        val durationMs: Long,
    )

    data class LintIssue(
        val severity: String,
        val rule: String,
        val message: String,
        val fix: String = "",
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("severity", severity)
            .put("rule", rule)
            .put("message", message)
            .apply { if (fix.isNotBlank()) put("fix", fix) }
    }

    data class TimelineIr(
        val compositionId: String = "root",
        val width: Int = 1080,
        val height: Int = 1920,
        val authoredWidth: Int = 1080,
        val authoredHeight: Int = 1920,
        val fps: Int = 30,
        val durationMs: Long = 3000L,
        val hasExplicitDuration: Boolean = true,
        val container: String = "mp4",
        val hasExplicitContainer: Boolean = false,
        val videoMime: String? = null,
        val audioMime: String? = null,
        val quality: String = "balanced",
        val bitrate: Int = 0,
        val audioBitrate: Int = 0,
        val targetSizeMb: Double? = null,
        val backgroundColorArgb: Int = 0xFF000000.toInt(),
        val hdrMode: String = "auto",
        val iFrameIntervalSec: Float? = null,
        val maxBFrames: Int? = null,
        val portraitEncoding: Boolean = false,
        val retainUltraHdr: Boolean = false,
        val resumeFromPath: String? = null,
        val videoClips: List<VideoClipIr> = emptyList(),
        val audioTracks: List<AudioTrackIr> = emptyList(),
        val videoEffects: List<StudioMedia3Effects.VideoEffectSpec> = emptyList(),
        val audioEffects: List<StudioMedia3Effects.AudioEffectSpec> = emptyList(),
        val assembledHtml: String? = null,
        val hasHtmlGraphics: Boolean = false,
        val htmlIsStaticPromotable: Boolean = false,
        val staticHtmlFadeInMs: Long = 0L,
        val staticHtmlFadeOutMs: Long = 0L,
        val sceneSlots: List<SceneSlotIr> = emptyList(),
        val variables: Map<String, String> = emptyMap(),
        val issues: List<LintIssue> = emptyList(),
        val sourceKind: String = "timeline",
        val hasExplicitSize: Boolean = false,
    ) {
        fun hasBlockingErrors(): Boolean = issues.any { it.severity == "error" }

        fun contentFingerprint(): String {
            val md = MessageDigest.getInstance("SHA-256")
            fun feed(s: String) = md.update(s.toByteArray(Charsets.UTF_8))
            feed("$compositionId|$width|$height|$authoredWidth|$authoredHeight|$fps|$durationMs|$container|$videoMime|$audioMime|$quality|$bitrate|$audioBitrate|$targetSizeMb|$backgroundColorArgb|$hdrMode|$iFrameIntervalSec|$maxBFrames|$portraitEncoding|$retainUltraHdr|$hasHtmlGraphics|$htmlIsStaticPromotable|$staticHtmlFadeInMs|$staticHtmlFadeOutMs|")
            for (c in videoClips) {
                feed("V:${c.id}:${c.src}:${c.isImage}:${c.timelineStartMs}:${c.inMs}:${c.outMs}:${c.durationMs}:${c.speed}:${c.maintainPitch}:${c.flattenSlowMotion}:${c.hasAudio}:${c.volume}:${c.fadeInMs}:${c.fadeOutMs}:${c.rect}:${c.zIndex}|")
                for (sp in c.speedSegments) feed("${sp.fingerprint()}|")
                for (ve in c.videoEffects) feed("${ve.fingerprint()}|")
                for (ae in c.audioEffects) feed("${ae.fingerprint()}|")
            }
            for (a in audioTracks) {
                feed("A:${a.id}:${a.src}:${a.timelineStartMs}:${a.inMs}:${a.outMs}:${a.durationMs}:${a.volume}:${a.fadeInMs}:${a.fadeOutMs}:${a.loop}:${a.autoDuck}:${a.duckDb}:${a.duckWindowsMs}|")
                for (ae in a.audioEffects) feed("${ae.fingerprint()}|")
            }
            for (ve in videoEffects) feed("G${ve.fingerprint()}|")
            for (ae in audioEffects) feed("G${ae.fingerprint()}|")
            assembledHtml?.let {
                feed("H:${it.length}:")
                md.update(it.toByteArray(Charsets.UTF_8))
                feed("|")
            }
            return md.digest().joinToString("") { "%02x".format(it) }.take(24)
        }
    }

    fun alignEven(v: Int): Int {
        val c = v.coerceIn(64, 4096)
        return if (c % 2 == 0) c else c + 1
    }

    fun normalizeVideoMime(raw: String?): String? {
        val clean = raw?.trim()?.lowercase(Locale.US).orEmpty()
        if (clean.isEmpty() || clean == "auto" || clean == "default") return null
        return when (clean) {
            "h264", "h.264", "avc", "x264", "mp4v" -> "video/avc"
            "h265", "h.265", "hevc", "x265" -> "video/hevc"
            "vp8" -> "video/x-vnd.on2.vp8"
            "vp9" -> "video/x-vnd.on2.vp9"
            "av1", "av01" -> "video/av01"
            else -> if (clean.startsWith("video/")) clean else null
        }
    }

    fun normalizeAudioMime(raw: String?): String? {
        val clean = raw?.trim()?.lowercase(Locale.US).orEmpty()
        if (clean.isEmpty() || clean == "auto" || clean == "default") return null
        return when (clean) {
            "aac", "mp4a", "m4a" -> "audio/mp4a-latm"
            "opus" -> "audio/opus"
            "vorbis", "ogg" -> "audio/vorbis"
            "flac" -> "audio/flac"
            "mp3" -> "audio/mpeg"
            else -> if (clean.startsWith("audio/")) clean else null
        }
    }

    private val PI_VARS_SCRIPT_REGEX = Regex("""<script\b[^>]*data-pi-vars="1"[^>]*>[\s\S]*?</script>""", RegexOption.IGNORE_CASE)
    private val CSS_ANIMATION_REGEX = Regex("""(?:animation(?:-name)?|transition)\s*:""", RegexOption.IGNORE_CASE)

    /**
     * Heuristic detector for Tier-1 Static-HTML GPU Promotion:
     * returns true when an HTML overlay contains NO animation/script motion and NO timed clips
     * (`data-start`), so it can be painted ONCE into the resident OES texture and composited at full hardware speed.
     */
    fun isHtmlStaticPromotable(html: String): Boolean {
        val cleaned = PI_VARS_SCRIPT_REGEX.replace(html, "")
        val low = cleaned.lowercase(Locale.US)
        if (low.contains("data-static=\"true\"") || low.contains("data-static-overlay=\"true\"")) return true
        if (low.contains("data-dynamic=\"true\"")) return false
        if (CSS_ANIMATION_REGEX.containsMatchIn(low)) return false
        val dynamicSignals = listOf(
            "<script",
            "@keyframes",
            "gsap",
            "requestanimationframe",
            "__piseek",
            "__hfseek",
            "__hyperframesseek",
            "<canvas",
            "<animate",
            "data-start=",
            "data-clip-id=",
            "data-scene-id=",
        )
        return dynamicSignals.none { low.contains(it) }
    }

    // ----------------------------------------- HyperFrames HTML Compiler ----

    /**
     * Compiles a HyperFrames HTML document into [TimelineIr].
     * Extracts `<video>` clips for Media3 hardware decoding and `<audio>` tracks for Media3 mixing,
     * while routing all HTML/CSS/SVG/GSAP/Lottie/WebGL visuals through the zero-copy WebView OES layer.
     */
    fun compileHyperFramesHtml(
        html: String,
        baseDir: File? = null,
        overrides: JSONObject? = null,
    ): TimelineIr {
        val doc: Document = Jsoup.parse(html)
        val issues = ArrayList<LintIssue>()
        val vars = parseVariables(overrides?.optJSONObject("variables") ?: overrides?.optJSONObject("vars"))

        // Inline relative <script src> and <link rel="stylesheet"> if baseDir exists
        if (baseDir != null) {
            inlineLocalAssets(doc, baseDir)
        }
        val authoredHtmlForStaticCheck = doc.outerHtml()
        if (vars.isNotEmpty()) {
            applyVariablesToElement(doc.body(), vars)
            injectVariablesIntoHead(doc, vars)
        }

        val outObjEarly = overrides?.optJSONObject("output")
        val compRoot = doc.selectFirst("[data-composition-id]") ?: doc.body()
        val htmlEl = doc.selectFirst("html")
        val compId = compRoot?.attr("data-composition-id")?.ifBlank { "root" } ?: "root"
        fun attrAcrossRoots(attrName: String): String? {
            val direct = compRoot?.attr(attrName)?.trim().orEmpty()
            if (direct.isNotEmpty()) return direct
            val bodyVal = doc.body()?.attr(attrName)?.trim().orEmpty()
            if (bodyVal.isNotEmpty()) return bodyVal
            return htmlEl?.attr(attrName)?.trim()?.takeIf { it.isNotEmpty() }
        }
        val cssInferred = inferCssCanvasSize(doc, compRoot)
        val declaredW = parsePositiveInt(attrAcrossRoots("data-width"))
        val declaredH = parsePositiveInt(attrAcrossRoots("data-height"))
        val overrideW = outObjEarly?.optInt("width", 0)?.takeIf { it > 0 }
            ?: overrides?.optInt("width", 0)?.takeIf { it > 0 }
            ?: parsePositiveInt(optNonNullString(outObjEarly, "width"))
            ?: parsePositiveInt(optNonNullString(overrides, "width"))
        val overrideH = outObjEarly?.optInt("height", 0)?.takeIf { it > 0 }
            ?: overrides?.optInt("height", 0)?.takeIf { it > 0 }
            ?: parsePositiveInt(optNonNullString(outObjEarly, "height"))
            ?: parsePositiveInt(optNonNullString(overrides, "height"))

        val hasCssCanvasConflict = declaredW != null && declaredH != null &&
            cssInferred != null && !cssInferred.hasManualScale &&
            (cssInferred.width != declaredW || cssInferred.height != declaredH)

        val authoredW = when {
            hasCssCanvasConflict -> cssInferred!!.width
            declaredW != null -> declaredW
            cssInferred != null -> cssInferred.width
            overrideW != null -> overrideW
            else -> 1080
        }
        val authoredH = when {
            hasCssCanvasConflict -> cssInferred!!.height
            declaredH != null -> declaredH
            cssInferred != null -> cssInferred.height
            overrideH != null -> overrideH
            else -> 1920
        }
        val outW = alignEven(overrideW ?: declaredW ?: authoredW)
        val outH = alignEven(overrideH ?: declaredH ?: authoredH)
        if (hasCssCanvasConflict) {
            issues.add(
                LintIssue(
                    severity = "warning",
                    rule = "css-canvas-size-mismatch",
                    message = "HTML 声明 data-width/data-height 为 ${declaredW}x${declaredH}，但 CSS 根画布实际为 ${authoredW}x${authoredH}；已按 CSS 实际画布自动缩放至 ${outW}x${outH}，防止画面缩在左上角。",
                    fix = "若仅需放大输出（如 1080p→4K），请保持 data-width/data-height 为 ${authoredW}x${authoredH} 并在渲染参数中传 --width ${outW} --height ${outH}；若需原生 ${declaredW}x${declaredH} 排版，请同步修改 CSS 画布与元素尺寸。",
                ),
            )
        } else if (authoredW != outW || authoredH != outH) {
            val authoredAspect = authoredW.toDouble() / authoredH.coerceAtLeast(1).toDouble()
            val outAspect = outW.toDouble() / outH.coerceAtLeast(1).toDouble()
            val sameAspect = abs(authoredAspect - outAspect) <= 0.02
            issues.add(
                LintIssue(
                    severity = if (sameAspect) "info" else "warning",
                    rule = "dimension-mismatch",
                    message = if (sameAspect) {
                        "HTML 设计尺寸 ${authoredW}x${authoredH} 将按同比例自动缩放至输出尺寸 ${outW}x${outH}。"
                    } else {
                        "HTML 设计尺寸 ${authoredW}x${authoredH} 与输出尺寸 ${outW}x${outH} 宽高比不一致，直接缩放会导致画面拉伸变形。"
                    },
                    fix = if (sameAspect) {
                        "同比例缩放无需改动 data-width/data-height；切勿仅修改 data-width/data-height 而不改 CSS 尺寸。"
                    } else {
                        "请调整输出 width/height 与设计宽高比一致，或同步修改 data-width/data-height 与全部 CSS 画布尺寸。"
                    },
                ),
            )
        }
        val fps = (outObjEarly?.optInt("fps", 0)?.takeIf { it > 0 }
            ?: overrides?.optInt("fps", 0)?.takeIf { it > 0 }
            ?: parsePositiveInt(attrAcrossRoots("data-fps"))
            ?: 30).coerceIn(1, 120)

        var declaredDurMs = parseDurationMs(
            compRoot?.attr("data-duration")?.takeIf { it.isNotBlank() }
                ?: doc.body()?.attr("data-duration")?.takeIf { it.isNotBlank() }
                ?: htmlEl?.attr("data-duration")?.takeIf { it.isNotBlank() },
        ) ?: 0L

        // Scene / clip slots
        val sceneSlots = ArrayList<SceneSlotIr>()
        var sceneCursor = 0L
        for (el in doc.select("[data-scene-id],[data-clip-id],.clip[data-start],[data-start][data-duration],[data-start][data-end]")) {
            val tag = el.tagName().lowercase(Locale.US)
            if (el == compRoot || tag == "audio" || tag == "video" || tag == "source") continue
            val sid = el.attr("data-scene-id")
                .ifBlank { el.attr("data-clip-id") }
                .ifBlank { el.id() }
                .ifBlank { "scene_${sceneSlots.size}" }
            val startMs = parseDurationMs(el.attr("data-start")) ?: sceneCursor
            val explicitEndMs = parseDurationMs(el.attr("data-end"))
            val durMs = parseDurationMs(el.attr("data-duration"))
                ?: explicitEndMs?.let { (it - startMs).coerceAtLeast(1L) }
                ?: 3000L
            sceneSlots.add(SceneSlotIr(sid, startMs, durMs))
            sceneCursor = max(sceneCursor, explicitEndMs ?: (startMs + durMs))
        }

        // Extract <video> elements for Media3 hardware decode (supports parent .clip timing inheritance)
        val videoClips = ArrayList<VideoClipIr>()
        for ((idx, el) in doc.select("video").withIndex()) {
            val src = el.attr("src").ifBlank { el.selectFirst("source")?.attr("src").orEmpty() }.trim()
            if (src.isEmpty()) {
                issues.add(LintIssue("warning", "empty-video-src", "第 ${idx + 1} 个 <video> 缺少 src 属性。"))
                continue
            }
            val parentClip = el.parents().firstOrNull { p ->
                p != compRoot && (p.hasClass("clip") || p.hasAttr("data-clip-id") || p.hasAttr("data-scene-id"))
            }
            fun attrOrParent(vararg names: String): String? {
                for (name in names) {
                    val v = el.attr(name).trim()
                    if (v.isNotEmpty()) return v
                }
                if (parentClip != null) {
                    for (name in names) {
                        val v = parentClip.attr(name).trim()
                        if (v.isNotEmpty()) return v
                    }
                }
                return null
            }
            val rawStart = attrOrParent("data-start")
            val startMs = parseDurationMs(rawStart) ?: 0L
            val speed = (el.attr("data-speed").ifBlank { el.attr("data-playback-rate") }).toFloatOrNull()?.coerceIn(0.25f, 8f) ?: 1f
            val inMs = parseDurationMs(attrOrParent("data-in", "in", "data-media-start", "data-trim-start", "data-source-start", "data-src-start")) ?: 0L
            val rawOutMs = parseDurationMs(attrOrParent("data-out", "out", "data-trim-end", "data-source-end", "data-src-end"))
            val rawDurMs = parseDurationMs(attrOrParent("data-duration"))
            val outMs = rawOutMs ?: rawDurMs?.let { inMs + (it * speed.toDouble()).roundToLong().coerceAtLeast(1L) }
            val durMs = rawDurMs ?: rawOutMs?.let { ((it - inMs).coerceAtLeast(0L) / speed.toDouble()).roundToLong() }
            val muted = el.hasAttr("muted") || el.attr("data-muted") == "true" || el.attr("data-has-audio") == "false"
            val rawVolAttr = el.attr("data-volume").trim()
            if (rawVolAttr.isNotEmpty()) {
                val parsedVol = rawVolAttr.toFloatOrNull()
                if (parsedVol == null || parsedVol < 0f || parsedVol > 3.98f) {
                    issues.add(
                        LintIssue(
                            severity = "warning",
                            rule = "media-invalid-data-volume",
                            message = "<video id=\"${el.id().ifBlank { "video_$idx" }}\"> 的 data-volume=\"$rawVolAttr\" 无效或超出 0..3.98（1.0 = 0 dB，3.98 = +12 dB）。",
                            fix = "请改为 0 到 3.98 之间的线性增益数字（例如 0.8 或 1.0）。",
                        ),
                    )
                }
            }
            val vol = rawVolAttr.toFloatOrNull()?.coerceIn(0f, 3.98f) ?: 1f
            val fadeIn = parseDurationMs(el.attr("data-fade-in")) ?: 0L
            val fadeOut = parseDurationMs(el.attr("data-fade-out")) ?: 0L
            val zIdx = el.attr("data-z").toIntOrNull() ?: 0
            val inlineStyle = el.attr("style")
            if (Regex("""(?:transform|filter|clip-path)\s*:""", RegexOption.IGNORE_CASE).containsMatchIn(inlineStyle)) {
                issues.add(
                    LintIssue(
                        severity = "warning",
                        rule = "video-css-transform-note",
                        message = "<video id=\"${el.id().ifBlank { "video_$idx" }}\"> 上直接写了 CSS transform/filter/clip-path，Tier 2 中视频由 Media3 硬件全画面解码，CSS 样式仅作用于 HTML 叠加层元素。",
                        fix = "请把字幕、遮罩、滤镜、卡片和动效放在独立 HTML 叠加层元素上，保持 <video> 为全画幅底层素材。",
                    ),
                )
            }
            videoClips.add(
                VideoClipIr(
                    id = el.id().ifBlank { "video_$idx" },
                    src = src,
                    isImage = false,
                    timelineStartMs = startMs,
                    hasExplicitTimelineStart = rawStart != null,
                    inMs = inMs,
                    outMs = outMs,
                    durationMs = durMs,
                    hasExplicitDuration = rawDurMs != null,
                    speed = speed,
                    hasAudio = !muted,
                    volume = vol,
                    fadeInMs = fadeIn,
                    fadeOutMs = fadeOut,
                    rect = null,
                    zIndex = zIdx,
                ),
            )
            if (durMs != null) declaredDurMs = max(declaredDurMs, startMs + durMs)
        }

        // Extract <audio> elements for Media3 hardware audio mixing
        val audioTracks = ArrayList<AudioTrackIr>()
        for ((idx, el) in doc.select("audio").withIndex()) {
            val src = el.attr("src").ifBlank { el.selectFirst("source")?.attr("src").orEmpty() }.trim()
            if (src.isEmpty()) continue
            val startMs = parseDurationMs(el.attr("data-start")) ?: 0L
            val inMs = parseDurationMs(el.attr("data-in").ifBlank { el.attr("data-media-start") }) ?: 0L
            val rawOutMs = parseDurationMs(el.attr("data-out"))
            val rawDurMs = parseDurationMs(el.attr("data-duration"))
            val outMs = rawOutMs ?: rawDurMs?.let { inMs + it }
            val durMs = rawDurMs ?: rawOutMs?.let { (it - inMs).coerceAtLeast(0L) }
            val rawVolAttr = el.attr("data-volume").trim()
            if (rawVolAttr.isNotEmpty()) {
                val parsedVol = rawVolAttr.toFloatOrNull()
                if (parsedVol == null || parsedVol < 0f || parsedVol > 3.98f) {
                    issues.add(
                        LintIssue(
                            severity = "warning",
                            rule = "media-invalid-data-volume",
                            message = "<audio id=\"${el.id().ifBlank { "audio_$idx" }}\"> 的 data-volume=\"$rawVolAttr\" 无效或超出 0..3.98（1.0 = 0 dB，3.98 = +12 dB）。",
                            fix = "请改为 0 到 3.98 之间的线性增益数字（例如 0.35 或 1.0）。",
                        ),
                    )
                }
            }
            val vol = rawVolAttr.toFloatOrNull()?.coerceIn(0f, 3.98f) ?: 1f
            val fadeIn = parseDurationMs(el.attr("data-fade-in")) ?: 0L
            val fadeOut = parseDurationMs(el.attr("data-fade-out")) ?: 0L
            val loop = el.hasAttr("loop") || el.attr("data-loop") == "true"
            val autoDuck = el.attr("data-auto-duck") == "true"
            val duckDb = el.attr("data-duck-db").toDoubleOrNull()?.coerceIn(-36.0, 0.0) ?: -14.0
            audioTracks.add(
                AudioTrackIr(
                    id = el.id().ifBlank { "audio_$idx" },
                    src = src,
                    timelineStartMs = startMs,
                    inMs = inMs,
                    outMs = outMs,
                    durationMs = durMs,
                    volume = vol,
                    fadeInMs = fadeIn,
                    fadeOutMs = fadeOut,
                    loop = loop,
                    autoDuck = autoDuck,
                    duckDb = duckDb,
                ),
            )
            if (durMs != null) declaredDurMs = max(declaredDurMs, startMs + durMs)
        }

        // Optional override audioTracks
        overrides?.optJSONArray("audioTracks")?.let { arr ->
            audioTracks.addAll(parseAudioTracksJson(arr, issues))
        }
        warnDeprecatedVisualFields(overrides, issues)
        if (compRoot?.hasAttr("data-grade") == true || compRoot?.hasAttr("data-color-grading") == true) {
            issues.add(
                LintIssue(
                    severity = "warning",
                    rule = "use-hyperframes-for-visual-effects",
                    message = "已移除手搓 GL 调色预设（data-grade / data-color-grading）；纯 HTML 工程可直接使用 CSS filter，带 <video> 的 Tier 2 工程请通过独立半透明色彩/暗角/光晕叠加层元素实现画面氛围。",
                ),
            )
        }

        // Warn when external network scripts are referenced (mobile offline/slow CDN reliability)
        val externalScripts = doc.select("script[src]").mapNotNull { s ->
            val src = s.attr("src").trim()
            if (src.startsWith("http://", ignoreCase = true) || src.startsWith("https://", ignoreCase = true)) src else null
        }
        if (externalScripts.isNotEmpty()) {
            issues.add(
                LintIssue(
                    severity = "warning",
                    rule = "network-external-script",
                    message = "检测到外网脚本依赖（${externalScripts.first()}），离线或弱网环境下可能拖慢或卡住首帧渲染。",
                    fix = "建议将脚本下载到工程本地并通过相对路径引入，或使用离线 pimedia catalog 组件。",
                ),
            )
        }

        // Determine if there are real HTML graphics beyond bare <video>/<audio> tags and empty wrapper divs
        val clone = doc.body()?.clone()
        clone?.select("video,audio,source,script,style")?.remove()
        val hasStylesheet = doc.select("style:not([data-pi-vars=1]),link[rel=stylesheet]").isNotEmpty()
        val hasVisualNonEmptyElements = clone != null && (
            clone.text().isNotBlank() ||
                clone.select("svg,canvas,img,hr,input,button,table").isNotEmpty() ||
                clone.select("*").any { el ->
                    el != clone &&
                        (el.attr("style").isNotBlank() || (hasStylesheet && !el.hasAttr("data-composition-id")))
                }
            )
        val hasHtmlGraphics = hasVisualNonEmptyElements || videoClips.isEmpty()

        // Warn when <video> coexists with an explicit opaque root/body background so authors understand Tier 2 transparency
        if (videoClips.isNotEmpty() && hasHtmlGraphics) {
            val combinedStyles = doc.select("style:not([data-pi-vars=1])").joinToString("\n") { it.data() }
            val rootStyle = compRoot?.attr("style").orEmpty()
            val bodyStyle = doc.body()?.attr("style").orEmpty()
            val explicitOpaqueBg = (
                Regex("""background(?:-color)?\s*:\s*(?!transparent\b|none\b|rgba\([^)]*,\s*0(?:\.0+)?\s*\))[^;}\n]+""", RegexOption.IGNORE_CASE)
                    .containsMatchIn(rootStyle) ||
                    Regex("""background(?:-color)?\s*:\s*(?!transparent\b|none\b|rgba\([^)]*,\s*0(?:\.0+)?\s*\))[^;}\n]+""", RegexOption.IGNORE_CASE)
                        .containsMatchIn(bodyStyle) ||
                    Regex("""(?:html|body|#root|\[data-composition-id[^\]]*\])[^{]*\{[^}]*background(?:-color)?\s*:\s*(?!transparent\b|none\b|rgba\([^)]*,\s*0(?:\.0+)?\s*\))""", RegexOption.IGNORE_CASE)
                        .containsMatchIn(combinedStyles)
                )
            if (explicitOpaqueBg) {
                issues.add(
                    LintIssue(
                        severity = "warning",
                        rule = "video-with-opaque-root-bg",
                        message = "检测到带 <video> 的合成设置了非透明的根背景色（渲染时引擎已自动透明化 html/body/视频祖先容器，避免遮黑底层视频）。",
                        fix = "建议显式为 html、body 及 [data-composition-id] 设置 background: transparent，把遮罩/字幕底色放在独立叠加层元素上。",
                    ),
                )
            }
        }

        val assembled = doc.outerHtml()
        val staticPromotable = hasHtmlGraphics && isHtmlStaticPromotable(authoredHtmlForStaticCheck)

        val outObj = overrides?.optJSONObject("output")
        val explicitOverrideDurMs = (optPositiveLong(outObj, "durationMs")
            ?: optPositiveLong(overrides, "durationMs"))
        val computedDurMs = explicitOverrideDurMs ?: max(declaredDurMs, sceneCursor)
        val hasExplicitDuration = computedDurMs > 0L
        val finalDurationMs = if (computedDurMs > 0L) computedDurMs else 5000L

        val rawContainer = optNonNullString(outObj, "container") ?: optNonNullString(overrides, "container")
        val container = rawContainer.orEmpty().ifBlank { "mp4" }.lowercase(Locale.US)
        val quality = (optNonNullString(outObj, "quality") ?: optNonNullString(overrides, "quality")).orEmpty()
            .ifBlank { "balanced" }.lowercase(Locale.US)
        val rawVideoMime = (optNonNullString(outObj, "videoMime") ?: optNonNullString(overrides, "videoMime")).orEmpty().trim()
        val normVideoMime = normalizeVideoMime(rawVideoMime)
        if (rawVideoMime.isNotEmpty() && !rawVideoMime.equals("auto", ignoreCase = true) && normVideoMime == null) {
            issues.add(LintIssue("error", "unsupported-video-mime", "不支持的视频编码 videoMime：'$rawVideoMime'（支持 auto / h264 / h265 / hevc / vp8 / vp9 / av1）。"))
        }
        val rawAudioMime = (optNonNullString(outObj, "audioMime") ?: optNonNullString(overrides, "audioMime")).orEmpty().trim()
        val normAudioMime = normalizeAudioMime(rawAudioMime)
        if (rawAudioMime.isNotEmpty() && !rawAudioMime.equals("auto", ignoreCase = true) && normAudioMime == null) {
            issues.add(LintIssue("error", "unsupported-audio-mime", "不支持的音频编码 audioMime：'$rawAudioMime'（支持 auto / aac / opus / vorbis）。"))
        }

        val globalVideoEffects = StudioMedia3Effects.parseVideoEffects(overrides?.optJSONArray("effects"), "effects", issues)
        val globalAudioEffects = StudioMedia3Effects.parseAudioEffects(overrides?.optJSONArray("audioEffects"), "audioEffects", issues)
        val hdrMode = normalizeHdrMode(optNonNullString(outObj, "hdrMode") ?: optNonNullString(overrides, "hdrMode"))
        val iFrameIntervalSec = (optPositiveDouble(outObj, "iFrameIntervalSec") ?: optPositiveDouble(overrides, "iFrameIntervalSec"))
            ?.toFloat()?.coerceIn(0.5f, 30f)
        val maxBFrames = parseOptionalNonNegativeInt(outObj, "maxBFrames") ?: parseOptionalNonNegativeInt(overrides, "maxBFrames")
        val portraitEncoding = outObj?.optBoolean("portraitEncoding", false) == true || overrides?.optBoolean("portraitEncoding", false) == true
        val retainUltraHdr = outObj?.optBoolean("retainUltraHdr", false) == true || overrides?.optBoolean("retainUltraHdr", false) == true
        val resumeFromPath = optNonNullString(outObj, "resumeFromPath") ?: optNonNullString(overrides, "resumeFromPath")

        return TimelineIr(
            compositionId = compId,
            width = outW,
            height = outH,
            authoredWidth = authoredW,
            authoredHeight = authoredH,
            fps = fps,
            durationMs = finalDurationMs,
            hasExplicitDuration = hasExplicitDuration,
            container = container,
            hasExplicitContainer = !rawContainer.isNullOrBlank(),
            videoMime = normVideoMime,
            audioMime = normAudioMime,
            quality = quality,
            bitrate = optPositiveInt(outObj, "bitrate") ?: optPositiveInt(overrides, "bitrate") ?: 0,
            audioBitrate = optPositiveInt(outObj, "audioBitrate") ?: optPositiveInt(overrides, "audioBitrate") ?: 0,
            targetSizeMb = optPositiveDouble(outObj, "targetSizeMb") ?: optPositiveDouble(overrides, "targetSizeMb"),
            backgroundColorArgb = parseColorArgb(compRoot?.attr("data-bg"), 0xFF000000.toInt()),
            hdrMode = hdrMode,
            iFrameIntervalSec = iFrameIntervalSec,
            maxBFrames = maxBFrames?.coerceIn(0, 8),
            portraitEncoding = portraitEncoding,
            retainUltraHdr = retainUltraHdr,
            resumeFromPath = resumeFromPath,
            videoClips = videoClips,
            audioTracks = audioTracks,
            videoEffects = globalVideoEffects,
            audioEffects = globalAudioEffects,
            assembledHtml = assembled,
            hasHtmlGraphics = hasHtmlGraphics,
            htmlIsStaticPromotable = staticPromotable,
            staticHtmlFadeInMs = parseDurationMs(compRoot?.attr("data-fade-in")) ?: 0L,
            staticHtmlFadeOutMs = parseDurationMs(compRoot?.attr("data-fade-out")) ?: 0L,
            sceneSlots = sceneSlots,
            variables = vars,
            issues = issues,
            sourceKind = "hyperframes_html",
            hasExplicitSize = true,
        )
    }

    // ----------------------------------------- Declarative Media3 Timeline JSON Parser ----

    /**
     * Parses a pure Media3 hardware timeline JSON (lossless cut/concat, trim, speed, scale,
     * and multi-track audio mixing). Complex visual overlays, subtitles, transitions, Lottie,
     * and grading belong in HyperFrames HTML.
     */
    fun parseTimelineJson(spec: JSONObject): TimelineIr {
        val issues = ArrayList<LintIssue>()
        val outObj = spec.optJSONObject("output")
        val hasExplicitSize = (outObj?.optInt("width", 0)?.let { it > 0 } == true) ||
            (outObj?.optInt("height", 0)?.let { it > 0 } == true) ||
            (spec.optInt("width", 0) > 0) ||
            (spec.optInt("height", 0) > 0)
        val width = alignEven(
            (outObj?.optInt("width", 0)?.takeIf { it > 0 }
                ?: spec.optInt("width", 0).takeIf { it > 0 }
                ?: 1080),
        )
        val height = alignEven(
            (outObj?.optInt("height", 0)?.takeIf { it > 0 }
                ?: spec.optInt("height", 0).takeIf { it > 0 }
                ?: 1920),
        )
        val fps = (outObj?.optInt("fps", 0)?.takeIf { it > 0 }
            ?: spec.optInt("fps", 0).takeIf { it > 0 }
            ?: 30).coerceIn(1, 120)

        warnDeprecatedVisualFields(spec, issues)

        val videoClips = ArrayList<VideoClipIr>()
        val clipsArr = spec.optJSONArray("videoClips")
            ?: spec.optJSONArray("clips")
            ?: spec.optJSONArray("video")
        var cursorMs = 0L
        if (clipsArr != null) {
            for (i in 0 until clipsArr.length()) {
                val obj = clipsArr.optJSONObject(i) ?: continue
                val src = (optNonNullString(obj, "src")
                    ?: optNonNullString(obj, "path")
                    ?: optNonNullString(obj, "source")).orEmpty().trim()
                if (src.isEmpty()) {
                    issues.add(LintIssue("error", "missing-clip-src", "clips[$i] 缺少 src/path/source。"))
                    continue
                }
                if (obj.has("transition") || obj.has("colorGrade")) {
                    issues.add(
                        LintIssue(
                            severity = "warning",
                            rule = "use-hyperframes-for-visual-effects",
                            message = "clips[$i] 中的 transition/colorGrade 已交由 HyperFrames HTML/CSS/SVG 实现，Media3 时间线仅执行硬解码拼接与音频混音。",
                        ),
                    )
                }
                val isImage = obj.optBoolean("isImage", false) || isImagePath(src)
                val speed = obj.optDouble("speed", 1.0).takeIf { it.isFinite() }?.toFloat()?.coerceIn(0.25f, 8f) ?: 1f

                val hasExplicitTimelineKey = (obj.has("timelineStartMs") && !obj.isNull("timelineStartMs")) ||
                    (obj.has("offsetMs") && !obj.isNull("offsetMs"))
                val hasExplicitInKey = (obj.has("inMs") && !obj.isNull("inMs")) ||
                    (obj.has("trimStartMs") && !obj.isNull("trimStartMs"))
                val hasTrimEndKey = (obj.has("outMs") && !obj.isNull("outMs")) ||
                    (obj.has("trimEndMs") && !obj.isNull("trimEndMs")) ||
                    (obj.has("endMs") && !obj.isNull("endMs"))
                val hasStartMs = obj.has("startMs") && !obj.isNull("startMs")
                val startMsIsTimelinePlacement = hasStartMs && i > 0 && !hasTrimEndKey && !hasExplicitTimelineKey && !hasExplicitInKey

                val inMs = when {
                    obj.has("inMs") && !obj.isNull("inMs") -> obj.optLong("inMs", 0L)
                    obj.has("trimStartMs") && !obj.isNull("trimStartMs") -> obj.optLong("trimStartMs", 0L)
                    hasStartMs && !startMsIsTimelinePlacement -> obj.optLong("startMs", 0L)
                    else -> 0L
                }.coerceAtLeast(0L)

                val rawOutMs: Long? = when {
                    obj.has("outMs") && !obj.isNull("outMs") -> obj.optLong("outMs", -1L)
                    obj.has("trimEndMs") && !obj.isNull("trimEndMs") -> obj.optLong("trimEndMs", -1L)
                    obj.has("endMs") && !obj.isNull("endMs") -> obj.optLong("endMs", -1L)
                    else -> null
                }
                if (rawOutMs != null && rawOutMs <= inMs) {
                    issues.add(
                        LintIssue(
                            severity = "error",
                            rule = "invalid-trim-range",
                            message = "clips[$i] 的裁切区间无效：startMs/inMs($inMs) >= endMs/outMs($rawOutMs)。",
                        ),
                    )
                }
                val explicitDurMs = optPositiveLong(obj, "durationMs")
                val speedSegments = if (isImage) {
                    emptyList()
                } else {
                    StudioMedia3Effects.parseSpeedSegments(obj.optJSONArray("speedSegments"), "clips[$i].speedSegments", issues)
                }
                val outMs: Long? = when {
                    rawOutMs != null && rawOutMs > inMs -> rawOutMs
                    !isImage && explicitDurMs != null -> inMs + StudioMedia3Effects.mapOutputTimeToSourceMs(
                        outputLocalMs = explicitDurMs,
                        baseSpeed = speed,
                        segments = speedSegments,
                    ).coerceAtLeast(1L)
                    else -> null
                }
                val flattenSlowMotion = obj.optBoolean("flattenSlowMotion", false)
                if (flattenSlowMotion && (inMs > 0L || rawOutMs != null || explicitDurMs != null)) {
                    issues.add(
                        LintIssue(
                            severity = "error",
                            rule = "flatten-slow-motion-with-trim",
                            message = "clips[$i] 的 flattenSlowMotion 与裁剪（inMs/outMs/durationMs）不可同时使用（Media3 EditedMediaItem 限制）。",
                            fix = "如需展开慢动作元数据，请去掉裁剪参数先导出，或先保留原始帧率裁剪。",
                        ),
                    )
                }
                val clipVideoEffects = StudioMedia3Effects.parseVideoEffects(obj.optJSONArray("effects"), "clips[$i].effects", issues)
                val clipAudioEffects = StudioMedia3Effects.parseAudioEffects(obj.optJSONArray("audioEffects"), "clips[$i].audioEffects", issues)
                val durMs: Long? = when {
                    explicitDurMs != null -> explicitDurMs
                    outMs != null -> StudioMedia3Effects.computeSpeedMappedDurationMs(
                        rawDurationMs = (outMs - inMs).coerceAtLeast(1L),
                        baseSpeed = speed,
                        segments = speedSegments,
                    )
                    isImage -> 3000L
                    else -> null
                }

                val hasExplicitTimelineStart = hasExplicitTimelineKey || startMsIsTimelinePlacement
                val timelineStartMs = when {
                    obj.has("timelineStartMs") && !obj.isNull("timelineStartMs") -> obj.optLong("timelineStartMs", cursorMs)
                    obj.has("offsetMs") && !obj.isNull("offsetMs") -> obj.optLong("offsetMs", cursorMs)
                    startMsIsTimelinePlacement -> obj.optLong("startMs", cursorMs)
                    else -> cursorMs
                }.coerceAtLeast(0L)

                val vol = when {
                    obj.has("gain") && !obj.isNull("gain") -> obj.optDouble("gain", 1.0)
                    else -> obj.optDouble("volume", 1.0)
                }.takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 4f) ?: 1f
                val muted = obj.optBoolean("muted", false) || obj.optBoolean("muteAudio", false)

                val clip = VideoClipIr(
                    id = optNonNullString(obj, "id") ?: "clip_$i",
                    src = src,
                    isImage = isImage,
                    timelineStartMs = timelineStartMs,
                    hasExplicitTimelineStart = hasExplicitTimelineStart,
                    inMs = inMs,
                    outMs = outMs,
                    durationMs = durMs,
                    hasExplicitDuration = explicitDurMs != null,
                    speed = speed,
                    speedSegments = speedSegments,
                    maintainPitch = obj.optBoolean("maintainPitch", true),
                    flattenSlowMotion = flattenSlowMotion,
                    hasAudio = !muted && obj.optBoolean("hasAudio", !isImage),
                    volume = vol,
                    fadeInMs = obj.optLong("fadeInMs", 0L).coerceAtLeast(0L),
                    fadeOutMs = obj.optLong("fadeOutMs", 0L).coerceAtLeast(0L),
                    rect = parseRectJson(obj.optJSONObject("rect")),
                    zIndex = obj.optInt("zIndex", 0),
                    videoEffects = clipVideoEffects,
                    audioEffects = clipAudioEffects,
                )
                videoClips.add(clip)
                cursorMs = max(cursorMs, clip.timelineStartMs + (durMs ?: 3000L))
            }
        }

        if (videoClips.size > 1 && videoClips.any { it.flattenSlowMotion }) {
            issues.add(
                LintIssue(
                    severity = "error",
                    rule = "flatten-slow-motion-multi-clip",
                    message = "flattenSlowMotion 仅支持单片段 Composition（Media3 EditedMediaItem 限制），当前包含 ${videoClips.size} 个视频片段。",
                    fix = "请单独对慢动作素材开启 flattenSlowMotion 导出后再拼接。",
                ),
            )
        }
        val audioTracks = parseAudioTracksJson(spec.optJSONArray("audioTracks") ?: spec.optJSONArray("audio"), issues)
        val globalVideoEffects = StudioMedia3Effects.parseVideoEffects(spec.optJSONArray("effects"), "effects", issues)
        val globalAudioEffects = StudioMedia3Effects.parseAudioEffects(spec.optJSONArray("audioEffects"), "audioEffects", issues)
        val hdrMode = normalizeHdrMode(optNonNullString(outObj, "hdrMode") ?: optNonNullString(spec, "hdrMode"))
        val iFrameIntervalSec = (optPositiveDouble(outObj, "iFrameIntervalSec") ?: optPositiveDouble(spec, "iFrameIntervalSec"))
            ?.toFloat()?.coerceIn(0.5f, 30f)
        val maxBFrames = parseOptionalNonNegativeInt(outObj, "maxBFrames") ?: parseOptionalNonNegativeInt(spec, "maxBFrames")
        val portraitEncoding = outObj?.optBoolean("portraitEncoding", false) == true || spec.optBoolean("portraitEncoding", false)
        val retainUltraHdr = outObj?.optBoolean("retainUltraHdr", false) == true || spec.optBoolean("retainUltraHdr", false)
        val resumeFromPath = optNonNullString(outObj, "resumeFromPath") ?: optNonNullString(spec, "resumeFromPath")

        val explicitDur = optPositiveLong(outObj, "durationMs") ?: optPositiveLong(spec, "durationMs")
        val audioEnd = audioTracks.maxOfOrNull { it.timelineStartMs + (it.durationMs ?: 0L) } ?: 0L
        val finalDur = when {
            explicitDur != null -> explicitDur
            videoClips.isNotEmpty() -> cursorMs.coerceAtLeast(100L)
            else -> if (audioEnd > 0L) audioEnd else 3000L
        }

        if (videoClips.isEmpty() && audioTracks.isEmpty()) {
            issues.add(LintIssue("error", "empty-timeline", "时间线至少需要一个视频片段、音频轨或 HyperFrames HTML 工程。"))
        }

        val rawContainer = optNonNullString(outObj, "container") ?: optNonNullString(spec, "container")
        val container = rawContainer.orEmpty().ifBlank { "mp4" }.lowercase(Locale.US)
        val quality = (optNonNullString(outObj, "quality") ?: optNonNullString(spec, "quality")).orEmpty()
            .ifBlank { "balanced" }.lowercase(Locale.US)
        val rawVideoMime = (optNonNullString(outObj, "videoMime") ?: optNonNullString(spec, "videoMime")).orEmpty().trim()
        val normVideoMime = normalizeVideoMime(rawVideoMime)
        if (rawVideoMime.isNotEmpty() && !rawVideoMime.equals("auto", ignoreCase = true) && normVideoMime == null) {
            issues.add(LintIssue("error", "unsupported-video-mime", "不支持的视频编码 videoMime：'$rawVideoMime'（支持 auto / h264 / h265 / hevc / vp8 / vp9 / av1）。"))
        }
        val rawAudioMime = (optNonNullString(outObj, "audioMime") ?: optNonNullString(spec, "audioMime")).orEmpty().trim()
        val normAudioMime = normalizeAudioMime(rawAudioMime)
        if (rawAudioMime.isNotEmpty() && !rawAudioMime.equals("auto", ignoreCase = true) && normAudioMime == null) {
            issues.add(LintIssue("error", "unsupported-audio-mime", "不支持的音频编码 audioMime：'$rawAudioMime'（支持 auto / aac / opus / vorbis）。"))
        }

        return TimelineIr(
            compositionId = optNonNullString(spec, "compositionId") ?: "timeline",
            width = width,
            height = height,
            authoredWidth = width,
            authoredHeight = height,
            fps = fps,
            durationMs = finalDur,
            container = container,
            hasExplicitContainer = !rawContainer.isNullOrBlank(),
            videoMime = normVideoMime,
            audioMime = normAudioMime,
            quality = quality,
            bitrate = optPositiveInt(outObj, "bitrate") ?: optPositiveInt(spec, "bitrate") ?: 0,
            audioBitrate = optPositiveInt(outObj, "audioBitrate") ?: optPositiveInt(spec, "audioBitrate") ?: 0,
            targetSizeMb = optPositiveDouble(outObj, "targetSizeMb") ?: optPositiveDouble(spec, "targetSizeMb"),
            backgroundColorArgb = parseColorArgb(optNonNullString(spec, "backgroundColor"), 0xFF000000.toInt()),
            hdrMode = hdrMode,
            iFrameIntervalSec = iFrameIntervalSec,
            maxBFrames = maxBFrames?.coerceIn(0, 8),
            portraitEncoding = portraitEncoding,
            retainUltraHdr = retainUltraHdr,
            resumeFromPath = resumeFromPath,
            videoClips = videoClips,
            audioTracks = audioTracks,
            videoEffects = globalVideoEffects,
            audioEffects = globalAudioEffects,
            assembledHtml = null,
            hasHtmlGraphics = false,
            htmlIsStaticPromotable = false,
            issues = issues,
            sourceKind = "timeline",
            hasExplicitSize = hasExplicitSize,
        )
    }

    // ----------------------------------------- Internal Parsing Helpers ----

    private fun normalizeHdrMode(raw: String?): String = when (raw?.trim()?.lowercase(Locale.US).orEmpty()) {
        "keep", "keep_hdr" -> "keep"
        "tone_map", "tonemap", "sdr", "opengl" -> "tone_map"
        "tone_map_mediacodec", "mediacodec" -> "tone_map_mediacodec"
        else -> "auto"
    }

    private fun parseOptionalNonNegativeInt(obj: JSONObject?, key: String): Int? {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null
        val v = obj.optInt(key, -1)
        return if (v >= 0) v else null
    }

    private fun warnDeprecatedVisualFields(spec: JSONObject?, issues: MutableList<LintIssue>) {
        if (spec == null) return
        val found = ArrayList<String>()
        if (spec.has("colorGrade") || spec.has("globalColorGrade")) found.add("colorGrade")
        if (spec.has("subtitles")) found.add("subtitles")
        if (spec.has("lottieOverlays") || spec.has("lottie") || spec.has("lottieLayers")) found.add("lottieOverlays")
        if (found.isNotEmpty()) {
            issues.add(
                LintIssue(
                    severity = "warning",
                    rule = "use-hyperframes-for-visual-effects",
                    message = "字段 ${found.joinToString(", ")} 已废弃：调色/模糊/LUT/裁剪请直接使用原生 Media3 effects，复杂字幕/动效请使用 HyperFrames HTML/CSS/SVG。",
                    fix = "使用 effects: [{type: 'hsl'|'brightness'|'contrast'|'lut'|'blur_bg'|...}] 或 HyperFrames index.html。",
                ),
            )
        }
    }

    private fun optNonNullString(obj: JSONObject?, key: String): String? {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null
        return obj.optString(key, "").trim().takeIf { it.isNotEmpty() }
    }

    private fun optPositiveInt(obj: JSONObject?, key: String): Int? {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null
        return obj.optInt(key, 0).takeIf { it > 0 }
    }

    private fun optPositiveLong(obj: JSONObject?, key: String): Long? {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null
        return obj.optLong(key, 0L).takeIf { it > 0L }
    }

    private fun optPositiveDouble(obj: JSONObject?, key: String): Double? {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null
        return obj.optDouble(key, Double.NaN).takeIf { it.isFinite() && it > 0.0 }
    }

    private fun parseAudioTracksJson(arr: JSONArray?, issues: MutableList<LintIssue>): List<AudioTrackIr> {
        if (arr == null) return emptyList()
        val out = ArrayList<AudioTrackIr>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val src = (optNonNullString(obj, "src")
                ?: optNonNullString(obj, "path")
                ?: optNonNullString(obj, "source")).orEmpty().trim()
            if (src.isEmpty()) continue
            val hasExplicitTimelineStart = obj.has("timelineStartMs") && !obj.isNull("timelineStartMs")
            val hasEnd = (obj.has("endMs") && !obj.isNull("endMs")) ||
                (obj.has("outMs") && !obj.isNull("outMs")) ||
                (obj.has("trimEndMs") && !obj.isNull("trimEndMs"))
            val inMs = when {
                obj.has("inMs") && !obj.isNull("inMs") -> obj.optLong("inMs", 0L)
                obj.has("trimStartMs") && !obj.isNull("trimStartMs") -> obj.optLong("trimStartMs", 0L)
                (hasExplicitTimelineStart || hasEnd) && obj.has("startMs") && !obj.isNull("startMs") -> obj.optLong("startMs", 0L)
                else -> 0L
            }.coerceAtLeast(0L)
            val rawOutMs: Long? = when {
                obj.has("outMs") && !obj.isNull("outMs") -> obj.optLong("outMs", -1L)
                obj.has("trimEndMs") && !obj.isNull("trimEndMs") -> obj.optLong("trimEndMs", -1L)
                obj.has("endMs") && !obj.isNull("endMs") -> obj.optLong("endMs", -1L)
                else -> null
            }
            if (rawOutMs != null && rawOutMs <= inMs) {
                issues.add(
                    LintIssue(
                        severity = "error",
                        rule = "invalid-audio-trim-range",
                        message = "audioTracks[$i] 的区间无效：inMs/startMs($inMs) >= outMs/endMs($rawOutMs)。",
                    ),
                )
            }
            val explicitDur = optPositiveLong(obj, "durationMs")
            val outMs = when {
                rawOutMs != null && rawOutMs > inMs -> rawOutMs
                explicitDur != null -> inMs + explicitDur
                else -> null
            }
            val durMs = explicitDur ?: outMs?.let { (it - inMs).coerceAtLeast(1L) }
            val timelineStartMs = when {
                hasExplicitTimelineStart -> obj.optLong("timelineStartMs", 0L)
                !hasEnd && obj.has("startMs") && !obj.isNull("startMs") -> obj.optLong("startMs", 0L)
                else -> 0L
            }.coerceAtLeast(0L)
            val vol = when {
                obj.has("gain") && !obj.isNull("gain") -> obj.optDouble("gain", 1.0)
                else -> obj.optDouble("volume", 1.0)
            }.takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 4f) ?: 1f
            val duckWindows = parseDuckWindows(obj.optJSONArray("duckWindows"), i, issues)
            val trackAudioEffects = StudioMedia3Effects.parseAudioEffects(obj.optJSONArray("audioEffects"), "audioTracks[$i].audioEffects", issues)
            out.add(
                AudioTrackIr(
                    id = optNonNullString(obj, "id") ?: "audio_$i",
                    src = src,
                    timelineStartMs = timelineStartMs,
                    inMs = inMs,
                    outMs = outMs,
                    durationMs = durMs,
                    volume = vol,
                    fadeInMs = obj.optLong("fadeInMs", 0L).coerceAtLeast(0L),
                    fadeOutMs = obj.optLong("fadeOutMs", 0L).coerceAtLeast(0L),
                    loop = obj.optBoolean("loop", false),
                    autoDuck = obj.optBoolean("autoDuck", false) || duckWindows.isNotEmpty(),
                    duckDb = obj.optDouble("duckDb", -14.0).takeIf { it.isFinite() }?.coerceIn(-36.0, 0.0) ?: -14.0,
                    duckWindowsMs = duckWindows,
                    audioEffects = trackAudioEffects,
                ),
            )
        }
        return out
    }

    private fun parseDuckWindows(
        arr: JSONArray?,
        trackIndex: Int,
        issues: MutableList<LintIssue>,
    ): List<LongRange> {
        if (arr == null) return emptyList()
        val out = ArrayList<LongRange>(arr.length())
        for (i in 0 until arr.length()) {
            val pair = arr.optJSONArray(i)
            if (pair != null && pair.length() >= 2) {
                val sNum = pair.opt(0) as? Number
                val eNum = pair.opt(1) as? Number
                val s = sNum?.toLong() ?: -1L
                val e = eNum?.toLong() ?: -1L
                if (s >= 0L && e > s) {
                    out.add(LongRange(s, e))
                    continue
                }
            }
            val o = arr.optJSONObject(i)
            if (o != null) {
                val sNum = o.opt("startMs") as? Number
                val eNum = o.opt("endMs") as? Number
                val s = sNum?.toLong() ?: -1L
                val e = eNum?.toLong() ?: -1L
                if (s >= 0L && e > s) {
                    out.add(LongRange(s, e))
                    continue
                }
            }
            issues.add(
                LintIssue(
                    severity = "warning",
                    rule = "invalid-duck-window",
                    message = "audioTracks[$trackIndex].duckWindows[$i] 格式无效（期望 [startMs, endMs] 或 {startMs, endMs} 且 0 <= startMs < endMs），已忽略。",
                ),
            )
        }
        return out
    }

    private fun parseRectJson(obj: JSONObject?): NormalizedRect? {
        if (obj == null) return null
        return NormalizedRect(
            x = obj.optDouble("x", 0.0).takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 1f) ?: 0f,
            y = obj.optDouble("y", 0.0).takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 1f) ?: 0f,
            w = obj.optDouble("w", obj.optDouble("width", 1.0)).takeIf { it.isFinite() }?.toFloat()?.coerceIn(0.01f, 4f) ?: 1f,
            h = obj.optDouble("h", obj.optDouble("height", 1.0)).takeIf { it.isFinite() }?.toFloat()?.coerceIn(0.01f, 4f) ?: 1f,
        )
    }

    /**
     * Strips `src`, `poster`, and child `<source>` elements from Media3-managed `<video>` / `<audio>` tags
     * before loading HTML into the offscreen WebView overlay. This prevents Chromium from wasting bandwidth,
     * RAM, and hardware MediaCodec decoder slots decoding media that Media3 already decodes natively,
     * while preserving every DOM node, class, id, and layout box for CSS selectors.
     */
    internal fun stripManagedMediaSrcForOverlay(
        html: String,
        stripVideo: Boolean = true,
        stripAudio: Boolean = true,
    ): String {
        if (!stripVideo && !stripAudio) return html
        val lower = html.lowercase(Locale.US)
        val hasVideoTag = stripVideo && lower.contains("<video")
        val hasAudioTag = stripAudio && lower.contains("<audio")
        if (!hasVideoTag && !hasAudioTag) return html
        val doc = Jsoup.parse(html)
        doc.outputSettings().prettyPrint(false)
        if (hasVideoTag) {
            for (v in doc.select("video")) {
                val orig = v.attr("src").trim()
                if (orig.isNotEmpty() && !v.hasAttr("data-pi-original-src")) {
                    v.attr("data-pi-original-src", orig)
                }
                v.removeAttr("src")
                v.removeAttr("poster")
                v.removeAttr("autoplay")
                v.attr("preload", "none")
                v.select("source").remove()
            }
        }
        if (hasAudioTag) {
            for (a in doc.select("audio")) {
                val orig = a.attr("src").trim()
                if (orig.isNotEmpty() && !a.hasAttr("data-pi-original-src")) {
                    a.attr("data-pi-original-src", orig)
                }
                a.removeAttr("src")
                a.removeAttr("autoplay")
                a.attr("preload", "none")
                a.select("source").remove()
            }
        }
        return doc.outerHtml()
    }

    private data class CssCanvasSize(val width: Int, val height: Int, val hasManualScale: Boolean = false)

    private fun inferCssCanvasSize(doc: Document, compRoot: Element?): CssCanvasSize? {
        fun extractPxPair(css: String): CssCanvasSize? {
            if (css.isBlank()) return null
            val wMatch = Regex("""(?:^|[;{\s])width\s*:\s*(\d{3,4}(?:\.\d+)?)px\b""", RegexOption.IGNORE_CASE).find(css)
            val hMatch = Regex("""(?:^|[;{\s])height\s*:\s*(\d{3,4}(?:\.\d+)?)px\b""", RegexOption.IGNORE_CASE).find(css)
            val w = wMatch?.groupValues?.get(1)?.toDoubleOrNull()?.roundToInt() ?: return null
            val h = hMatch?.groupValues?.get(1)?.toDoubleOrNull()?.roundToInt() ?: return null
            if (w !in 128..4096 || h !in 128..4096) return null
            val scaled = Regex("""transform\s*:[^;]*scale\s*\(""", RegexOption.IGNORE_CASE).containsMatchIn(css)
            return CssCanvasSize(w, h, scaled)
        }
        extractPxPair(compRoot?.attr("style").orEmpty())?.let { return it }
        extractPxPair(doc.body()?.attr("style").orEmpty())?.let { return it }
        val styles = doc.select("style:not([data-pi-vars=1])").joinToString("\n") { it.data() }
        if (styles.isBlank()) return null
        val cleaned = styles
            .replace(Regex("""/\*[\s\S]*?\*/"""), "")
            .replace(Regex("""@(?:media|supports|keyframes|-[a-z]+-keyframes)[^{]*\{(?:[^{}]|\{[^{}]*\})*\}""", RegexOption.IGNORE_CASE), "")
        val compIdSel = compRoot?.id()?.trim()?.takeIf { it.isNotEmpty() }?.let { "#${it.lowercase(Locale.US)}" }
        val stageTargets = buildSet {
            add("#root"); add("#stage"); add(".stage"); add("#composition")
            if (compIdSel != null) add(compIdSel)
        }
        fun classifySelector(rawSel: String): Int {
            val tail = rawSel.trim().split(Regex("""[\s>+~]+""")).lastOrNull()?.lowercase(Locale.US).orEmpty()
            if (tail.isEmpty() || tail.contains("::")) return 0
            val base = tail.substringBefore(':')
            if (base in stageTargets || base.startsWith("[data-composition-id")) return 2
            if (base == "body" || base == "html") return 1
            return 0
        }
        var bestStage: CssCanvasSize? = null
        var bestRoot: CssCanvasSize? = null
        val blockRe = Regex("""([^{}@]+)\{([^{}]*)\}""")
        for (m in blockRe.findAll(cleaned)) {
            val prio = m.groupValues[1].split(',').maxOfOrNull { classifySelector(it) } ?: 0
            if (prio == 0) continue
            val pair = extractPxPair(m.groupValues[2]) ?: continue
            if (prio == 2) bestStage = pair else bestRoot = pair
        }
        return bestStage ?: bestRoot
    }

    internal fun parseDurationMs(raw: String?): Long? {
        val s = raw?.trim()?.lowercase(Locale.US) ?: return null
        if (s.isEmpty()) return null
        if (s.contains(':')) {
            val parts = s.split(':')
            if (parts.size == 2) {
                val mins = parts[0].trim().toDoubleOrNull()
                val secs = parts[1].trim().toDoubleOrNull()
                if (mins != null && secs != null && mins.isFinite() && secs.isFinite() && mins >= 0.0 && secs >= 0.0) {
                    return ((mins * 60.0 + secs) * 1000.0).roundToLong()
                }
            } else if (parts.size == 3) {
                val hrs = parts[0].trim().toDoubleOrNull()
                val mins = parts[1].trim().toDoubleOrNull()
                val secs = parts[2].trim().toDoubleOrNull()
                if (hrs != null && mins != null && secs != null && hrs >= 0.0 && mins >= 0.0 && secs >= 0.0) {
                    return ((hrs * 3600.0 + mins * 60.0 + secs) * 1000.0).roundToLong()
                }
            }
            return null
        }
        return when {
            s.endsWith("ms") -> s.removeSuffix("ms").trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }?.roundToLong()
            s.endsWith("s") -> s.removeSuffix("s").trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }?.let { (it * 1000.0).roundToLong() }
            s.endsWith("m") -> s.removeSuffix("m").trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }?.let { (it * 60_000.0).roundToLong() }
            else -> s.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }?.let { (it * 1000.0).roundToLong() }
        }
    }

    internal fun parsePositiveInt(raw: String?): Int? =
        raw?.trim()?.removeSuffix("px")?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.roundToInt()?.takeIf { it > 0 }

    internal fun parseColorArgb(raw: String?, fallback: Int): Int {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return fallback
        if (s.equals("transparent", ignoreCase = true)) return 0x00000000
        if (s.startsWith("#")) {
            val hex = s.removePrefix("#")
            return when (hex.length) {
                3 -> {
                    val r = hex.substring(0, 1).toIntOrNull(16) ?: return fallback
                    val g = hex.substring(1, 2).toIntOrNull(16) ?: return fallback
                    val b = hex.substring(2, 3).toIntOrNull(16) ?: return fallback
                    (0xFF shl 24) or ((r * 17) shl 16) or ((g * 17) shl 8) or (b * 17)
                }
                6 -> hex.toLongOrNull(16)?.let { (0xFF000000L or it).toInt() } ?: fallback
                8 -> hex.toLongOrNull(16)?.toInt() ?: fallback
                else -> fallback
            }
        }
        return when (s.lowercase(Locale.US)) {
            "black" -> 0xFF000000.toInt()
            "white" -> 0xFFFFFFFF.toInt()
            "red" -> 0xFFFF0000.toInt()
            "green" -> 0xFF00FF00.toInt()
            "blue" -> 0xFF0000FF.toInt()
            "yellow" -> 0xFFFFFF00.toInt()
            "cyan" -> 0xFF00FFFF.toInt()
            "magenta" -> 0xFFFF00FF.toInt()
            "gray", "grey" -> 0xFF888888.toInt()
            else -> runCatching {
                val parsed = android.graphics.Color.parseColor(s)
                if (parsed == 0) fallback else parsed
            }.getOrDefault(fallback)
        }
    }

    private fun isImagePath(path: String): Boolean {
        val low = path.lowercase(Locale.US)
        return low.endsWith(".png") || low.endsWith(".jpg") || low.endsWith(".jpeg") ||
            low.endsWith(".webp") || low.endsWith(".bmp") || low.endsWith(".heic") || low.endsWith(".avif")
    }

    private fun parseVariables(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (!obj.isNull(k)) {
                out[k] = obj.opt(k)?.toString().orEmpty()
            }
        }
        return out
    }

    private fun isWithinBaseDir(fileCanonical: String, baseCanonical: String): Boolean {
        val cleanBase = baseCanonical.trimEnd(File.separatorChar)
        return fileCanonical == cleanBase || fileCanonical.startsWith(cleanBase + File.separatorChar)
    }

    private fun inlineLocalAssets(doc: Document, baseDir: File) {
        val baseCanon = runCatching { baseDir.canonicalPath }.getOrDefault(baseDir.absolutePath)
        for (link in doc.select("link[rel=stylesheet][href]")) {
            val href = link.attr("href").trim()
            if (href.startsWith("http://") || href.startsWith("https://") || href.startsWith("//")) continue
            val f = File(baseDir, href)
            val fc = runCatching { f.canonicalPath }.getOrNull() ?: continue
            if (isWithinBaseDir(fc, baseCanon) && f.isFile && f.length() <= 512_000L) {
                link.replaceWith(Element("style").text(f.readText(Charsets.UTF_8)))
            }
        }
        for (script in doc.select("script[src]")) {
            val src = script.attr("src").trim()
            if (src.startsWith("http://") || src.startsWith("https://") || src.startsWith("//")) continue
            val f = File(baseDir, src)
            val fc = runCatching { f.canonicalPath }.getOrNull() ?: continue
            if (isWithinBaseDir(fc, baseCanon) && f.isFile && f.length() <= 1_024_000L) {
                script.removeAttr("src")
                script.text(f.readText(Charsets.UTF_8))
            }
        }
    }

    private fun escapeHtmlText(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    private fun applyVariablesToElement(root: Element?, vars: Map<String, String>) {
        if (root == null || vars.isEmpty()) return
        for (el in root.select("[data-var-text]")) {
            val k = el.attr("data-var-text").trim()
            vars[k]?.let { el.text(it) }
        }
        for (el in root.select("[data-var-src]")) {
            val k = el.attr("data-var-src").trim()
            vars[k]?.let { el.attr("src", it) }
        }
        val html = root.html()
        if (html.contains("{{")) {
            var replaced = html
            for ((k, v) in vars) {
                replaced = replaced.replace("{{$k}}", escapeHtmlText(v))
            }
            if (replaced != html) root.html(replaced)
        }
    }

    private fun injectVariablesIntoHead(doc: Document, vars: Map<String, String>) {
        if (vars.isEmpty()) return
        val cssVars = vars.entries.joinToString("") { (k, v) ->
            val safeKey = k.replace(Regex("[^A-Za-z0-9_-]"), "")
            val safeVal = v.replace(Regex("[;{}<>\\r\\n]"), "")
            if (safeKey.isNotEmpty()) "--hf-$safeKey:$safeVal;" else ""
        }
        val jsonVars = JSONObject(vars).toString()
            .replace("</", "<\\/")
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
        doc.head().append(
            "<style data-pi-vars=\"1\">:root{$cssVars}</style><script data-pi-vars=\"1\">window.__hyperframesVars=$jsonVars;window.__hfVariables=$jsonVars;</script>",
        )
    }
}
