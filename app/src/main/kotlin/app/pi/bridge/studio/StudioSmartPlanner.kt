package app.pi.bridge.studio

import android.content.Context
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import app.pi.bridge.MediaPathResolver
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pi Media Architecture v4 (Streamlined) — 3-Tier Router, 4-Check Passthrough Probe,
 * Multi-Instance Codec Probe, and Content-Addressed Segment Cache ([StudioSegmentCache]).
 */
object StudioSmartPlanner {

    private val MP4_COMPATIBLE_VIDEO_MIMES = setOf(
        "video/avc",
        "video/hevc",
        "video/av01",
        "video/mp4v-es",
    )

    private val MP4_COMPATIBLE_AUDIO_MIMES = setOf(
        "audio/mp4a-latm",
        "audio/mpeg",
        "audio/opus",
        "audio/flac",
    )

    data class StreamProbe(
        val hasVideo: Boolean = false,
        val videoMime: String? = null,
        val width: Int = 0,
        val height: Int = 0,
        val rotation: Int = 0,
        val colorTransfer: Int = -1,
        val hasAudio: Boolean = false,
        val audioMime: String? = null,
        val sampleRate: Int = 0,
        val channelCount: Int = 0,
        val durationMs: Long = 0L,
        val valid: Boolean = false,
        val profile: Int = -1,
        val colorStandard: Int = -1,
        val colorRange: Int = -1,
        val csdHash: String = "",
    )

    data class PassthroughDecision(
        val canTransmuxVideo: Boolean,
        val canTransmuxAudio: Boolean,
        val canSmartTrim: Boolean,
        val reason: String,
    )

    data class ExecutionPlan(
        val tier: StudioTimelineIr.RenderTier,
        val passthrough: PassthroughDecision,
        val parallelWorkers: Int,
        val estimatedCacheHit: Boolean,
        val segmentFingerprint: String,
        val clipProbes: List<StreamProbe>,
        val warnings: List<String>,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("tier", tier.id)
            .put("canTransmuxVideo", passthrough.canTransmuxVideo)
            .put("canTransmuxAudio", passthrough.canTransmuxAudio)
            .put("canSmartTrim", passthrough.canSmartTrim)
            .put("passthroughReason", passthrough.reason)
            .put("parallelWorkers", parallelWorkers)
            .put("estimatedCacheHit", estimatedCacheHit)
            .put("segmentFingerprint", segmentFingerprint)
            .put("warnings", JSONArray(warnings))
    }

    private fun hashCodecSpecificData(fmt: MediaFormat): String {
        val md = MessageDigest.getInstance("SHA-256")
        var any = false
        for (key in listOf("csd-0", "csd-1", "csd-2")) {
            val buf = runCatching { fmt.getByteBuffer(key) }.getOrNull() ?: continue
            val dup = buf.duplicate()
            val bytes = ByteArray(dup.remaining())
            dup.get(bytes)
            md.update(key.toByteArray(Charsets.US_ASCII))
            md.update(bytes)
            any = true
        }
        return if (any) md.digest().joinToString("") { "%02x".format(it) }.take(16) else ""
    }

