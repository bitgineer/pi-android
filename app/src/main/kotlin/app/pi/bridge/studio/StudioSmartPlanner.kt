package app.pi.bridge.studio

import android.content.Context
import android.media.MediaCodecInfo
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
        val chromaSubsampling: String = "",
        val bitDepth: Int = 8,
        val frameRate: Float = 0f,
        val decoderSupported: Boolean = true,
        val decoderIssue: String? = null,
    )

    internal data class AvcSpsInfo(
        val profileIdc: Int,
        val chromaSubsampling: String,
        val bitDepthLuma: Int,
    )

    /**
     * Pure-JVM ITU-T H.264 Table 7-1 SPS parser extracting `profile_idc`, `chroma_format_idc`
     * (`4:0:0` / `4:2:0` / `4:2:2` / `4:4:4`), and `bit_depth_luma` directly from `csd-0`.
     */
    internal fun parseAvcSpsInfo(csd0: ByteArray): AvcSpsInfo? {
        if (csd0.size < 4) return null
        // Locate NAL type 7 (SPS) across either Annex-B (00 00 01 / 00 00 00 01) or AVCC payloads
        var spsStart = -1
        var i = 0
        while (i < csd0.size - 3) {
            if (csd0[i].toInt() == 0 && csd0[i + 1].toInt() == 0) {
                val nalIdx = when {
                    csd0[i + 2].toInt() == 1 -> i + 3
                    i + 3 < csd0.size && csd0[i + 2].toInt() == 0 && csd0[i + 3].toInt() == 1 -> i + 4
                    else -> -1
                }
                if (nalIdx in csd0.indices && (csd0[nalIdx].toInt() and 0x1F) == 7) {
                    spsStart = nalIdx
                    break
                }
            }
            i++
        }
        if (spsStart < 0 && (csd0[0].toInt() and 0x1F) == 7) {
            spsStart = 0
        }
        if (spsStart < 0 || spsStart + 3 >= csd0.size) return null

        // Strip emulation prevention bytes (00 00 03 -> 00 00) for first 32 RBSP bytes
        val rbsp = ByteArray(32)
        var rbspLen = 0
        var zeros = 0
        var pos = spsStart + 1
        while (pos < csd0.size && rbspLen < rbsp.size) {
            val b = csd0[pos].toInt() and 0xFF
            if (zeros == 2 && b == 3) {
                zeros = 0
                pos++
                continue
            }
            rbsp[rbspLen++] = b.toByte()
            zeros = if (b == 0) zeros + 1 else 0
            pos++
        }
        if (rbspLen < 3) return null

        val profileIdc = rbsp[0].toInt() and 0xFF
        val isHighProfile = profileIdc == 100 || profileIdc == 110 || profileIdc == 122 ||
            profileIdc == 244 || profileIdc == 44 || profileIdc == 83 || profileIdc == 86 ||
            profileIdc == 118 || profileIdc == 128 || profileIdc == 138 || profileIdc == 139 ||
            profileIdc == 134 || profileIdc == 135
        if (!isHighProfile) {
            return AvcSpsInfo(profileIdc = profileIdc, chromaSubsampling = "4:2:0", bitDepthLuma = 8)
        }

        // Bit reader starting after profile_idc (byte 0), constraint_set_flags (byte 1), level_idc (byte 2)
        var bitPos = 24
        val totalBits = rbspLen * 8
        fun readBit(): Int {
            if (bitPos >= totalBits) return -1
            val v = (rbsp[bitPos ushr 3].toInt() ushr (7 - (bitPos and 7))) and 1
            bitPos++
            return v
        }
        fun readUe(): Int {
            var leadingZeros = 0
            while (leadingZeros < 24) {
                val b = readBit()
                if (b < 0) return -1
                if (b == 1) break
                leadingZeros++
            }
            var suffix = 0
            for (k in 0 until leadingZeros) {
                val b = readBit()
                if (b < 0) return -1
                suffix = (suffix shl 1) or b
            }
            return (1 shl leadingZeros) - 1 + suffix
        }

        val spsId = readUe()
        if (spsId < 0) return null
        val chromaIdc = readUe()
        val chroma = when (chromaIdc) {
            0 -> "4:0:0"
            1 -> "4:2:0"
            2 -> "4:2:2"
            3 -> "4:4:4"
            else -> when (profileIdc) {
                244, 44 -> "4:4:4"
                122 -> "4:2:2"
                else -> "4:2:0"
            }
        }
        if (chromaIdc == 3) readBit() // separate_colour_plane_flag
        val rawBitDepthMinus8 = readUe()
        val bitDepth = if (rawBitDepthMinus8 >= 0) 8 + rawBitDepthMinus8.coerceIn(0, 6) else if (profileIdc == 110) 10 else 8
        return AvcSpsInfo(profileIdc = profileIdc, chromaSubsampling = chroma, bitDepthLuma = bitDepth)
    }

    /**
     * Pure-JVM evaluator checking whether a probed video stream can be decoded by Android MediaCodec
     * (catching `yuv444p` / `High 4:4:4` / `4:2:2` / unsupported profiles BEFORE a 30s render fails with 3002).
     */
    internal fun evaluateVideoDecoderSupport(
        videoMime: String?,
        profile: Int,
        chromaSubsampling: String,
        bitDepth: Int,
        width: Int,
        height: Int,
        deviceSupportedProfiles: Set<Int>? = null,
        deviceSupportsSize: Boolean = true,
    ): Pair<Boolean, String?> {
        val mime = videoMime?.lowercase().orEmpty()
        if (mime.isEmpty()) return true to null
        val isAvc = mime == "video/avc"
        val isAvc444 = isAvc && (
            chromaSubsampling == "4:4:4" ||
                profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh444 ||
                profile == 244
            )
        if (isAvc444) {
            return false to "源视频为 H.264 High 4:4:4 (yuv444p)，Android 硬件与内置解码器均不支持（仅支持 4:2:0 / yuv420p）。"
        }
        val isAvc422 = isAvc && (
            chromaSubsampling == "4:2:2" ||
                profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh422 ||
                profile == 122
            )
        if (isAvc422 && (deviceSupportedProfiles == null || profile !in deviceSupportedProfiles)) {
            return false to "源视频为 H.264 High 4:2:2 (yuv422p)，当前设备解码器不支持（仅支持 4:2:0 / yuv420p）。"
        }
        val isAvc10Bit = isAvc && (
            bitDepth >= 10 ||
                profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10 ||
                profile == 110
            )
        if (isAvc10Bit && (deviceSupportedProfiles == null || (profile > 0 && profile !in deviceSupportedProfiles))) {
            return false to "源视频为 H.264 High 10-bit (yuv420p10le)，当前设备 H.264 解码器不支持（请转为 8-bit yuv420p 或 HEVC 10-bit）。"
        }
        if (deviceSupportedProfiles != null && deviceSupportedProfiles.isEmpty()) {
            return false to "当前设备缺少 `$mime` 视频解码器。"
        }
        if (profile > 0 && deviceSupportedProfiles != null && deviceSupportedProfiles.isNotEmpty() && profile !in deviceSupportedProfiles) {
            return false to "源视频编码档位（$mime profile=$profile）不被当前设备解码器支持。"
        }
        if (!deviceSupportsSize && width > 0 && height > 0) {
            return false to "源视频分辨率 ${width}×${height} 超出当前设备 `$mime` 解码器上限。"
        }
        return true to null
    }

    private fun queryDeviceDecoderCapabilities(
        videoMime: String,
        width: Int,
        height: Int,
    ): Pair<Set<Int>, Boolean> = runCatching {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val profiles = HashSet<Int>()
        var sizeOk = false
        var anyDecoder = false
        for (info in list.codecInfos) {
            if (info.isEncoder) continue
            val matchedType = info.supportedTypes.firstOrNull { it.equals(videoMime, ignoreCase = true) } ?: continue
            anyDecoder = true
            val caps = runCatching { info.getCapabilitiesForType(matchedType) }.getOrNull() ?: continue
            caps.profileLevels?.forEach { pl -> profiles.add(pl.profile) }
            val vCaps = caps.videoCapabilities
            if (vCaps == null || width <= 0 || height <= 0 ||
                vCaps.isSizeSupported(width, height) || vCaps.isSizeSupported(height, width)
            ) {
                sizeOk = true
            }
        }
        if (!anyDecoder) emptySet<Int>() to false else profiles to sizeOk
    }.getOrElse { emptySet<Int>() to true }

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

    private val probeCacheLock = Any()
    private val probeCache = object : LinkedHashMap<String, StreamProbe>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, StreamProbe>?): Boolean = size > 64
    }

    /** Clears cached stream header probes (wired into PiStudioEngine.trimMemory & clearCache). */
    fun clearProbeCache() {
        synchronized(probeCacheLock) { probeCache.clear() }
    }

    /** Fast (<2ms) header-only MediaExtractor probe for passthrough compatibility checks (cached by file fingerprint). */
    fun probeUri(context: Context, uri: Uri): StreamProbe {
        val cacheKey = app.pi.bridge.media.MediaExecutionScheduler.computeSourceFingerprint(context, uri)
        if (cacheKey != null) {
            synchronized(probeCacheLock) { probeCache[cacheKey] }?.let { return it }
        }
        val extractor = MediaExtractor()
        return try {
            val filePath = uri.path?.takeIf { uri.scheme == "file" && it.isNotBlank() }
            if (filePath != null) {
                extractor.setDataSource(filePath)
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

            var chromaSubsampling = ""
            var bitDepth = 8
            var frameRate = 0f
            var decoderSupported = true
            var decoderIssue: String? = null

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
                    if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        frameRate = runCatching { fmt.getFloat(MediaFormat.KEY_FRAME_RATE) }.getOrNull()
                            ?: runCatching { fmt.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }.getOrNull()
                            ?: 0f
                    }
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
                    if (mime.equals("video/avc", ignoreCase = true)) {
                        val csd0Buf = runCatching { fmt.getByteBuffer("csd-0") }.getOrNull()
                        if (csd0Buf != null) {
                            val dup = csd0Buf.duplicate()
                            val csdBytes = ByteArray(dup.remaining())
                            dup.get(csdBytes)
                            parseAvcSpsInfo(csdBytes)?.let { sps ->
                                chromaSubsampling = sps.chromaSubsampling
                                bitDepth = sps.bitDepthLuma
                            }
                        }
                    }
                    val (devProfiles, devSizeOk) = queryDeviceDecoderCapabilities(mime, width, height)
                    val (ok, issue) = evaluateVideoDecoderSupport(
                        videoMime = mime,
                        profile = profile,
                        chromaSubsampling = chromaSubsampling,
                        bitDepth = bitDepth,
                        width = width,
                        height = height,
                        deviceSupportedProfiles = devProfiles.takeIf { it.isNotEmpty() },
                        deviceSupportsSize = devSizeOk,
                    )
                    decoderSupported = ok
                    decoderIssue = issue
                } else if (mime.startsWith("audio/") && !hasAudio) {
                    hasAudio = true
                    audioMime = mime
                    sampleRate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
                    channels = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
                }
            }
            val probe = StreamProbe(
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
                chromaSubsampling = chromaSubsampling,
                bitDepth = bitDepth,
                frameRate = frameRate,
                decoderSupported = decoderSupported,
                decoderIssue = decoderIssue,
            )
            if (cacheKey != null && probe.valid) {
                synchronized(probeCacheLock) { probeCache[cacheKey] = probe }
            }
            probe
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
        if (ir.videoEffects.isNotEmpty() || ir.hdrMode != "auto") {
            return PassthroughDecision(false, false, false, "has_video_effects")
        }
        if (ir.iFrameIntervalSec != null || ir.maxBFrames != null || ir.portraitEncoding || ir.retainUltraHdr) {
            return PassthroughDecision(false, false, false, "custom_encoder_settings")
        }
        if (ir.videoClips.isEmpty()) {
            return PassthroughDecision(false, false, false, "no_video_clips")
        }
        if (ir.videoClips.any { it.isImage }) {
            return PassthroughDecision(false, false, false, "contains_image_clip")
        }
        if (ir.videoClips.any { c ->
                abs(c.speed - 1f) > 0.01f ||
                    c.speedSegments.isNotEmpty() ||
                    c.flattenSlowMotion ||
                    c.videoEffects.isNotEmpty() ||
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
            ir.audioEffects.isNotEmpty() ||
            ir.audioBitrate > 0 ||
            requestedAudioCodecChange ||
            ir.videoClips.any {
                !it.hasAudio ||
                    abs(it.volume - 1f) > 0.01f ||
                    it.fadeInMs > 0L ||
                    it.fadeOutMs > 0L ||
                    it.audioEffects.isNotEmpty() ||
                    it.speedSegments.isNotEmpty()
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

    /**
     * Always uses a single Media3 hardware pipeline pass (`1` worker): multiple offscreen WebViews
     * contend on Android's single UI main thread, multiply Chromium RAM, and risk mismatched
     * MediaCodec SPS/PPS headers during blind transmux splicing.
     */
    @Suppress("UNUSED_PARAMETER")
    fun recommendParallelWorkers(
        videoMime: String,
        width: Int,
        height: Int,
        durationMs: Long,
        tier: StudioTimelineIr.RenderTier,
    ): Int = 1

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
            val vPath = uri?.path?.takeIf { uri.scheme == "file" }
            if (vPath != null) {
                val f = File(vPath)
                md.update("F:${f.length()}:${f.lastModified()}|".toByteArray(Charsets.UTF_8))
            }
        }
        for (a in ir.audioTracks) {
            val uri = runCatching { resolveMediaUri(context, baseDir, a.src) }.getOrNull()
            val aPath = uri?.path?.takeIf { uri.scheme == "file" }
            if (aPath != null) {
                val f = File(aPath)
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