    /** Fast (<2ms) header-only MediaExtractor probe for passthrough compatibility checks. */
    fun probeUri(context: Context, uri: Uri): StreamProbe {
        val extractor = MediaExtractor()
        return try {
            if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                extractor.setDataSource(uri.path!!)
            } else {
                extractor.setDataSource(context, uri, null)
            }
            var hasVideo = false
            var videoMime: String? = null
            var width = 0
            var height = 0
            var rotation = 0
            var colorTransfer = -1
            var profile = -1
            var colorStandard = -1
            var colorRange = -1
            var csdHash = ""
            var hasAudio = false
            var audioMime: String? = null
            var sampleRate = 0
            var channels = 0
            var durationMs = 0L

            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                    val d = fmt.getLong(MediaFormat.KEY_DURATION) / 1000L
                    if (d > durationMs) durationMs = d
                }
                if (mime.startsWith("video/") && !hasVideo) {
                    hasVideo = true
                    videoMime = mime
                    width = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else 0
                    height = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
                    rotation = if (fmt.containsKey(MediaFormat.KEY_ROTATION)) fmt.getInteger(MediaFormat.KEY_ROTATION) else 0
                    profile = if (fmt.containsKey(MediaFormat.KEY_PROFILE)) fmt.getInteger(MediaFormat.KEY_PROFILE) else -1
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        if (fmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                            colorTransfer = fmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                        }
                        if (fmt.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                            colorStandard = fmt.getInteger(MediaFormat.KEY_COLOR_STANDARD)
                        }
                        if (fmt.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                            colorRange = fmt.getInteger(MediaFormat.KEY_COLOR_RANGE)
                        }
                    }
                    csdHash = hashCodecSpecificData(fmt)
                } else if (mime.startsWith("audio/") && !hasAudio) {
                    hasAudio = true
                    audioMime = mime
                    sampleRate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
                    channels = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
                }
            }
            StreamProbe(
                hasVideo = hasVideo,
                videoMime = videoMime,
                width = width,
                height = height,
                rotation = rotation,
                colorTransfer = colorTransfer,
                hasAudio = hasAudio,
                audioMime = audioMime,
                sampleRate = sampleRate,
                channelCount = channels,
                durationMs = durationMs,
                valid = hasVideo || hasAudio,
                profile = profile,
                colorStandard = colorStandard,
                colorRange = colorRange,
                csdHash = csdHash,
            )
        } catch (_: Throwable) {
            StreamProbe(valid = false)
        } finally {
            runCatching { extractor.release() }
        }
    }

    /**
     * Pure, JVM unit-testable 4-check passthrough compatibility evaluator.
     * Never allows blind Media3 stream-copy across mismatched codecs/resolutions/rotations/HDR.
     */
    fun evaluatePassthrough(
        ir: StudioTimelineIr.TimelineIr,
        probes: List<StreamProbe>,
        explicitResize: Boolean = false,
    ): PassthroughDecision {
        if (ir.container !in setOf("mp4", "fmp4")) {
            return PassthroughDecision(false, false, false, "non_mp4_container")
        }
        if (ir.targetSizeMb != null || ir.bitrate > 0) {
            return PassthroughDecision(false, false, false, "target_bitrate_or_size_requested")
        }
        if (ir.hasHtmlGraphics) {
            return PassthroughDecision(false, false, false, "has_overlays_or_html")
        }
        if (ir.videoClips.isEmpty()) {
            return PassthroughDecision(false, false, false, "no_video_clips")
        }
        if (ir.videoClips.any { it.isImage }) {
            return PassthroughDecision(false, false, false, "contains_image_clip")
        }
        if (ir.videoClips.any { c ->
                abs(c.speed - 1f) > 0.01f ||
                    (c.rect != null && !c.rect.isFullFrame())
            }
        ) {
            return PassthroughDecision(false, false, false, "clip_has_video_effects")
        }
        if (explicitResize) {
            return PassthroughDecision(false, false, false, "explicit_resize_requested")
        }
        if (probes.size != ir.videoClips.size || probes.any { !it.valid || !it.hasVideo }) {
            return PassthroughDecision(false, false, false, "probe_unavailable_or_non_video")
        }
        if (!ir.videoMime.isNullOrBlank()) {
            val firstMime = probes.firstOrNull()?.videoMime
            if (firstMime != null && !firstMime.equals(ir.videoMime, ignoreCase = true)) {
                return PassthroughDecision(false, false, false, "requested_video_codec_change")
            }
        }
        val ref = probes.first()
        val refVideoMime = ref.videoMime?.lowercase().orEmpty()
        if (refVideoMime !in MP4_COMPATIBLE_VIDEO_MIMES) {
            return PassthroughDecision(false, false, false, "incompatible_source_video_codec")
        }
        // Check 1–5: codec MIME, dimensions, rotation, color metadata, profile, and CSD must match identically!
        val allVideoMatch = probes.all { p ->
            p.videoMime == ref.videoMime &&
                p.width == ref.width &&
                p.height == ref.height &&
                p.rotation == ref.rotation &&
                p.colorTransfer == ref.colorTransfer &&
                p.colorStandard == ref.colorStandard &&
                p.colorRange == ref.colorRange &&
                p.profile == ref.profile &&
                (probes.size == 1 || p.csdHash == ref.csdHash)
        }
        if (!allVideoMatch) {
            return PassthroughDecision(false, false, false, "stream_format_mismatch")
        }

        // Check contiguous sequential clips (no leading gap, overlaps, or gaps)
        val sortedPairs = ir.videoClips.zip(probes).sortedBy { it.first.timelineStartMs }
        if (sortedPairs.first().first.timelineStartMs > 40L) {
            return PassthroughDecision(false, false, false, "non_contiguous_timeline")
        }
        for (i in 1 until sortedPairs.size) {
            val (prev, prevProbe) = sortedPairs[i - 1]
            val prevDur = prev.durationMs ?: prevProbe.durationMs
            if (abs(sortedPairs[i].first.timelineStartMs - (prev.timelineStartMs + prevDur)) > 40L) {
                return PassthroughDecision(false, false, false, "non_contiguous_timeline")
            }
        }

        val requestedAudioCodecChange = !ir.audioMime.isNullOrBlank() &&
            ref.audioMime != null &&
            !ref.audioMime.equals(ir.audioMime, ignoreCase = true)
        val hasAudioEdits = ir.audioTracks.isNotEmpty() ||
            ir.audioBitrate > 0 ||
            requestedAudioCodecChange ||
            ir.videoClips.any {
                !it.hasAudio || abs(it.volume - 1f) > 0.01f || it.fadeInMs > 0L || it.fadeOutMs > 0L
            }
        val audioMimeCompatible = !ref.hasAudio ||
            (ref.audioMime?.lowercase() in MP4_COMPATIBLE_AUDIO_MIMES)
        val allAudioMatch = !hasAudioEdits && audioMimeCompatible && probes.all { p ->
            p.hasAudio == ref.hasAudio &&
                p.audioMime == ref.audioMime &&
                p.sampleRate == ref.sampleRate &&
                p.channelCount == ref.channelCount
        }

        val hasTrim = ir.videoClips.indices.any { idx ->
            val c = ir.videoClips[idx]
            val probeDur = probes.getOrNull(idx)?.durationMs ?: 0L
            c.inMs > 0L || c.outMs != null || (c.durationMs != null && probeDur > 0L && c.durationMs < probeDur - 40L)
        }
        if (hasTrim && (ir.videoClips.size > 1 || hasAudioEdits)) {
            return PassthroughDecision(false, false, false, "frame_accurate_trim_required")
        }
        val isSingleClipMp4 = ir.videoClips.size == 1 && ir.container in setOf("mp4", "fmp4")
        if (hasTrim && isSingleClipMp4) {
            return PassthroughDecision(false, false, false, "frame_accurate_single_trim")
        }
        return PassthroughDecision(
            canTransmuxVideo = true,
            canTransmuxAudio = allAudioMatch,
            canSmartTrim = false,
            reason = "compatible_lossless_transmux",
        )
    }

    /** Clean 3-tier selector based on IR capabilities + passthrough eligibility. */
    fun selectTier(
        ir: StudioTimelineIr.TimelineIr,
        passthrough: PassthroughDecision,
    ): StudioTimelineIr.RenderTier {
        if (passthrough.canTransmuxVideo) return StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH
        if (ir.hasHtmlGraphics && !ir.htmlIsStaticPromotable) {
            return StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES
        }
        return StudioTimelineIr.RenderTier.TIER_1_MEDIA3_HARDWARE
    }

    /** Probes hardware encoder max concurrent instances to safely scale parallel Tier-2 workers. */
    fun recommendParallelWorkers(
        videoMime: String,
        width: Int,
        height: Int,
        durationMs: Long,
        tier: StudioTimelineIr.RenderTier,
    ): Int {
        if (tier != StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES || durationMs < 8_000L) return 1
        val pixels = width.toLong() * height.toLong()
        if (pixels > 3840L * 2160L) return 1
        val maxSupported = runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            list.codecInfos
                .filter { it.isEncoder && !it.name.startsWith("OMX.google.") && !it.name.startsWith("c2.android.") }
                .filter { it.supportedTypes.any { t -> t.equals(videoMime, ignoreCase = true) } }
                .maxOfOrNull { info ->
                    val caps = info.getCapabilitiesForType(videoMime)
                    caps.maxSupportedInstances
                } ?: 1
        }.getOrDefault(1)
        return when {
            maxSupported >= 6 && pixels <= 1920L * 1080L -> 3
            maxSupported >= 4 -> 2
            else -> 1
        }
    }

    fun plan(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        baseDir: File?,
        explicitResize: Boolean = false,
    ): ExecutionPlan {
        val warnings = ArrayList<String>()
        val probes = ir.videoClips.map { clip ->
            if (clip.isImage) {
                StreamProbe(valid = false)
            } else {
                val uri = resolveMediaUri(context, baseDir, clip.src)
                probeUri(context, uri)
            }
        }
        val passthrough = evaluatePassthrough(ir, probes, explicitResize)
        val tier = selectTier(ir, passthrough)
        val fingerprint = computeInputFingerprint(context, ir, baseDir)
        val cacheHit = StudioSegmentCache.lookup(context, fingerprint) != null
        val targetMime = ir.videoMime ?: "video/avc"
        val workers = recommendParallelWorkers(targetMime, ir.width, ir.height, ir.durationMs, tier)
        if (tier == StudioTimelineIr.RenderTier.TIER_1_MEDIA3_HARDWARE && ir.htmlIsStaticPromotable) {
            warnings.add("已自动提升静态 HTML 为 Tier-1 单次绘制 GPU 纹理（零逐帧 WebView 重绘）。")
        }
        return ExecutionPlan(
            tier = tier,
            passthrough = passthrough,
            parallelWorkers = workers,
            estimatedCacheHit = cacheHit,
            segmentFingerprint = fingerprint,
            clipProbes = probes,
            warnings = warnings,
        )
    }

    fun resolveMediaUri(context: Context, baseDir: File?, src: String): Uri {
        val clean = src.trim()
        if (baseDir != null && !clean.startsWith("/") && !clean.startsWith("content://") && !clean.startsWith("file://")) {
            val local = File(baseDir, clean)
            if (local.isFile) {
                // Always enforce MediaPathResolver canonical allowlist + credential blocklist!
                val validated = MediaPathResolver.resolveExistingFile(context, local.path)
                return Uri.fromFile(validated)
            }
        }
        return MediaPathResolver.resolveInputUri(context, clean)
    }

    fun computeInputFingerprint(context: Context, ir: StudioTimelineIr.TimelineIr, baseDir: File?): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(ir.contentFingerprint().toByteArray(Charsets.UTF_8))
        for (c in ir.videoClips) {
            val uri = runCatching { resolveMediaUri(context, baseDir, c.src) }.getOrNull()
            if (uri?.scheme == "file" && uri.path != null) {
                val f = File(uri.path!!)
                md.update("F:${f.length()}:${f.lastModified()}|".toByteArray(Charsets.UTF_8))
            }
        }
        for (a in ir.audioTracks) {
            val uri = runCatching { resolveMediaUri(context, baseDir, a.src) }.getOrNull()
            if (uri?.scheme == "file" && uri.path != null) {
                val f = File(uri.path!!)
                md.update("AF:${f.length()}:${f.lastModified()}|".toByteArray(Charsets.UTF_8))
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }.take(28)
    }

    /** Conservative fixed MP4 container/moov/stbl overhead in bytes for tight targetSizeMb budgets. */
    internal const val FIXED_MP4_CONTAINER_OVERHEAD_BYTES = 24_000.0

    fun resolveEffectiveAudioBitrate(
        explicitAudioBitrate: Int = 0,
        targetSizeMb: Double? = null,
        durationMs: Long = 0L,
        hasAudio: Boolean = true,
    ): Int {
        if (!hasAudio) return 0
        if (explicitAudioBitrate > 0) return explicitAudioBitrate.coerceIn(24_000, 512_000)
        if (targetSizeMb != null && targetSizeMb > 0.0 && durationMs > 0L) {
            val targetBytes = targetSizeMb * 1_000_000.0
            val usableBytes = (targetBytes * 0.96 - FIXED_MP4_CONTAINER_OVERHEAD_BYTES)
                .coerceAtLeast(targetBytes * 0.50)
            val durationSec = (durationMs / 1000.0).coerceAtLeast(0.1)
            val totalBps = ((usableBytes * 8.0) / durationSec).roundToInt()
            return minOf(96_000, (totalBps * 0.16).roundToInt()).coerceIn(24_000, 128_000)
        }
        return 192_000
    }

    fun resolveTargetBitrate(
        width: Int,
        height: Int,
        fps: Int,
        quality: String,
        explicitBitrate: Int = 0,
        targetSizeMb: Double? = null,
        durationMs: Long = 0L,
        audioBitrate: Int = 192_000,
        hasAudio: Boolean = true,
    ): Int {
        if (explicitBitrate > 0) return explicitBitrate.coerceIn(48_000, 80_000_000)
        if (targetSizeMb != null && targetSizeMb > 0.0 && durationMs > 0L) {
            val targetBytes = targetSizeMb * 1_000_000.0
            val usablePayloadBytes = (targetBytes * 0.96 - FIXED_MP4_CONTAINER_OVERHEAD_BYTES)
                .coerceAtLeast(targetBytes * 0.50)
            val durationSec = (durationMs / 1000.0).coerceAtLeast(0.1)
            val effAudio = if (hasAudio) {
                resolveEffectiveAudioBitrate(audioBitrate, targetSizeMb, durationMs, hasAudio = true)
            } else {
                0
            }
            val audioBytes = (effAudio / 8.0) * durationSec
            val videoBytesBudget = (usablePayloadBytes - audioBytes).coerceAtLeast(16_000.0)
            // Reserve 22% headroom for hardware VBR / initial keyframe burst so pass 1 lands inside budget.
            val videoBps = ((videoBytesBudget * 8.0 / durationSec) * 0.78).roundToInt()
            return videoBps.coerceIn(48_000, 80_000_000)
        }
        val pixelsPerSec = width.toDouble() * height.toDouble() * fps.coerceAtLeast(15).toDouble()
        val bpp = when (quality.lowercase()) {
            "fast", "draft", "preview" -> 0.075
            "high", "studio", "master" -> 0.165
            else -> 0.115
        }
        return (pixelsPerSec * bpp).roundToInt().coerceIn(800_000, 50_000_000)
    }

    /**
     * Closed-loop bitrate scaling for a `targetSizeMb` retry pass once the actual output byte size
     * of the previous pass is known. Subtracts fixed MP4 container + audio byte costs before scaling
     * so small files (e.g. 0.5 MB) converge tightly within budget.
     */
    fun computeRetryVideoBitrate(
        currentVideoBps: Int,
        targetBytes: Long,
        actualBytes: Long,
        durationMs: Long,
        audioBitrateBps: Int,
        hasAudio: Boolean,
    ): Int {
        if (currentVideoBps <= 48_000 || actualBytes <= 0L || targetBytes <= 0L) return 48_000
        val durationSec = (durationMs / 1000.0).coerceAtLeast(0.1)
        val audioBytes = if (hasAudio && audioBitrateBps > 0) (audioBitrateBps / 8.0) * durationSec else 0.0
        val measuredVideoBytes = (actualBytes.toDouble() - FIXED_MP4_CONTAINER_OVERHEAD_BYTES - audioBytes)
            .coerceAtLeast(actualBytes.toDouble() * 0.35)
        val desiredVideoBytes = (targetBytes.toDouble() * 0.94 - FIXED_MP4_CONTAINER_OVERHEAD_BYTES - audioBytes)
            .coerceAtLeast(12_000.0)
        val scale = (desiredVideoBytes / measuredVideoBytes).coerceIn(0.18, 0.85)
        val scaled = (currentVideoBps * scale * 0.90).roundToInt()
        val guaranteedStepDown = (currentVideoBps * 0.82).roundToInt()
        return minOf(scaled, guaranteedStepDown).coerceIn(48_000, currentVideoBps)
    }
}

/**
 * 180MB LRU content-addressed MP4 segment cache hooked into [app.pi.ui.PiMemoryTrimmer].
 */
object StudioSegmentCache {
    const val CACHE_DIR_NAME = "pi_studio_seg_cache"
    private const val MAX_CACHE_BYTES = 180L * 1024L * 1024L

    fun cacheDir(context: Context): File =
        File(context.applicationContext.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }

    fun lookup(context: Context, fingerprint: String): File? {
        if (fingerprint.isBlank()) return null
        val file = File(cacheDir(context), "$fingerprint.mp4")
        if (!file.isFile || file.length() < 1024L) return null
        file.setLastModified(System.currentTimeMillis())
        return file
    }

    fun store(context: Context, fingerprint: String, renderedFile: File) {
        if (fingerprint.isBlank() || !renderedFile.isFile || renderedFile.length() > MAX_CACHE_BYTES / 2) return
        runCatching {
            val dir = cacheDir(context)
            val tmp = File(dir, "$fingerprint.${System.nanoTime()}.tmp")
            val dst = File(dir, "$fingerprint.mp4")
            try {
                renderedFile.copyTo(tmp, overwrite = true)
                if (!tmp.renameTo(dst)) {
                    if (dst.exists()) dst.delete()
                    tmp.renameTo(dst)
                }
            } finally {
                if (tmp.exists()) runCatching { tmp.delete() }
            }
            evictToLimit(dir, MAX_CACHE_BYTES)
        }
    }

    fun clear(context: Context, aggressive: Boolean = true): Long {
        val dir = File(context.applicationContext.cacheDir, CACHE_DIR_NAME)
        if (!dir.isDirectory) return 0L
        return if (aggressive) {
            var freed = 0L
            for (f in dir.listFiles().orEmpty()) {
                val len = f.length()
                if (f.delete()) freed += len
            }
            freed
        } else {
            evictToLimit(dir, MAX_CACHE_BYTES / 3L)
        }
    }

    private fun evictToLimit(dir: File, limitBytes: Long): Long {
        val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() }.orEmpty()
        var total = files.sumOf { it.length() }
        var freed = 0L
        for (f in files) {
            if (total <= limitBytes) break
            val len = f.length()
            if (f.delete()) {
                total -= len
                freed += len
            }
        }
        return freed
    }
}
