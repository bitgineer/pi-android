package app.pi.bridge

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import app.pi.bridge.media.AudioDspMath
import app.pi.bridge.media.MediaAnalyzerEngine
import app.pi.bridge.media.PiMuxerFactory
import app.pi.bridge.studio.PiStudioEngine
import app.pi.bridge.studio.StudioGpuEffects
import app.pi.bridge.studio.StudioSmartPlanner
import app.pi.bridge.studio.StudioTimelineIr
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Pure-JVM unit tests for Pi Media Architecture (Streamlined 3-Tier Media3 + HyperFrames):
 * - StudioTimelineIr (HyperFrames HTML compilation, Media3 Timeline JSON parsing, static HTML promotion, duckWindows, SHA-256 fingerprinting)
 * - StudioSmartPlanner (4-check passthrough safety, 3-tier routing, bitrate ladder & targetSizeMb)
 * - StudioGpuEffects deterministic clock shim & clip-local/global audio gain/duck processor
 * - MediaAnalyzerEngine helpers (balanced timeline strip columns, pixel & normalized scan regions)
 * - Dual-system pimedia CLI wrapper generation (Ubuntu PRoot + Native Termux, zero env shebang)
 * - MediaJobManager multi-hook cancellation, PiMuxerFactory HDR/OpusHead, WebViewLocalMediaResponder origin checks
 */
@OptIn(UnstableApi::class)
class StudioV4EngineTest {

    // ------------------------- 1. StudioTimelineIr: HyperFrames HTML Compiler ----

    @Test
    fun `compileHyperFramesHtml preserves video audio attributes, playback rate, audio tracks, and variable substitution`() {
        val html = """
            <!doctype html>
            <html>
            <head><title>Promo</title></head>
            <body>
              <div data-composition-id="launch" data-width="1080" data-height="1920" data-fps="60" data-duration="6s">
                <section data-scene-id="intro" data-start="0s" data-duration="3s">
                  <h1>{{headline}}</h1>
                  <video id="hero" src="/workspace/clip1.mp4" data-start="0s" data-in="1s" data-out="4s" data-playback-rate="1.5" data-has-audio="false" data-volume="0.8"></video>
                </section>
                <section data-scene-id="outro" data-start="3s" data-duration="3s">
                  <p data-var-text="tagline">Placeholder</p>
                </section>
                <audio id="bgm" src="/workspace/bgm.m4a" data-start="0s" data-duration="6s" data-volume="0.6" data-fade-in="500ms" data-fade-out="800ms" data-auto-duck="true" loop></audio>
              </div>
            </body>
            </html>
        """.trimIndent()

        val overrides = JSONObject().put(
            "variables",
            JSONObject()
                .put("headline", "Pi Studio")
                .put("tagline", "Zero-Copy Hardware Engine"),
        )
        val ir = StudioTimelineIr.compileHyperFramesHtml(html, baseDir = null, overrides = overrides)

        assertEquals("launch", ir.compositionId)
        assertEquals(1080, ir.width)
        assertEquals(1920, ir.height)
        assertEquals(60, ir.fps)
        assertEquals(6000L, ir.durationMs)
        assertEquals(2, ir.sceneSlots.size)
        assertEquals("intro", ir.sceneSlots[0].id)
        assertEquals(3000L, ir.sceneSlots[1].startMs)

        // Video attributes: data-playback-rate & data-has-audio="false"
        assertEquals(1, ir.videoClips.size)
        val clip = ir.videoClips[0]
        assertEquals("hero", clip.id)
        assertEquals(1000L, clip.inMs)
        assertEquals(4000L, clip.outMs)
        assertEquals(1.5f, clip.speed, 1e-4f)
        assertFalse("data-has-audio=false must mute video clip", clip.hasAudio)

        // Audio track MUST always be preserved even when HTML graphics exist!
        assertEquals(1, ir.audioTracks.size)
        val bgm = ir.audioTracks[0]
        assertEquals("bgm", bgm.id)
        assertEquals(0.6f, bgm.volume, 1e-4f)
        assertEquals(500L, bgm.fadeInMs)
        assertEquals(800L, bgm.fadeOutMs)
        assertTrue(bgm.loop)
        assertTrue(bgm.autoDuck)

        // Variable substitution applied in assembled HTML
        assertNotNull(ir.assembledHtml)
        val assembledHtml = ir.assembledHtml!!
        assertTrue(assembledHtml.contains("Pi Studio"))
        assertTrue(assembledHtml.contains("Zero-Copy Hardware Engine"))
        assertTrue(ir.hasHtmlGraphics)
        assertFalse(ir.hasBlockingErrors())

        // Mutating HTML content changes SHA-256 fingerprint deterministically
        val irChanged = StudioTimelineIr.compileHyperFramesHtml(
            html.replace("Promo", "Promo v2"),
            baseDir = null,
            overrides = overrides,
        )
        assertNotEquals(ir.contentFingerprint(), irChanged.contentFingerprint())
    }

    @Test
    fun `isHtmlStaticPromotable promotes pure static HTML overlays and rejects dynamic scripts or animations`() {
        val staticBanner = """
            <html><body>
              <div style="position:fixed;bottom:48px;left:48px;color:#fff;font-size:48px;">
                Chapter 01 · Sunrise
              </div>
            </body></html>
        """.trimIndent()
        assertTrue("Static HTML title card must be promoted to Tier-1", StudioTimelineIr.isHtmlStaticPromotable(staticBanner))

        val cssAnimated = """
            <html><head><style>@keyframes pop { from { opacity: 0 } to { opacity: 1 } } .t { animation: pop 1s; }</style></head>
            <body><div class="t">Animated</div></body></html>
        """.trimIndent()
        assertFalse("CSS @keyframes must stay on Tier-2 HyperFrames OES", StudioTimelineIr.isHtmlStaticPromotable(cssAnimated))

        val jsSeek = """
            <html><body><div id="c">0</div><script>window.__hf = { seek(ms) { c.textContent = ms; } };</script></body></html>
        """.trimIndent()
        assertFalse("Scripted seek HTML must stay on Tier-2 HyperFrames OES", StudioTimelineIr.isHtmlStaticPromotable(jsSeek))

        val forcedStatic = """<div data-static="true"><script>console.log('init')</script></div>"""
        assertTrue("Explicit data-static=true must force Tier-1 static promotion", StudioTimelineIr.isHtmlStaticPromotable(forcedStatic))

        val forcedDynamic = """<div data-dynamic="true">Static text</div>"""
        assertFalse("Explicit data-dynamic=true must opt out of static promotion", StudioTimelineIr.isHtmlStaticPromotable(forcedDynamic))
    }

    @Test
    fun `parseTimelineJson parses clips, audio duckWindows, MIME aliases, warns on deprecated visual fields, and has stable fingerprint`() {
        // Video & audio MIME aliases
        assertEquals("video/hevc", StudioTimelineIr.normalizeVideoMime("h265"))
        assertEquals("video/hevc", StudioTimelineIr.normalizeVideoMime("hevc"))
        assertEquals("video/avc", StudioTimelineIr.normalizeVideoMime("h264"))
        assertEquals("video/av01", StudioTimelineIr.normalizeVideoMime("av1"))
        assertNull(StudioTimelineIr.normalizeVideoMime("auto"))
        assertNull(StudioTimelineIr.normalizeVideoMime("invalid_codec"))
        assertEquals("audio/mp4a-latm", StudioTimelineIr.normalizeAudioMime("aac"))

        val spec = JSONObject()
            .put("width", 1081) // odd -> must align even to 1082
            .put("height", 1920)
            .put("fps", 30)
            .put("videoMime", "hevc")
            .put(
                "clips",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("source", "/w/red.mp4")
                            .put("startMs", 1000)
                            .put("endMs", 2500)
                            .put("gain", 0.25),
                    )
                    .put(
                        JSONObject()
                            .put("source", "/w/blue.mp4")
                            .put("durationMs", 1500),
                    ),
            )
            .put(
                "audioTracks",
                JSONArray().put(
                    JSONObject()
                        .put("source", "/w/long_bgm.wav")
                        .put("gain", 0.3)
                        .put("autoDuck", true)
                        .put(
                            "duckWindows",
                            JSONArray().put(JSONArray().put(400).put(1800)),
                        ),
                ),
            )

        val ir1 = StudioTimelineIr.parseTimelineJson(spec)
        val ir2 = StudioTimelineIr.parseTimelineJson(spec)
        assertEquals(1082, ir1.width)
        assertEquals(1920, ir1.height)
        assertEquals("video/hevc", ir1.videoMime)
        assertEquals(2, ir1.videoClips.size)
        assertEquals(1000L, ir1.videoClips[0].inMs)
        assertEquals(2500L, ir1.videoClips[0].outMs)
        assertEquals(1500L, ir1.videoClips[0].durationMs)
        assertEquals(0.25f, ir1.videoClips[0].volume, 1e-4f)
        assertEquals(1500L, ir1.videoClips[1].timelineStartMs)
        assertEquals(3000L, ir1.durationMs)
        assertEquals(1, ir1.audioTracks.size)
        assertEquals(0.3f, ir1.audioTracks[0].volume, 1e-4f)
        assertEquals(listOf(400L..1800L), ir1.audioTracks[0].duckWindowsMs)
        assertFalse(ir1.hasBlockingErrors())
        assertEquals(ir1.contentFingerprint(), ir2.contentFingerprint())

        // Mutating fps changes fingerprint deterministically
        val mutated = JSONObject(spec.toString()).put("fps", 60)
        assertNotEquals(ir1.contentFingerprint(), StudioTimelineIr.parseTimelineJson(mutated).contentFingerprint())

        // Legacy CapCut fields emit a non-blocking warning guiding callers to HyperFrames
        val legacySpec = JSONObject(spec.toString())
            .put("colorGrade", "cinema")
            .put("subtitles", JSONArray().put(JSONObject().put("text", "Hi")))
        val legacyIr = StudioTimelineIr.parseTimelineJson(legacySpec)
        assertTrue(legacyIr.issues.any { it.rule == "use-hyperframes-for-visual-effects" && it.severity == "warning" })
        assertFalse(legacyIr.hasBlockingErrors())

        // Empty timeline produces a blocking lint error
        val emptyIr = StudioTimelineIr.parseTimelineJson(JSONObject())
        assertTrue(emptyIr.hasBlockingErrors())

        // Contradictory startMs >= endMs produces blocking invalid-trim-range error
        val badRange = JSONObject().put(
            "clips",
            JSONArray().put(
                JSONObject().put("source", "/w/a.mp4").put("startMs", 3000).put("endMs", 1000),
            ),
        )
        val badIr = StudioTimelineIr.parseTimelineJson(badRange)
        assertTrue(badIr.hasBlockingErrors())
        assertTrue(badIr.issues.any { it.rule == "invalid-trim-range" })

        // duckWindows accepts both [startMs, endMs] arrays and {startMs, endMs} objects, and warns on malformed entries
        val mixedDuckSpec = JSONObject()
            .put("clips", JSONArray().put(JSONObject().put("source", "/w/a.mp4").put("durationMs", 5000)))
            .put(
                "audioTracks",
                JSONArray().put(
                    JSONObject()
                        .put("source", "/w/bgm.m4a")
                        .put(
                            "duckWindows",
                            JSONArray()
                                .put(JSONArray().put(400).put(1800))
                                .put(JSONObject().put("startMs", 2200).put("endMs", 3600))
                                .put(JSONArray().put(3000).put(1000))
                                .put("bad"),
                        ),
                ),
            )
        val mixedDuckIr = StudioTimelineIr.parseTimelineJson(mixedDuckSpec)
        assertEquals(listOf(400L..1800L, 2200L..3600L), mixedDuckIr.audioTracks[0].duckWindowsMs)
        assertTrue(mixedDuckIr.audioTracks[0].autoDuck)
        assertEquals(2, mixedDuckIr.issues.count { it.rule == "invalid-duck-window" && it.severity == "warning" })
        assertFalse(mixedDuckIr.hasBlockingErrors())
    }

    // ------------------------- 2. StudioSmartPlanner: 4-Check Passthrough & 3-Tier Routing ----

    private fun probe1080p(
        mime: String = "video/avc",
        w: Int = 1920,
        h: Int = 1080,
        rot: Int = 0,
        colorTransfer: Int = 3,
        durationMs: Long = 5000L,
        audioMime: String = "audio/mp4a-latm",
        sampleRate: Int = 48000,
        channels: Int = 2,
    ) = StudioSmartPlanner.StreamProbe(
        hasVideo = true,
        videoMime = mime,
        width = w,
        height = h,
        rotation = rot,
        colorTransfer = colorTransfer,
        hasAudio = true,
        audioMime = audioMime,
        sampleRate = sampleRate,
        channelCount = channels,
        durationMs = durationMs,
        valid = true,
    )

    @Test
    fun `evaluatePassthrough enables lossless transmux only when all 4 stream invariants match`() {
        // 1. Two identical contiguous clips -> Tier 0 compatible_lossless_transmux
        val concatIr = StudioTimelineIr.TimelineIr(
            videoClips = listOf(
                StudioTimelineIr.VideoClipIr("c1", "/w/1.mp4", timelineStartMs = 0L, durationMs = 5000L),
                StudioTimelineIr.VideoClipIr("c2", "/w/2.mp4", timelineStartMs = 5000L, durationMs = 5000L),
            ),
        )
        val pConcat = StudioSmartPlanner.evaluatePassthrough(concatIr, listOf(probe1080p(), probe1080p()))
        assertTrue(pConcat.canTransmuxVideo)
        assertTrue(pConcat.canTransmuxAudio)
        assertFalse(pConcat.canSmartTrim)
        assertEquals("compatible_lossless_transmux", pConcat.reason)
        assertEquals(StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH, StudioSmartPlanner.selectTier(concatIr, pConcat))

        // 2. Single trimmed MP4 -> requires frame-accurate encode so long-GOP sources never round 1s up to 5s
        val trimIr = StudioTimelineIr.TimelineIr(
            container = "mp4",
            videoClips = listOf(
                StudioTimelineIr.VideoClipIr("c1", "/w/1.mp4", inMs = 1200L, outMs = 4200L, durationMs = 3000L),
            ),
        )
        val pTrim = StudioSmartPlanner.evaluatePassthrough(trimIr, listOf(probe1080p()))
        assertFalse(pTrim.canTransmuxVideo)
        assertEquals("frame_accurate_single_trim", pTrim.reason)

        // 2b. targetSizeMb or non-mp4 container (wav) must also reject passthrough
        assertEquals(
            "target_bitrate_or_size_requested",
            StudioSmartPlanner.evaluatePassthrough(concatIr.copy(targetSizeMb = 0.5), listOf(probe1080p(), probe1080p())).reason,
        )
        assertEquals(
            "non_mp4_container",
            StudioSmartPlanner.evaluatePassthrough(concatIr.copy(container = "wav"), listOf(probe1080p(), probe1080p())).reason,
        )

        // 3. Mismatched codec / width / rotation / HDR -> MUST reject passthrough cleanly!
        assertEquals(
            "stream_format_mismatch",
            StudioSmartPlanner.evaluatePassthrough(concatIr, listOf(probe1080p(mime = "video/avc"), probe1080p(mime = "video/hevc"))).reason,
        )
        assertEquals(
            "stream_format_mismatch",
            StudioSmartPlanner.evaluatePassthrough(concatIr, listOf(probe1080p(w = 1920), probe1080p(w = 1280))).reason,
        )
        assertEquals(
            "stream_format_mismatch",
            StudioSmartPlanner.evaluatePassthrough(concatIr, listOf(probe1080p(rot = 0), probe1080p(rot = 90))).reason,
        )
        assertEquals(
            "stream_format_mismatch",
            StudioSmartPlanner.evaluatePassthrough(concatIr, listOf(probe1080p(colorTransfer = 3), probe1080p(colorTransfer = 6))).reason,
        )

        // 4. HyperFrames HTML graphics reject passthrough
        val htmlIr = concatIr.copy(hasHtmlGraphics = true, htmlIsStaticPromotable = false)
        val pHtml = StudioSmartPlanner.evaluatePassthrough(htmlIr, listOf(probe1080p(), probe1080p()))
        assertFalse(pHtml.canTransmuxVideo)
        assertEquals("has_overlays_or_html", pHtml.reason)
    }

    @Test
    fun `selectTier routes accurately across all 3 tiers and resolveTargetBitrate honors ladder and targetSizeMb`() {
        val noPass = StudioSmartPlanner.PassthroughDecision(false, false, false, "test")
        val yesPass = StudioSmartPlanner.PassthroughDecision(true, true, false, "compatible_lossless_transmux")

        val baseIr = StudioTimelineIr.TimelineIr()
        assertEquals(StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH, StudioSmartPlanner.selectTier(baseIr, yesPass))
        assertEquals(StudioTimelineIr.RenderTier.TIER_1_MEDIA3_HARDWARE, StudioSmartPlanner.selectTier(baseIr, noPass))
        assertEquals(
            StudioTimelineIr.RenderTier.TIER_1_MEDIA3_HARDWARE,
            StudioSmartPlanner.selectTier(baseIr.copy(hasHtmlGraphics = true, htmlIsStaticPromotable = true), noPass),
        )
        assertEquals(
            StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES,
            StudioSmartPlanner.selectTier(baseIr.copy(hasHtmlGraphics = true, htmlIsStaticPromotable = false), noPass),
        )

        // Bitrate ladder: fast < balanced < high
        val brFast = StudioSmartPlanner.resolveTargetBitrate(1080, 1920, 30, "fast")
        val brBalanced = StudioSmartPlanner.resolveTargetBitrate(1080, 1920, 30, "balanced")
        val brHigh = StudioSmartPlanner.resolveTargetBitrate(1080, 1920, 30, "high")
        assertTrue("Expected fast < balanced < high ($brFast < $brBalanced < $brHigh)", brFast < brBalanced && brBalanced < brHigh)

        // Explicit targetSizeMb calculation (subtracts fixed MP4 container + 4% muxer slack + audio + 22% VBR headroom)
        val brTarget = StudioSmartPlanner.resolveTargetBitrate(
            width = 1080,
            height = 1920,
            fps = 30,
            quality = "balanced",
            targetSizeMb = 10.0,
            durationMs = 10_000L,
            audioBitrate = 192_000,
        )
        assertEquals(5_825_664, brTarget)

        // Small targetSizeMb (0.05 MB over 5s = 80 kbps total) must scale both audio & video down cleanly
        val smallAudio = StudioSmartPlanner.resolveEffectiveAudioBitrate(
            explicitAudioBitrate = 0,
            targetSizeMb = 0.05,
            durationMs = 5_000L,
        )
        val smallVideo = StudioSmartPlanner.resolveTargetBitrate(
            width = 640,
            height = 360,
            fps = 24,
            quality = "fast",
            targetSizeMb = 0.05,
            durationMs = 5_000L,
            audioBitrate = smallAudio,
        )
        assertEquals(24_000, smallAudio)
        assertTrue("Expected low video bitrate for 0.05MB target, got $smallVideo", smallVideo in 48_000..60_000)
    }

    @Test
    fun `HyperFrames timed clips disable static promotion, honor durationMs override, warn dimension mismatch, and inject deterministic clock shim`() {
        val html = """
            <!doctype html>
            <html><body>
              <div id="root" data-composition-id="repro" data-width="1080" data-height="1920" data-fps="30" data-duration="9.6">
                <div id="c1" class="clip" data-start="0" data-duration="4.8">SHOT ONE</div>
                <div id="c2" class="clip" data-start="4.8" data-duration="4.8">SHOT TWO</div>
              </div>
            </body></html>
        """.trimIndent()

        assertFalse(
            "HTML with timed .clip[data-start] must NOT be promoted to single-frame static Tier-1",
            StudioTimelineIr.isHtmlStaticPromotable(html),
        )

        val overrides = JSONObject()
            .put("width", 270)
            .put("height", 480)
            .put("durationMs", 2500)
        val ir = StudioTimelineIr.compileHyperFramesHtml(html, baseDir = null, overrides = overrides)
        assertEquals(270, ir.width)
        assertEquals(480, ir.height)
        assertEquals(1080, ir.authoredWidth)
        assertEquals(1920, ir.authoredHeight)
        assertEquals(2500L, ir.durationMs)
        assertFalse(ir.htmlIsStaticPromotable)
        assertTrue(
            "Dimension mismatch 1080x1920 -> 270x480 must emit warning",
            ir.issues.any { it.rule == "dimension-mismatch" },
        )

        val shimmed = StudioGpuEffects.injectDeterministicClockShim(
            html = html,
            authoredW = 1080,
            authoredH = 1920,
            renderW = 270,
            renderH = 480,
            transparentBg = false,
        )
        assertTrue(shimmed.contains(".pi-hf-clip-hidden"))
        assertTrue(shimmed.contains("syncTimedClips"))
        assertTrue(shimmed.contains("transform:scale(0.25,0.25)"))
        assertTrue(shimmed.contains("__piStudioWaitReady"))
        assertTrue(shimmed.contains("__piStudioSeekPending"))
    }

    @Test
    fun `startMs on subsequent clips sets timelineStartMs and HTML video inside timed clip inherits data-in`() {
        val spec = JSONObject().put(
            "clips",
            JSONArray()
                .put(JSONObject().put("source", "/w/clipB.mp4").put("durationMs", 2000))
                .put(JSONObject().put("source", "/w/clipBlack.mp4").put("startMs", 1400).put("durationMs", 2000)),
        )
        val ir = StudioTimelineIr.parseTimelineJson(spec)
        assertFalse("Omitted width/height must mark hasExplicitSize=false", ir.hasExplicitSize)
        assertEquals(0L, ir.videoClips[1].inMs)
        assertEquals(1400L, ir.videoClips[1].timelineStartMs)
        assertTrue(ir.videoClips[1].hasExplicitTimelineStart)
        assertEquals(3400L, ir.durationMs)

        // HTML <video> inside a timed .clip inherits parent data-start/data-duration and honors data-in
        val html = """
            <!doctype html>
            <html><body>
              <div data-composition-id="v" data-width="640" data-height="360" data-duration="3s">
                <div class="clip" data-start="1s" data-duration="2s">
                  <video src="/w/src.mp4" data-in="4.5s"></video>
                </div>
              </div>
            </body></html>
        """.trimIndent()
        val htmlIr = StudioTimelineIr.compileHyperFramesHtml(html, baseDir = null)
        assertEquals(1, htmlIr.videoClips.size)
        assertEquals(1000L, htmlIr.videoClips[0].timelineStartMs)
        assertEquals(2000L, htmlIr.videoClips[0].durationMs)
        assertEquals(4500L, htmlIr.videoClips[0].inMs)
        assertEquals(6500L, htmlIr.videoClips[0].outMs)
    }

    // ------------------------- 3. MediaAnalyzerEngine Helpers ----

    @Test
    fun `MediaAnalyzerEngine computeBalancedStripColumns and parseScanRegionNormalized handle pixel and fractional coords`() {
        assertEquals(1, MediaAnalyzerEngine.computeBalancedStripColumns(1))
        assertEquals(4, MediaAnalyzerEngine.computeBalancedStripColumns(4))
        assertEquals(4, MediaAnalyzerEngine.computeBalancedStripColumns(8))
        assertEquals(3, MediaAnalyzerEngine.computeBalancedStripColumns(9))
        assertEquals(5, MediaAnalyzerEngine.computeBalancedStripColumns(10))
        assertEquals(6, MediaAnalyzerEngine.computeBalancedStripColumns(12))
        assertEquals(2, MediaAnalyzerEngine.computeBalancedStripColumns(12, requestedColumns = 2))

        // Normalized [0..1] region
        val norm = MediaAnalyzerEngine.parseScanRegionNormalized(
            JSONObject().put("x", 0.25).put("y", 0.5).put("w", 0.5).put("h", 0.25),
            inputWidth = 1000,
            inputHeight = 2000,
        )
        assertEquals(0.25, norm.x, 1e-6)
        assertEquals(0.50, norm.y, 1e-6)
        assertEquals(0.50, norm.w, 1e-6)
        assertEquals(0.25, norm.h, 1e-6)

        // Pixel-space region {x: 200, y: 400, width: 500, height: 1000} on 1000x2000 frame
        val pix = MediaAnalyzerEngine.parseScanRegionNormalized(
            JSONObject().put("x", 200).put("y", 400).put("width", 500).put("height", 1000),
            inputWidth = 1000,
            inputHeight = 2000,
        )
        assertEquals(0.20, pix.x, 1e-6)
        assertEquals(0.20, pix.y, 1e-6)
        assertEquals(0.50, pix.w, 1e-6)
        assertEquals(0.50, pix.h, 1e-6)
    }

    // ------------------------- 4. Dual-System pimedia CLI Wrapper & PDF ----

    @Test
    fun `DeviceBridgeController buildPimediaWrapperScript emits fixed native interpreters for Ubuntu and Termux without env shebang`() {
        val ubuntuScript = DeviceBridgeController.buildPimediaWrapperScript(
            shellPath = "/bin/sh",
            guestNode = "/opt/node/bin/node",
            guestScriptPath = "/opt/pi/media/pimedia.mjs",
        )
        assertTrue(ubuntuScript.startsWith("#!/bin/sh\n"))
        assertTrue(ubuntuScript.contains("exec \"/opt/node/bin/node\" \"/opt/pi/media/pimedia.mjs\" \"\$@\""))
        assertFalse("Must never rely on #!/usr/bin/env", ubuntuScript.contains("/usr/bin/env"))

        val termuxScript = DeviceBridgeController.buildPimediaWrapperScript(
            shellPath = "/data/data/app.pi/files/tmx/usr/bin/sh",
            guestNode = "/data/data/app.pi/files/tmx/usr/bin/node",
            guestScriptPath = "/data/data/app.pi/files/tmx/usr/opt/pi/media/pimedia.mjs",
        )
        assertTrue(termuxScript.startsWith("#!/data/data/app.pi/files/tmx/usr/bin/sh\n"))
        assertTrue(termuxScript.contains("/tmx/usr/bin/node"))
        assertTrue(termuxScript.contains("/tmx/usr/opt/pi/media/pimedia.mjs"))
        assertFalse("Termux wrapper must never hardcode /root/", termuxScript.contains("/root/"))
        assertFalse("Must never rely on #!/usr/bin/env", termuxScript.contains("/usr/bin/env"))

        // Capability-bound skill auto-linking (no separate manual skills toggle)
        assertEquals(
            emptyList<String>(),
            DeviceBridgeController.resolveSkillNamesForCapabilities(false, listOf("video_engine", "media_library")),
        )
        assertEquals(
            emptyList<String>(),
            DeviceBridgeController.resolveSkillNamesForCapabilities(true, listOf("shizuku_shell", "gpu_renderer")),
        )
        assertEquals(
            listOf("android-media"),
            DeviceBridgeController.resolveSkillNamesForCapabilities(true, listOf("media_library")),
        )
        assertEquals(
            listOf("android-media", "hyperframes", "hyperframes-registry", "media-audio-sfx", "reverse-any-video"),
            DeviceBridgeController.resolveSkillNamesForCapabilities(true, listOf("video_engine")),
        )
    }

    @Test
    fun `WebViewPdfExporter parses CSS @page size and margin while allowing explicit spec overrides, and parseVerifyFrameTimes deduplicates`() {
        val html = """
            <html><head><style>
              @page { size: A5 landscape; margin: 15mm; }
            </style></head><body><h1>Hello</h1></body></html>
        """.trimIndent()
        val fromCss = WebViewPdfExporter.parseOptions(JSONObject(), html)
        assertEquals(595, fromCss.pageWidthPt)
        assertEquals(420, fromCss.pageHeightPt)
        assertEquals(43, fromCss.marginPt)

        val overridden = WebViewPdfExporter.parseOptions(
            JSONObject().put("pageSize", "letter").put("landscape", false).put("marginMm", 5.0),
            html,
        )
        assertEquals(612, overridden.pageWidthPt)
        assertEquals(792, overridden.pageHeightPt)
        assertEquals(14, overridden.marginPt)

        val times = PiStudioEngine.parseVerifyFrameTimes(
            JSONObject().put("verifyFrames", JSONArray().put(500).put(1250).put(1250).put(3000)),
            durationMs = 3000L,
        )
        assertEquals(listOf(500L, 1250L, 2920L), times)
    }

    // ------------------------- 5. Audit Hardening Regression Suite ----

    @Test
    fun `StudioTimelineIr guards color parsing, NaN durations, outObj top-level fallback, escaping, traversal, and bare video wrappers`() {
        // Color parsing: #RGB, #RRGGBB, #AARRGGBB, transparent, unsupported names like "orange"
        val fallback = 0xFF112233.toInt()
        assertEquals(0xFFFF00AA.toInt(), StudioTimelineIr.parseColorArgb("#f0a", fallback))
        assertEquals(0xFF123456.toInt(), StudioTimelineIr.parseColorArgb("#123456", fallback))
        assertEquals(0x80123456.toInt(), StudioTimelineIr.parseColorArgb("#80123456", fallback))
        assertEquals(0x00000000, StudioTimelineIr.parseColorArgb("transparent", fallback))
        assertEquals(fallback, StudioTimelineIr.parseColorArgb("orange", fallback))

        // NaN / Infinity / negative durations must return null; bare HTML numbers unify as seconds
        assertNull(StudioTimelineIr.parseDurationMs("NaN"))
        assertNull(StudioTimelineIr.parseDurationMs("Infinity"))
        assertNull(StudioTimelineIr.parseDurationMs("-2s"))
        assertEquals(3000L, StudioTimelineIr.parseDurationMs("3"))
        assertEquals(1500L, StudioTimelineIr.parseDurationMs("1.5"))
        assertEquals(1500L, StudioTimelineIr.parseDurationMs("1500ms"))

        // Empty/partial output sub-object must not swallow top-level durationMs / width / height
        val specWithOutObj = JSONObject()
            .put("width", 1280)
            .put("height", 720)
            .put("durationMs", 4000)
            .put("output", JSONObject().put("path", "/w/out.mp4"))
            .put("clips", JSONArray().put(JSONObject().put("source", "/w/a.mp4").put("durationMs", 4000)))
        val outIr = StudioTimelineIr.parseTimelineJson(specWithOutObj)
        assertEquals(1280, outIr.width)
        assertEquals(720, outIr.height)
        assertEquals(4000L, outIr.durationMs)
        assertTrue(outIr.hasExplicitSize)

        // Variable injection escapes </script> and HTML tags, and does not break static promotion
        val varHtml = """
            <!doctype html>
            <html><head></head><body>
              <div data-composition-id="v" data-width="1080" data-height="1920" data-duration="3s">
                <h1>{{title}}</h1>
              </div>
            </body></html>
        """.trimIndent()
        val varIr = StudioTimelineIr.compileHyperFramesHtml(
            varHtml,
            baseDir = null,
            overrides = JSONObject().put(
                "variables",
                JSONObject().put("title", "<b>A</b></script>\u2028ok"),
            ),
        )
        assertTrue("Static HTML with injected __hyperframesVars must stay static-promotable", varIr.htmlIsStaticPromotable)
        val assembled = varIr.assembledHtml!!
        assertTrue("HTML interpolation must escape tags", assembled.contains("&lt;b&gt;A&lt;/b&gt;"))
        assertFalse("JSON head script must escape </script>", assembled.contains("</b></script>"))
        assertTrue("JSON head script must escape U+2028", assembled.contains("\\u2028"))

        // Bare <video> wrapper without visible text/graphics must set hasHtmlGraphics=false
        val bareVideoHtml = """
            <!doctype html>
            <html><body>
              <div data-composition-id="bare" data-width="1080" data-height="1920" data-duration="5s">
                <video src="/w/clip.mp4" data-start="0s" data-duration="5s"></video>
              </div>
            </body></html>
        """.trimIndent()
        val bareIr = StudioTimelineIr.compileHyperFramesHtml(bareVideoHtml, baseDir = null)
        assertFalse("Bare <video> wrapper must not trigger WebView OES graphics", bareIr.hasHtmlGraphics)

        // inlineLocalAssets must block sibling prefix traversal (e.g. /tmp/proj vs /tmp/proj_secret)
        val parent = File.createTempFile("pi_studio_trav", "").apply {
            delete()
            mkdirs()
        }
        try {
            val proj = File(parent, "proj").apply { mkdirs() }
            val sibling = File(parent, "proj_secret").apply { mkdirs() }
            File(sibling, "leak.css").writeText("body{content:'LEAKED'}")
            File(proj, "ok.css").writeText("body{color:red}")
            val travHtml = """
                <html><head>
                  <link rel="stylesheet" href="../proj_secret/leak.css" />
                  <link rel="stylesheet" href="ok.css" />
                </head><body><div>Hi</div></body></html>
            """.trimIndent()
            val travIr = StudioTimelineIr.compileHyperFramesHtml(travHtml, baseDir = proj)
            val travAssembled = travIr.assembledHtml!!
            assertTrue("In-project CSS must be inlined", travAssembled.contains("body{color:red}"))
            assertFalse("Sibling prefix directory CSS must NOT be inlined", travAssembled.contains("LEAKED"))
        } finally {
            parent.deleteRecursively()
        }
    }

    @Test
    fun `StudioSmartPlanner enforces MP4 MIME whitelist, fmp4 trim block, CSD-profile equality, and leading gap rejection`() {
        val concatIr = StudioTimelineIr.TimelineIr(
            videoClips = listOf(
                StudioTimelineIr.VideoClipIr("c1", "/w/1.mp4", timelineStartMs = 0L, durationMs = 5000L),
                StudioTimelineIr.VideoClipIr("c2", "/w/2.mp4", timelineStartMs = 5000L, durationMs = 5000L),
            ),
        )
        // WebM codec in MP4 container must reject passthrough
        val vp9Probe = probe1080p(mime = "video/x-vnd.on2.vp9")
        assertFalse(StudioSmartPlanner.evaluatePassthrough(concatIr, listOf(vp9Probe, vp9Probe)).canTransmuxVideo)

        // Mismatched profile or CSD hash must reject multi-clip passthrough
        assertEquals(
            "stream_format_mismatch",
            StudioSmartPlanner.evaluatePassthrough(
                concatIr,
                listOf(probe1080p().copy(profile = 1), probe1080p().copy(profile = 8)),
            ).reason,
        )
        assertEquals(
            "stream_format_mismatch",
            StudioSmartPlanner.evaluatePassthrough(
                concatIr,
                listOf(probe1080p().copy(csdHash = "aaa"), probe1080p().copy(csdHash = "bbb")),
            ).reason,
        )

        // Single trimmed fmp4 must also require frame-accurate encode (not passthrough)
        val fmp4Trim = StudioTimelineIr.TimelineIr(
            container = "fmp4",
            videoClips = listOf(
                StudioTimelineIr.VideoClipIr("c1", "/w/1.mp4", inMs = 500L, outMs = 2500L, durationMs = 2000L),
            ),
        )
        val pFmp4Trim = StudioSmartPlanner.evaluatePassthrough(fmp4Trim, listOf(probe1080p()))
        assertFalse(pFmp4Trim.canTransmuxVideo)
        assertEquals("frame_accurate_single_trim", pFmp4Trim.reason)

        // Leading timeline gap > 40ms must reject passthrough
        val leadGapIr = StudioTimelineIr.TimelineIr(
            videoClips = listOf(
                StudioTimelineIr.VideoClipIr("c1", "/w/1.mp4", timelineStartMs = 1500L, durationMs = 3000L),
            ),
        )
        val pGap = StudioSmartPlanner.evaluatePassthrough(leadGapIr, listOf(probe1080p()))
        assertFalse(pGap.canTransmuxVideo)
        assertEquals("non_contiguous_timeline", pGap.reason)
    }

    @Test
    fun `MediaJobManager invokes multiple cancel hooks and clears them on completion`() {
        val job = MediaJobManager.create("test_multi_cancel")
        var hook1 = 0
        var hook2 = 0
        job.addCancelHook { hook1++ }
        job.addCancelHook { hook2++ }
        MediaJobManager.cancel(job.id)
        assertEquals(1, hook1)
        assertEquals(1, hook2)
        // Late cancel hook added after cancellation runs immediately
        var hook3 = 0
        job.addCancelHook { hook3++ }
        assertEquals(1, hook3)

        val completedJob = MediaJobManager.create("test_complete_cleanup")
        var afterComplete = 0
        completedJob.addCancelHook { afterComplete++ }
        completedJob.complete(JSONObject().put("ok", true))
        completedJob.addCancelHook { afterComplete++ }
        assertEquals(0, afterComplete)
    }

    @Test
    fun `StudioAudioGainFadeProcessor separates clip-local fade from global timelineStartMs duckWindows`() {
        val sr = 10_000
        // Clip starts at global 5000ms, lasts 2000ms, has 100ms fade-in, and global duck window [6000..6500]
        val proc = StudioGpuEffects.StudioAudioGainFadeProcessor(
            volume = 1.0f,
            fadeInMs = 100L,
            fadeOutMs = 0L,
            durationMs = 2000L,
            duckWindowsMs = listOf(6000L..6500L),
            duckGainLinear = 0.2f,
            timelineStartMs = 5000L,
        )
        proc.configure(AudioProcessor.AudioFormat(sr, 1, C.ENCODING_PCM_16BIT))
        proc.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val totalFrames = sr * 2 // 2000ms
        val inBuf = ByteBuffer.allocate(totalFrames * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(totalFrames) { inBuf.putShort(20_000) }
        inBuf.flip()
        proc.queueInput(inBuf)
        val outBuf = proc.output
        val outSamples = ShortArray(totalFrames) { outBuf.short }

        // Frame 0 (local 0ms): fade-in starts near 0
        assertTrue("Expected fade-in near 0 at local 0ms, got ${outSamples[0]}", abs(outSamples[0].toInt()) < 500)
        // Frame 5000 (local 500ms, global 5500ms): full gain ~20000
        assertTrue("Expected full gain at global 5500ms, got ${outSamples[5000]}", outSamples[5000] > 19_000)
        // Frame 12500 (local 1250ms, global 6250ms): inside duck window [6000..6500], ~4000
        assertTrue("Expected ducked gain ~4000 at global 6250ms, got ${outSamples[12500]}", outSamples[12500] in 3_200..4_800)
        // Frame 18000 (local 1800ms, global 6800ms): recovered to full gain ~20000
        assertTrue("Expected recovered gain at global 6800ms, got ${outSamples[18000]}", outSamples[18000] > 19_000)
    }

    @Test
    fun `PiMuxerFactory preserves HDR BT2020 10-bit ColorInfo and builds RFC 7845 1-to-8ch OpusHead`() {
        // HDR PQ track with missing colorSpace/bitdepth must default to BT.2020 + 10-bit, never BT.709 8-bit
        val hdrPartial = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H265)
            .setWidth(1920)
            .setHeight(1080)
            .setColorInfo(
                ColorInfo.Builder()
                    .setColorSpace(Format.NO_VALUE)
                    .setColorRange(Format.NO_VALUE)
                    .setColorTransfer(C.COLOR_TRANSFER_ST2084)
                    .build(),
            )
            .build()
        val fixedHdr = PiMuxerFactory.sanitizeMp4TrackFormat(hdrPartial)
        assertNotNull(fixedHdr.colorInfo)
        assertEquals(C.COLOR_SPACE_BT2020, fixedHdr.colorInfo!!.colorSpace)
        assertEquals(C.COLOR_TRANSFER_ST2084, fixedHdr.colorInfo!!.colorTransfer)
        assertEquals(10, fixedHdr.colorInfo!!.lumaBitdepth)
        assertEquals(10, fixedHdr.colorInfo!!.chromaBitdepth)

        // OpusHead: 2ch -> 19 bytes family 0; 6ch (5.1) -> 27 bytes family 1; >8ch rejected
        val head2 = PiMuxerFactory.buildOpusHead(2, 48_000)
        assertEquals(19, head2.size)
        assertEquals(0, head2[18].toInt())

        val head6 = PiMuxerFactory.buildOpusHead(6, 48_000)
        assertEquals(27, head6.size)
        assertEquals(1, head6[18].toInt())
        assertEquals(4, head6[19].toInt()) // 4 streams
        assertEquals(2, head6[20].toInt()) // 2 coupled

        var rejected9 = false
        try {
            PiMuxerFactory.buildOpusHead(9, 48_000)
        } catch (_: IllegalArgumentException) {
            rejected9 = true
        }
        assertTrue("OpusHead must reject >8 channels", rejected9)
    }

    @Test
    fun `SpectralFluxBeatDetector emits no false onset on frame 0 and WebViewLocalMediaResponder blocks cross-origin headers`() {
        // Constant-amplitude 440Hz tone starting immediately at sample 0 must produce 0 false frame-0 onsets
        val sr = 44_100
        val det = AudioDspMath.SpectralFluxBeatDetector(sr)
        for (i in 0 until sr * 2) {
            det.pushMonoSample(0.5 * sin(2.0 * PI * 440.0 * i / sr))
        }
        val res = det.finish()
        assertTrue("Steady tone must not emit false frame-0 onsets: ${res.onsetsMs}", res.onsetsMs.isEmpty())

        // Cross-origin subresource header checks
        val localDomain = WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN
        assertFalse(WebViewLocalMediaResponder.isCrossOriginSubresource(null))
        assertFalse(WebViewLocalMediaResponder.isCrossOriginSubresource(mapOf("Origin" to "https://$localDomain")))
        assertFalse(WebViewLocalMediaResponder.isCrossOriginSubresource(mapOf("Referer" to "https://$localDomain/index.html")))
        assertTrue(WebViewLocalMediaResponder.isCrossOriginSubresource(mapOf("Origin" to "https://evil.example")))
        assertTrue(WebViewLocalMediaResponder.isCrossOriginSubresource(mapOf("Referer" to "https://$localDomain.evil.example/")))
    }

    @Test
    fun `MediaPathResolver allows read-only system opt pi media skills while hermetically blocking all of agentDir`() {
        val ubuntuRootfs = "/data/user/0/app.pi/files/pi/runtime/rootfs"
        val termuxRoot = "/data/user/0/app.pi/files/tmx"
        val ubuntuRoot = "$ubuntuRootfs/root"
        val termuxHome = "$termuxRoot/home"
        val ubuntuAgent = "$ubuntuRoot/.pi/agent"
        val termuxAgent = "$termuxHome/.pi/agent"
        val ubuntuMedia = "$ubuntuRootfs/opt/pi/media"
        val termuxMedia = "$termuxRoot/usr/opt/pi/media"
        val allowed = listOf(ubuntuRootfs, termuxRoot)
        val blocked = listOf(ubuntuAgent, termuxAgent, ubuntuMedia, termuxMedia)
        val readOnly = listOf("$ubuntuMedia/skills", "$termuxMedia/skills")

        // Bundled SFX & themes under system-layer opt/pi/media/skills must be readable in BOTH Ubuntu and Termux
        assertTrue(
            MediaPathResolver.isAllowedReadTarget(
                "$ubuntuMedia/skills/media-audio-sfx/assets/sfx/whoosh.mp3",
                allowed,
                blocked,
                readOnly,
            ),
        )
        assertTrue(
            MediaPathResolver.isAllowedReadTarget(
                "$termuxMedia/skills/hyperframes/themes/bold.css",
                allowed,
                blocked,
                readOnly,
            ),
        )

        // Normal workspace file stays readable
        assertTrue(MediaPathResolver.isAllowedReadTarget("$termuxHome/video/clip.mp4", allowed, blocked, readOnly))

        // Immutable media store is blocked for writes (write check has no readOnlyExceptions)
        assertTrue(MediaPathResolver.isPathBlocked("$ubuntuMedia/skills/hyperframes/SKILL.md", blocked))
        assertTrue(MediaPathResolver.isPathBlocked("$termuxMedia/pimedia.mjs", blocked))

        // ALL of agentDir (including legacy .builtin-skills) MUST stay hermetically blocked
        assertFalse(MediaPathResolver.isAllowedReadTarget("$ubuntuAgent/auth.json", allowed, blocked, readOnly))
        assertFalse(MediaPathResolver.isAllowedReadTarget("$termuxAgent/device-bridge.json", allowed, blocked, readOnly))
        assertFalse(MediaPathResolver.isAllowedReadTarget("$ubuntuAgent/sessions/s1.jsonl", allowed, blocked, readOnly))
        assertFalse(MediaPathResolver.isAllowedReadTarget("$ubuntuAgent/.builtin-skills/hyperframes/SKILL.md", allowed, blocked, readOnly))
        assertFalse(MediaPathResolver.isAllowedReadTarget("$termuxMedia/skills-evil/secret.txt", allowed, blocked, readOnly))
    }

    @Test
    fun `StudioSmartPlanner closed-loop retry bitrate, PiStudioEngine render warnings, and window __hyperframes helpers`() {
        // 1. Closed-loop retry bitrate drops cleanly when 0.5 MB target overshoots to 0.622 MB
        val pass1Bps = StudioSmartPlanner.resolveTargetBitrate(
            width = 640,
            height = 360,
            fps = 24,
            quality = "balanced",
            targetSizeMb = 0.5,
            durationMs = 5_000L,
            audioBitrate = 0,
            hasAudio = true,
        )
        val pass2Bps = StudioSmartPlanner.computeRetryVideoBitrate(
            currentVideoBps = pass1Bps,
            targetBytes = 500_000L,
            actualBytes = 622_000L,
            durationMs = 5_000L,
            audioBitrateBps = 96_000,
            hasAudio = true,
        )
        assertTrue("Retry bitrate must drop meaningfully ($pass2Bps < $pass1Bps)", pass2Bps in 48_000 until (pass1Bps * 85 / 100))

        // Silent targetSizeMb must allocate 0 audio bitrate
        assertEquals(
            0,
            StudioSmartPlanner.resolveEffectiveAudioBitrate(
                explicitAudioBitrate = 192_000,
                targetSizeMb = 0.5,
                durationMs = 5_000L,
                hasAudio = false,
            ),
        )

        // 2. Deprecated CapCut fields surface as warnings & structured issues on render/preview/still responses
        val legacyIr = StudioTimelineIr.parseTimelineJson(
            JSONObject()
                .put("colorGrade", "cinema")
                .put("clips", JSONArray().put(JSONObject().put("source", "/w/a.mp4").put("durationMs", 2000).put("transition", "fade"))),
        )
        val (warningStrings, warningIssues) = PiStudioEngine.collectResultWarnings(
            ir = legacyIr,
            planWarnings = listOf("planner note"),
            runtimeWarnings = listOf("runtime note"),
        )
        assertTrue("Must surface deprecated visual effects warning", warningStrings.any { it.contains("use-hyperframes-for-visual-effects") })
        assertTrue("Must include planner warning", warningStrings.contains("planner note"))
        assertTrue("Must include runtime warning", warningStrings.contains("runtime note"))
        assertTrue("Must preserve structured warning issues", warningIssues.length() >= 1)

        // 3. Official upstream window.__hyperframes helpers injected into deterministic clock shim
        val shimmed = StudioGpuEffects.injectDeterministicClockShim(
            html = "<html><body><div data-composition-id=\"r\" data-width=\"1080\" data-height=\"1920\" data-duration=\"3s\">Hi</div></body></html>",
            authoredW = 1080,
            authoredH = 1920,
            renderW = 1080,
            renderH = 1920,
            transparentBg = false,
        )
        assertTrue(shimmed.contains("window.__hyperframes"))
        assertTrue(shimmed.contains("getVariables"))
        assertTrue(shimmed.contains("fitTextFontSize"))
        assertTrue(shimmed.contains("pretext"))
    }

    @Test
    fun `Tier 2 transparent video overlay prefers hardware GPU when VirtualDisplay preserves alpha and auto-transparentizes video ancestors`() {
        // 1. Hardware-first GPU VirtualDisplay when alpha is preserved or unprobed; software fallback ONLY when OEM probe returns false
        assertFalse(StudioGpuEffects.shouldUseSoftwareAlphaSurface(transparentBackground = true, virtualDisplaySupportsAlpha = true))
        assertFalse(StudioGpuEffects.shouldUseSoftwareAlphaSurface(transparentBackground = true, virtualDisplaySupportsAlpha = null))
        assertTrue(StudioGpuEffects.shouldUseSoftwareAlphaSurface(transparentBackground = true, virtualDisplaySupportsAlpha = false))
        assertFalse(StudioGpuEffects.shouldUseSoftwareAlphaSurface(transparentBackground = false, virtualDisplaySupportsAlpha = false))

        // 1b. GPU FBO 4x4 alpha self-probe pixel validator
        val transparentRgba = ByteArray(4 * 4 * 4) // all 0 -> alpha=0 everywhere
        assertTrue(StudioGpuEffects.isAlphaBufferTransparent(transparentRgba))
        val opaqueBlackRgba = ByteArray(4 * 4 * 4) { idx -> if (idx % 4 == 3) 0xFF.toByte() else 0 }
        assertFalse(StudioGpuEffects.isAlphaBufferTransparent(opaqueBlackRgba))
        assertFalse(StudioGpuEffects.isAlphaBufferTransparent(ByteArray(0)))

        // 1c. Seek directive parser & dirty vertical band union for software fallback acceleration
        val unchangedDir = StudioGpuEffects.parseSeekFrameDirective("\"3\"", 1920)
        assertEquals(3, unchangedDir.statusCode)
        val bandDir = StudioGpuEffects.parseSeekFrameDirective("\"1:1380:1820\"", 1920)
        assertEquals(1, bandDir.statusCode)
        assertEquals(1380, bandDir.bandTop)
        assertEquals(1820, bandDir.bandBottom)
        // Union of previous and current subtitle bands
        val unionBand = StudioGpuEffects.computeDirtyVerticalBand(1401, 1701, 1450, 1750, 1920)
        assertEquals(1400, unionBand[0])
        assertEquals(1750, unionBand[1])
        // Transition from subtitle to empty frame must clear the old subtitle band
        val clearOld = StudioGpuEffects.computeDirtyVerticalBand(1400, 1700, -1, -1, 1920)
        assertEquals(1400, clearOld[0])
        assertEquals(1700, clearOld[1])
        // Consecutive empty frames require zero clearing/raster/upload
        val bothEmpty = StudioGpuEffects.computeDirtyVerticalBand(-1, -1, -1, -1, 1920)
        assertEquals(0, bothEmpty[0])
        assertEquals(0, bothEmpty[1])
        // Band covering >=85% snaps cleanly to full frame
        val nearlyFull = StudioGpuEffects.computeDirtyVerticalBand(0, 1700, 0, 1700, 1920)
        assertEquals(0, nearlyFull[0])
        assertEquals(1920, nearlyFull[1])

        // 2. Clock shim injects transparent root CSS + video hiding + transparentizeVideoAncestors when transparentBg=true
        val shimmedOverlay = StudioGpuEffects.injectDeterministicClockShim(
            html = "<html><head><style>body,#root{background:#000;}</style></head><body><div id=\"root\" data-composition-id=\"main\" data-width=\"1080\" data-height=\"1920\" data-duration=\"5s\"><div class=\"wrap\" style=\"background:#111\"><video src=\"a.mp4\"></video></div><div class=\"card\">Caption</div></div></body></html>",
            authoredW = 1080,
            authoredH = 1920,
            renderW = 1080,
            renderH = 1920,
            transparentBg = true,
        )
        assertTrue(shimmedOverlay.contains("var __piTransparentBg = true;"))
        assertTrue(shimmedOverlay.contains("[data-composition-id]{background:transparent!important;"))
        assertTrue(shimmedOverlay.contains("function transparentizeVideoAncestors()"))
        assertTrue(shimmedOverlay.contains("video{opacity:0!important;visibility:hidden!important;background:transparent!important;}"))

        // 3. StudioTimelineIr supports data-media-start and emits actionable lints
        val htmlWithIssues = """
            <!doctype html>
            <html>
            <head>
              <style>html, body { background: #000; }</style>
              <script src="https://cdn.example.com/gsap.min.js"></script>
            </head>
            <body>
              <div id="root" data-composition-id="demo" data-width="1080" data-height="1920" data-duration="5s">
                <video id="v1" src="/w/a.mp4" data-start="0s" data-media-start="1.5s" data-duration="4s" data-volume="80" style="transform:scale(1.1);clip-path:circle(40%);"></video>
                <audio id="bgm" src="/w/bgm.mp3" data-start="0s" data-media-start="2s" data-volume="loud"></audio>
                <div class="title">Hello</div>
              </div>
            </body>
            </html>
        """.trimIndent()
        val ir = StudioTimelineIr.compileHyperFramesHtml(htmlWithIssues, baseDir = null, overrides = null)
        assertEquals(1500L, ir.videoClips[0].inMs)
        assertEquals(2000L, ir.audioTracks[0].inMs)
        assertEquals(3.98f, ir.videoClips[0].volume, 1e-3f)
        val rules = ir.issues.map { it.rule }.toSet()
        assertTrue("Expected video-with-opaque-root-bg warning, got $rules", "video-with-opaque-root-bg" in rules)
        assertTrue("Expected video-css-transform-note warning, got $rules", "video-css-transform-note" in rules)
        assertTrue("Expected media-invalid-data-volume warning, got $rules", "media-invalid-data-volume" in rules)
        assertTrue("Expected network-external-script warning, got $rules", "network-external-script" in rules)
    }

    @Test
    fun `AtomicFiles performs atomic writes, skips unchanged bytes, replaces symlinks, and swaps directories with zero symlinks`() {
        val dir = kotlin.io.path.createTempDirectory("pi-atomic-test").toFile()
        try {
            val target = File(dir, "sub/pimedia.mjs")
            val v1 = "console.log('v1');\n".toByteArray(Charsets.UTF_8)
            val v2 = "console.log('v2');\n".toByteArray(Charsets.UTF_8)

            assertTrue(app.pi.runtime.AtomicFiles.writeBytesIfChanged(target, v1, worldReadable = true))
            assertEquals("console.log('v1');\n", target.readText(Charsets.UTF_8))
            assertFalse(app.pi.runtime.AtomicFiles.writeBytesIfChanged(target, v1, worldReadable = true))
            assertTrue(app.pi.runtime.AtomicFiles.writeBytesIfChanged(target, v2, executable = true, worldReadable = true))
            assertEquals("console.log('v2');\n", target.readText(Charsets.UTF_8))
            assertTrue(target.canExecute())

            // Replacing a pre-existing symlink unlinks the symlink instead of overwriting its target
            val realSecret = File(dir, "real-secret.txt").apply { writeText("DO_NOT_TOUCH") }
            val linkWrapper = File(dir, "bin/pimedia").apply { parentFile!!.mkdirs() }
            java.nio.file.Files.createSymbolicLink(linkWrapper.toPath(), realSecret.toPath())
            assertTrue(app.pi.runtime.AtomicFiles.writeTextIfChanged(linkWrapper, "#!/bin/sh\necho ok\n", executable = true))
            assertFalse(java.nio.file.Files.isSymbolicLink(linkWrapper.toPath()))
            assertEquals("DO_NOT_TOUCH", realSecret.readText(Charsets.UTF_8))

            // Directory swap replaces old tree atomically and returns backup dir for async deletion
            val liveDir = File(dir, "opt/pi/media").apply { mkdirs() }
            File(liveDir, "old.txt").writeText("legacy")
            val stageDir = File(dir, "opt/pi/.media.staging-1").apply { mkdirs() }
            File(stageDir, "new.txt").writeText("fresh")

            val backup = app.pi.runtime.AtomicFiles.swapDirectory(stageDir, liveDir)
            assertNotNull("Previous live directory must be returned for async cleanup", backup)
            assertFalse(File(liveDir, "old.txt").exists())
            assertEquals("fresh", File(liveDir, "new.txt").readText(Charsets.UTF_8))
            assertEquals("legacy", File(backup!!, "old.txt").readText(Charsets.UTF_8))
            assertFalse(stageDir.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `BuiltinMediaStore 3-tier fast path, zero-extract APK bump, atomic retired-skill removal, and self-heal after wipe`() {
        val dir = kotlin.io.path.createTempDirectory("pi-mediastore-test").toFile()
        BuiltinMediaStore.invalidate()
        try {
            class MemoryAssets(private val entries: Map<String, ByteArray>) : app.pi.engine.HostAssetSource {
                var readCount = 0
                override fun list(dir: String): List<String> = emptyList()
                override fun read(path: String): ByteArray {
                    readCount++
                    return entries[path] ?: throw java.io.FileNotFoundException(path)
                }
            }

            fun makeAssets(digest: String, files: Map<String, String>): MemoryAssets {
                val manifest = buildString {
                    append("v1 ").append(digest).append('\n')
                    for (k in files.keys.sorted()) append(k).append('\n')
                }
                val map = LinkedHashMap<String, ByteArray>()
                map[BuiltinMediaStore.MANIFEST_ASSET] = manifest.toByteArray(Charsets.UTF_8)
                for ((k, v) in files) {
                    map["${BuiltinMediaStore.ASSET_ROOT}/$k"] = v.toByteArray(Charsets.UTF_8)
                }
                return MemoryAssets(map)
            }

            val hostMediaDir = File(dir, "rootfs/opt/pi/media")
            val hostBinDir = File(dir, "rootfs/usr/local/bin").apply { mkdirs() }
            val target = BuiltinMediaStore.Target(
                system = app.pi.runtime.termux.GuestSystem.Ubuntu,
                hostMediaDir = hostMediaDir,
                guestMediaDir = "/opt/pi/media",
                hostCliBinDir = hostBinDir,
                guestNode = "/opt/node/bin/node",
                shellPath = "/bin/sh",
            )

            // 1. Fresh install extracts flat file list and writes atomic wrapper pointing at /opt/pi/media/pimedia.mjs
            val assetsV1 = makeAssets(
                digest = "1111222233334444",
                files = mapOf(
                    "pimedia.mjs" to "console.log('v1');\n",
                    "skills/hyperframes/SKILL.md" to "# HyperFrames v1\n",
                    "skills/retired-skill/SKILL.md" to "# Retired\n",
                ),
            )
            assertEquals(
                BuiltinMediaStore.SyncOutcome.ExtractedAndSwapped,
                BuiltinMediaStore.syncTarget(target, assetsV1, apkStamp = "1000-27"),
            )
            assertTrue(File(hostMediaDir, "skills/retired-skill/SKILL.md").isFile)
            assertTrue(target.wrapperFile.isFile && target.wrapperFile.canExecute())
            assertTrue(target.wrapperFile.readText(Charsets.UTF_8).contains("\"/opt/pi/media/pimedia.mjs\""))

            // 2. Tier 0 in-process memo hit: 0 asset reads
            val readsAfterV1 = assetsV1.readCount
            assertEquals(
                BuiltinMediaStore.SyncOutcome.MemoHit,
                BuiltinMediaStore.syncTarget(target, assetsV1, apkStamp = "1000-27"),
            )
            assertEquals(readsAfterV1, assetsV1.readCount)

            // 3. Tier 1 fresh process (memo invalidated), same apkStamp: 0 asset reads
            BuiltinMediaStore.invalidate(app.pi.runtime.termux.GuestSystem.Ubuntu)
            assertEquals(
                BuiltinMediaStore.SyncOutcome.ApkStampHit,
                BuiltinMediaStore.syncTarget(target, assetsV1, apkStamp = "1000-27"),
            )
            assertEquals(readsAfterV1, assetsV1.readCount)

            // 4. Tier 2 APK upgrade with UNCHANGED manifest digest: reads ONLY manifest.txt (1 read), 0 extractions
            val readsBeforeBump = assetsV1.readCount
            assertEquals(
                BuiltinMediaStore.SyncOutcome.DigestUnchanged,
                BuiltinMediaStore.syncTarget(target, assetsV1, apkStamp = "2000-28"),
            )
            assertEquals("Only manifest.txt should be read on unchanged digest", readsBeforeBump + 1, assetsV1.readCount)
            assertTrue(target.stateFile.readText(Charsets.UTF_8).startsWith("2000-28\n1111222233334444"))

            // 5. Tier 3 APK upgrade with CHANGED digest + removed skill: atomic swap removes retired-skill automatically
            val orphanStaging = File(hostMediaDir.parentFile, ".media.staging-crash").apply { mkdirs() }
            File(orphanStaging, "junk").writeText("orphan")
            val assetsV2 = makeAssets(
                digest = "aaaabbbbccccdddd",
                files = mapOf(
                    "pimedia.mjs" to "console.log('v2');\n",
                    "skills/hyperframes/SKILL.md" to "# HyperFrames v2\n",
                ),
            )
            val retiredDirs = mutableListOf<File>()
            assertEquals(
                BuiltinMediaStore.SyncOutcome.ExtractedAndSwapped,
                BuiltinMediaStore.syncTarget(target, assetsV2, apkStamp = "3000-29") { old ->
                    retiredDirs += old
                    old.deleteRecursively()
                },
            )
            assertFalse("Orphan staging dir must be swept", orphanStaging.exists())
            assertFalse("Removed skill must vanish automatically with zero retired-list debt", File(hostMediaDir, "skills/retired-skill").exists())
            assertEquals("console.log('v2');\n", File(hostMediaDir, "pimedia.mjs").readText(Charsets.UTF_8))
            assertEquals("# HyperFrames v2\n", File(hostMediaDir, "skills/hyperframes/SKILL.md").readText(Charsets.UTF_8))
            assertTrue("Previous tree and orphan must be handed to retireAsync", retiredDirs.size >= 2)

            // 6. Self-heals automatically even if runtime tree is wiped without calling invalidate()
            hostMediaDir.deleteRecursively()
            assertEquals(
                BuiltinMediaStore.SyncOutcome.ExtractedAndSwapped,
                BuiltinMediaStore.syncTarget(target, assetsV2, apkStamp = "3000-29"),
            )
            assertTrue(File(hostMediaDir, "pimedia.mjs").isFile)
        } finally {
            BuiltinMediaStore.invalidate()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `TermuxProvisioner canFastRefreshApkOnly approves APK-only upgrade and rejects engine digest change`() {
        val dir = kotlin.io.path.createTempDirectory("pi-tmx-fast-test").toFile()
        try {
            val paths = app.pi.runtime.termux.TermuxPaths(filesDir = File(dir, "files"), cacheDir = File(dir, "cache"))
            paths.prepareSkeleton()
            paths.bin.mkdirs()
            File(paths.bin, "bash").apply { writeText("#!/bin/sh\n"); setExecutable(true, false) }
            File(paths.bin, "sh").apply { writeText("#!/bin/sh\n"); setExecutable(true, false) }
            paths.nodeBinary.apply { writeText("#!/bin/sh\n"); setExecutable(true, false) }
            File(paths.sdkHostDir, app.pi.engine.SdkHostLaunch.BUNDLE_FILE).apply {
                parentFile!!.mkdirs()
                writeText("// bundle\n")
            }
            File(paths.piEngineDir, "dist/bundle/index.js").apply {
                parentFile!!.mkdirs()
                writeText("// engine\n")
            }
            paths.stampFile.writeText("v2:prebuilt:abc\n")
            paths.toolchainStampFile.writeText("v2:prebuilt:abc\n")
            paths.engineStampFile.writeText("deadbeef12345678\n")
            paths.readyStampFile.writeText("v2|deadbeef12345678|1000-26\n")

            assertTrue(
                "Matching pi-engine digest with intact bootstrap/toolchain must take APK-only fast refresh",
                app.pi.runtime.termux.TermuxProvisioner.canFastRefreshApkOnly(paths, "deadbeef12345678"),
            )
            assertFalse(
                "Changed pi-engine digest must NOT skip engine re-extraction",
                app.pi.runtime.termux.TermuxProvisioner.canFastRefreshApkOnly(paths, "9999888877776666"),
            )
            File(paths.piEngineDir, "dist/bundle/index.js").delete()
            assertFalse(
                "Missing engine bundle must NOT take APK-only fast refresh",
                app.pi.runtime.termux.TermuxProvisioner.canFastRefreshApkOnly(paths, "deadbeef12345678"),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `SilenceSpeechDetector detects speech over BGM while still rejecting pure instrumental BGM and downsampling timeline`() {
        val sr = 16_000

        // 1. Pure rhythmic instrumental BGM (10s): bass 110Hz + hi-hat 5kHz + steady chord pad 600Hz -> MUST stay isLikelyMusic=true
        val pureBgm = AudioDspMath.SilenceSpeechDetector(sr)
        for (i in 0 until sr * 10) {
            val t = i.toDouble() / sr
            val beatPhase = (t * 2.0) % 1.0 // 120 BPM
            val kickEnv = kotlin.math.exp(-beatPhase * 12.0)
            val sample = 0.22 * kickEnv * sin(2.0 * PI * 110.0 * t) +
                0.08 * sin(2.0 * PI * 600.0 * t) +
                0.08 * sin(2.0 * PI * 5000.0 * t)
            pureBgm.pushMonoSample(sample)
        }
        val bgmRes = pureBgm.finish(10_000L)
        assertTrue("Pure instrumental BGM must remain isLikelyMusic=true: $bgmRes", bgmRes.isLikelyMusic)
        assertTrue("Pure instrumental BGM must not emit false speech ranges: ${bgmRes.speechRanges}", bgmRes.speechRanges.isEmpty())
        assertFalse("Pure instrumental BGM must not set hasSpeechOverMusic", bgmRes.hasSpeechOverMusic)

        // 2. BGM (0-4s) + syllabic human voice over BGM (4-10s): MUST detect speech starting around 4s!
        val mixed = AudioDspMath.SilenceSpeechDetector(sr)
        for (i in 0 until sr * 10) {
            val t = i.toDouble() / sr
            val beatPhase = (t * 2.0) % 1.0
            val kickEnv = kotlin.math.exp(-beatPhase * 12.0)
            val bgm = 0.16 * kickEnv * sin(2.0 * PI * 110.0 * t) +
                0.04 * sin(2.0 * PI * 600.0 * t) +
                0.06 * sin(2.0 * PI * 5000.0 * t)
            val voice = if (t >= 4.0) {
                // Syllabic 3.5 Hz envelope with brief inter-syllable dips in 500-1800 Hz voice formant band
                val syl = (0.5 + 0.5 * sin(2.0 * PI * 3.5 * (t - 4.0))).let { it * it * it }
                0.30 * syl * (
                    0.55 * sin(2.0 * PI * 520.0 * t) +
                        0.35 * sin(2.0 * PI * 1150.0 * t) +
                        0.20 * sin(2.0 * PI * 1850.0 * t)
                    )
            } else {
                0.0
            }
            mixed.pushMonoSample((bgm + voice).coerceIn(-0.98, 0.98))
        }
        val mixedRes = mixed.finish(10_000L)
        assertTrue("Speech over BGM must set hasSpeechOverMusic=true: $mixedRes", mixedRes.hasSpeechOverMusic)
        assertFalse("Speech over BGM must NOT be misclassified as pure music: $mixedRes", mixedRes.isLikelyMusic)
        assertTrue("Speech over BGM must detect speechRanges: $mixedRes", mixedRes.speechRanges.isNotEmpty())
        assertTrue("Speech over BGM must have speechRatio > 0.35, got ${mixedRes.speechRatio}", mixedRes.speechRatio > 0.35)
        assertTrue(
            "Detected speech should begin around 4s (>= 3200ms), got ${mixedRes.speechRanges.first().startMs}",
            mixedRes.speechRanges.first().startMs >= 3_200L,
        )

        // 3. Timeline curve downsampling keeps JSON compact while preserving peak maxima
        val rawCurve = List(2400) { idx ->
            doubleArrayOf(idx * 100.0, -16.0, if (idx == 1234) -0.1 else -8.0, if (idx == 1234) 0.5 else 0.0, 0.0)
        }
        val report = app.pi.bridge.media.AudioAnalysisReport(
            sampleRate = 48_000,
            channelCount = 2,
            durationMs = 240_000L,
            integratedLufs = -16.0,
            maxMomentaryLufs = -12.0,
            maxShortTermLufs = -14.0,
            loudnessRangeLu = 6.0,
            truePeakDbtp = -0.1,
            samplePeakDbfs = -0.1,
            rmsDbfs = -16.0,
            bpm = 120.0,
            bpmConfidence = 0.8,
            beatsMs = emptyList(),
            onsetsMs = emptyList(),
            silenceRanges = emptyList(),
            speechRanges = mixedRes.speechRanges,
            waveformPeaks = emptyList(),
            hasSpeechOverMusic = true,
            timelineCurve = rawCurve,
        )
        val json = report.toJson(summary = true, includeTimeline = true, maxTimelinePoints = 60)
        assertEquals(2400, json.getInt("timelineTotalPoints"))
        assertTrue(json.getBoolean("timelineDownsampled"))
        assertTrue(json.getBoolean("hasSpeechOverMusic"))
        val curve = json.getJSONArray("curve")
        assertEquals(60, curve.length())
        var sawPeak = false
        for (i in 0 until curve.length()) {
            if (curve.getJSONArray(i).getDouble(2) >= -0.2) sawPeak = true
        }
        assertTrue("Downsampled timeline must preserve bucket peak maxima", sawPeak)
    }

    @Test
    fun `stripManagedMediaSrcForOverlay removes duplicate video and audio decoding while preserving DOM layout`() {
        val raw = """
            <html><body>
              <div id="root" data-composition-id="demo" data-width="1080" data-height="1920" data-duration="5s">
                <video id="v1" class="hero" src="/sdcard/clip.mp4" poster="thumb.jpg" autoplay style="width:100%"><source src="fallback.mp4" type="video/mp4"></video>
                <audio id="bgm" src="/sdcard/bgm.mp3" autoplay loop><source src="bgm.ogg"></audio>
                <div class="caption">Title</div>
              </div>
            </body></html>
        """.trimIndent()
        val stripped = StudioTimelineIr.stripManagedMediaSrcForOverlay(raw, stripVideo = true, stripAudio = true)
        val doc = org.jsoup.Jsoup.parse(stripped)
        val videoEl = doc.selectFirst("video#v1")
        assertNotNull("Video DOM node must remain in overlay HTML", videoEl)
        assertFalse("Overlay <video> must not retain src attribute", videoEl!!.hasAttr("src"))
        assertFalse("Overlay <video> must not retain poster attribute", videoEl.hasAttr("poster"))
        assertFalse("Overlay <video> must not retain autoplay attribute", videoEl.hasAttr("autoplay"))
        assertTrue("Overlay <video> must not retain <source> children", videoEl.select("source").isEmpty())
        assertEquals("/sdcard/clip.mp4", videoEl.attr("data-pi-original-src"))
        assertEquals("none", videoEl.attr("preload"))
        assertTrue("Video class preserved", videoEl.hasClass("hero"))
        assertTrue("Video inline style preserved", videoEl.attr("style").contains("width:100%"))

        val audioEl = doc.selectFirst("audio#bgm")
        assertNotNull("Audio DOM node must remain in overlay HTML", audioEl)
        assertFalse("Overlay <audio> must not retain src attribute", audioEl!!.hasAttr("src"))
        assertFalse("Overlay <audio> must not retain autoplay attribute", audioEl.hasAttr("autoplay"))
        assertTrue("Overlay <audio> must not retain <source> children", audioEl.select("source").isEmpty())
        assertEquals("/sdcard/bgm.mp3", audioEl.attr("data-pi-original-src"))
        assertEquals("none", audioEl.attr("preload"))
        assertEquals("Title", doc.selectFirst(".caption")?.text())
    }

    @Test
    fun `formatRenderError unwraps root cause and selectActiveClipsAtTime picks active and boundary clips`() {
        val root = IllegalStateException("Muxer timed out waiting for video sample")
        val wrapped = RuntimeException("Muxer error", root)
        val formatted = PiStudioEngine.formatRenderError(wrapped)
        assertTrue("Expected top message in '$formatted'", formatted.contains("Muxer error"))
        assertTrue("Expected root cause in '$formatted'", formatted.contains("IllegalStateException"))
        assertTrue("Expected root detail in '$formatted'", formatted.contains("timed out waiting for video sample"))

        val clips = listOf(
            StudioTimelineIr.VideoClipIr(id = "c1", src = "a.mp4", timelineStartMs = 0L, durationMs = 2_000L, zIndex = 0),
            StudioTimelineIr.VideoClipIr(id = "c2", src = "b.mp4", timelineStartMs = 2_000L, durationMs = 3_000L, zIndex = 0),
            StudioTimelineIr.VideoClipIr(id = "pip", src = "pip.mp4", timelineStartMs = 1_000L, durationMs = 2_000L, zIndex = 2),
        )
        assertEquals(listOf("c1"), PiStudioEngine.selectActiveClipsAtTime(clips, 500L, 5_000L).map { it.id })
        assertEquals(listOf("c1", "pip"), PiStudioEngine.selectActiveClipsAtTime(clips, 1_500L, 5_000L).map { it.id })
        assertEquals(listOf("c2", "pip"), PiStudioEngine.selectActiveClipsAtTime(clips, 2_500L, 5_000L).map { it.id })
        // Boundary timestamp at exact totalDurationMs shows tail clip
        assertEquals(listOf("c2"), PiStudioEngine.selectActiveClipsAtTime(clips, 5_000L, 5_000L).map { it.id })
    }

    @Test
    fun `effectiveClipDurationMs uses probed duration when durationMs omitted and recommendParallelWorkers stays 1`() {
        val probe12s = probe1080p(durationMs = 12_000L)
        // Explicit durationMs wins
        val explicitClip = StudioTimelineIr.VideoClipIr(id = "c1", src = "a.mp4", durationMs = 4_500L)
        assertEquals(4_500L, PiStudioEngine.effectiveClipDurationMs(explicitClip, probe12s))
        // outMs - inMs adjusted by speed
        val trimmedClip = StudioTimelineIr.VideoClipIr(id = "c2", src = "a.mp4", inMs = 2_000L, outMs = 10_000L, speed = 2.0f)
        assertEquals(4_000L, PiStudioEngine.effectiveClipDurationMs(trimmedClip, probe12s))
        // Probed duration used when durationMs & outMs are omitted (never truncated to 3000ms)
        val probedClip = StudioTimelineIr.VideoClipIr(id = "c3", src = "a.mp4", inMs = 2_000L, speed = 1.0f)
        assertEquals(10_000L, PiStudioEngine.effectiveClipDurationMs(probedClip, probe12s))
        // Fallback 3000ms only when no explicit duration, no outMs, and no valid probe
        val unprobedClip = StudioTimelineIr.VideoClipIr(id = "c4", src = "a.mp4")
        assertEquals(3_000L, PiStudioEngine.effectiveClipDurationMs(unprobedClip, null))

        // Always single safe hardware worker (no fragile multi-WebView parallel split)
        assertEquals(
            1,
            StudioSmartPlanner.recommendParallelWorkers(
                videoMime = MimeTypes.VIDEO_H264,
                width = 1080,
                height = 1920,
                durationMs = 60_000L,
                tier = StudioTimelineIr.RenderTier.TIER_2_HYPERFRAMES_OES,
            ),
        )
    }

    @Test
    fun `assignVideoOverlayLanes keeps sequential clips in one lane and separates overlapping PiP by zIndex`() {
        val sequential = listOf(
            StudioTimelineIr.VideoClipIr(id = "a", src = "a.mp4", timelineStartMs = 0L, durationMs = 2000L, zIndex = 0),
            StudioTimelineIr.VideoClipIr(id = "b", src = "b.mp4", timelineStartMs = 2000L, durationMs = 2000L, zIndex = 0),
        )
        val seqLanes = PiStudioEngine.assignVideoOverlayLanes(sequential, emptyList())
        assertEquals(1, seqLanes.size)
        assertEquals(listOf("a", "b"), seqLanes[0].map { it.clip.id })

        val pip = listOf(
            StudioTimelineIr.VideoClipIr(id = "top", src = "top.mp4", timelineStartMs = 500L, durationMs = 2000L, zIndex = 3),
            StudioTimelineIr.VideoClipIr(id = "base", src = "base.mp4", timelineStartMs = 0L, durationMs = 4000L, zIndex = 0),
            StudioTimelineIr.VideoClipIr(id = "mid", src = "mid.mp4", timelineStartMs = 1000L, durationMs = 1500L, zIndex = 1),
        )
        val pipLanes = PiStudioEngine.assignVideoOverlayLanes(pip, emptyList())
        assertEquals(3, pipLanes.size)
        assertEquals("base", pipLanes[0][0].clip.id)
        assertEquals("mid", pipLanes[1][0].clip.id)
        assertEquals("top", pipLanes[2][0].clip.id)
    }

    @Test
    fun `computeOverlayNdcGeometry and rectToMedia3OverlaySettings map normalized rects to OpenGL NDC without double-scaling`() {
        val full = PiStudioEngine.computeOverlayNdcGeometry(null, alpha = 1f)
        assertEquals(0f, full.ndcX, 1e-4f)
        assertEquals(0f, full.ndcY, 1e-4f)
        assertEquals(1f, full.scaleX, 1e-4f)
        assertEquals(1f, full.scaleY, 1e-4f)
        assertEquals(1f, full.alpha, 1e-4f)
        assertEquals(1f, PiStudioEngine.rectToMedia3OverlaySettings(null, alpha = 1f).alphaScale, 1e-4f)

        // Top-left quarter: x=0..0.5 (cx=0.25 -> ndcX=-0.5), y=0..0.5 (cy=0.25 -> ndcY=+0.5)
        val topLeftRect = StudioTimelineIr.NormalizedRect(x = 0f, y = 0f, w = 0.5f, h = 0.5f)
        val topLeft = PiStudioEngine.computeOverlayNdcGeometry(topLeftRect, alpha = 0.75f, scaleToRect = false)
        assertEquals(-0.5f, topLeft.ndcX, 1e-4f)
        assertEquals(0.5f, topLeft.ndcY, 1e-4f)
        assertEquals(1f, topLeft.scaleX, 1e-4f)
        assertEquals(1f, topLeft.scaleY, 1e-4f)
        assertEquals(0.75f, topLeft.alpha, 1e-4f)
        assertEquals(0.75f, PiStudioEngine.rectToMedia3OverlaySettings(topLeftRect, alpha = 0.75f).alphaScale, 1e-4f)

        // Bottom-right quarter with explicit scaleToRect=true
        val bottomRightRect = StudioTimelineIr.NormalizedRect(x = 0.5f, y = 0.5f, w = 0.5f, h = 0.5f)
        val bottomRight = PiStudioEngine.computeOverlayNdcGeometry(bottomRightRect, alpha = 1.5f, scaleToRect = true)
        assertEquals(0.5f, bottomRight.ndcX, 1e-4f)
        assertEquals(-0.5f, bottomRight.ndcY, 1e-4f)
        assertEquals(0.5f, bottomRight.scaleX, 1e-4f)
        assertEquals(0.5f, bottomRight.scaleY, 1e-4f)
        assertEquals(1f, bottomRight.alpha, 1e-4f)
        assertEquals(1f, PiStudioEngine.rectToMedia3OverlaySettings(bottomRightRect, alpha = 1.5f, scaleToRect = true).alphaScale, 1e-4f)
    }

    @Test
    fun `resolveCompositionHdrMode preserves pure HDR and tone-maps mixed HDR plus SDR or HTML`() {
        val baseIr = StudioTimelineIr.TimelineIr(
            compositionId = "hdr-test",
            width = 1920,
            height = 1080,
            fps = 30,
            durationMs = 5000L,
            videoClips = listOf(StudioTimelineIr.VideoClipIr(id = "v1", src = "hdr.mp4", durationMs = 5000L)),
            hasHtmlGraphics = false,
        )
        val sdrProbe = probe1080p(colorTransfer = C.COLOR_TRANSFER_SDR)
        val hlgProbe = probe1080p(colorTransfer = C.COLOR_TRANSFER_HLG)
        val pqProbe = probe1080p(colorTransfer = C.COLOR_TRANSFER_ST2084)

        // Pure SDR -> KEEP_HDR (no tone-map overhead)
        assertEquals(
            Composition.HDR_MODE_KEEP_HDR,
            PiStudioEngine.resolveCompositionHdrMode(baseIr, listOf(sdrProbe), hasMultiLaneOverlay = false),
        )
        // Pure HLG HDR video -> KEEP_HDR (preserves 10-bit HDR end-to-end)
        assertEquals(
            Composition.HDR_MODE_KEEP_HDR,
            PiStudioEngine.resolveCompositionHdrMode(baseIr, listOf(hlgProbe), hasMultiLaneOverlay = false),
        )
        // HDR + HTML overlay -> OpenGL tone-map to SDR
        assertEquals(
            Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
            PiStudioEngine.resolveCompositionHdrMode(baseIr.copy(hasHtmlGraphics = true), listOf(hlgProbe), hasMultiLaneOverlay = false),
        )
        // HDR + multi-lane PiP compositor -> OpenGL tone-map to SDR (required by DefaultVideoCompositor)
        assertEquals(
            Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
            PiStudioEngine.resolveCompositionHdrMode(baseIr, listOf(pqProbe), hasMultiLaneOverlay = true),
        )
        // Mixed HDR + SDR clip -> OpenGL tone-map to SDR
        assertEquals(
            Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
            PiStudioEngine.resolveCompositionHdrMode(baseIr, listOf(hlgProbe, sdrProbe), hasMultiLaneOverlay = false),
        )
    }

    @Test
    fun `computeStaticFadeAlpha and computeHsvHistogramRgba match exact math contracts`() {
        assertEquals(0f, StudioGpuEffects.computeStaticFadeAlpha(0L, 4000L, 1000L, 1000L), 1e-4f)
        assertEquals(0.5f, StudioGpuEffects.computeStaticFadeAlpha(500L, 4000L, 1000L, 1000L), 1e-4f)
        assertEquals(1f, StudioGpuEffects.computeStaticFadeAlpha(2000L, 4000L, 1000L, 1000L), 1e-4f)
        assertEquals(0.5f, StudioGpuEffects.computeStaticFadeAlpha(3500L, 4000L, 1000L, 1000L), 1e-4f)
        assertEquals(0f, StudioGpuEffects.computeStaticFadeAlpha(4000L, 4000L, 1000L, 1000L), 1e-4f)

        // Verify zero-copy RGBA ByteBuffer histogram matches ARGB IntArray histogram bit-for-bit
        val argb = intArrayOf(
            0xFFFF0000.toInt(), // red
            0xFF00FF00.toInt(), // green
            0xFF0000FF.toInt(), // blue
            0xFFFFFFFF.toInt(), // white
            0xFF102030.toInt(), // dark blue-gray
        )
        val rgbaBuf = ByteBuffer.allocateDirect(argb.size * 4)
        for (px in argb) {
            rgbaBuf.put(((px ushr 16) and 0xFF).toByte())
            rgbaBuf.put(((px ushr 8) and 0xFF).toByte())
            rgbaBuf.put((px and 0xFF).toByte())
            rgbaBuf.put(((px ushr 24) and 0xFF).toByte())
        }
        rgbaBuf.rewind()
        val (hArgb, lArgb) = AudioDspMath.computeHsvHistogram(argb)
        val (hRgba, lRgba) = AudioDspMath.computeHsvHistogramRgba(rgbaBuf, argb.size)
        assertEquals(lArgb, lRgba, 1e-9)
        for (i in hArgb.indices) {
            assertEquals("Bin $i mismatch", hArgb[i], hRgba[i], 1e-9)
        }
    }

    @Test
    fun `injectDeterministicClockShim neutralizes will-change in software mode, flushes layout before animations, and computes stationary frame signatures`() {
        val html = "<html><head><style>.anim{will-change:transform,opacity;}</style></head><body><div class=\"anim\">字幕</div></body></html>"
        val swShim = StudioGpuEffects.injectDeterministicClockShim(
            html = html,
            authoredW = 1080,
            authoredH = 1920,
            renderW = 1080,
            renderH = 1920,
            transparentBg = true,
            disableWillChange = true,
        )
        assertTrue("Software alpha overlay must neutralize will-change to prevent 64% horizontal squish", swShim.contains("will-change:auto!important"))
        assertTrue("Software mode must enable dirty vertical band reporting", swShim.contains("var __piReportDirtyBand = true;"))
        assertTrue("Must observe document.documentElement via MutationObserver with attributeOldValue for no-op filtering", swShim.contains("attributeOldValue: true"))
        assertTrue("Must drain MutationObserver synchronously via takeRecords()", swShim.contains("__piDomObserver.takeRecords()"))
        assertTrue("Must compute visual frame signature for zero-cost stationary reuse", swShim.contains("computeVisualFrameSig"))
        val flushIdx = swShim.indexOf("if (clipSig !== __piLastClipSig)")
        val getAnimsIdx = swShim.indexOf("if (document.getAnimations)", startIndex = flushIdx.coerceAtLeast(0))
        assertTrue("Layout flush on clip reveal must happen BEFORE document.getAnimations() seek", flushIdx in 1 until getAnimsIdx)

        val hwShim = StudioGpuEffects.injectDeterministicClockShim(
            html = html,
            authoredW = 1080,
            authoredH = 1920,
            renderW = 1080,
            renderH = 1920,
            transparentBg = false,
            disableWillChange = false,
        )
        assertFalse("Hardware Presentation path must not inject will-change override", hwShim.contains("will-change:auto!important"))
        assertTrue("Hardware Presentation path must skip dirty-band JS walk", hwShim.contains("var __piReportDirtyBand = false;"))
    }

    @Test
    fun `StudioSmartPlanner parses H264 SPS chroma subsampling and rejects yuv444p before 30s render failure`() {
        // Synthetic ITU-T H.264 Table 7-1 Annex-B SPS payloads (00 00 00 01 67 <profile> <constraints> <level> <exp-golomb>)
        val sps420 = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 100, 0x00, 0x28, 0xA8.toByte())
        val sps422 = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 122, 0x00, 0x28, 0xB8.toByte())
        val sps444 = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 244.toByte(), 0x00, 0x28, 0x91.toByte())
        val sps10bit = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 110, 0x00, 0x28, 0xA6.toByte())

        val info420 = StudioSmartPlanner.parseAvcSpsInfo(sps420)
        assertNotNull(info420)
        assertEquals(100, info420!!.profileIdc)
        assertEquals("4:2:0", info420.chromaSubsampling)
        assertEquals(8, info420.bitDepthLuma)

        val info422 = StudioSmartPlanner.parseAvcSpsInfo(sps422)
        assertNotNull(info422)
        assertEquals("4:2:2", info422!!.chromaSubsampling)
        assertEquals(8, info422.bitDepthLuma)

        val info444 = StudioSmartPlanner.parseAvcSpsInfo(sps444)
        assertNotNull(info444)
        assertEquals(244, info444!!.profileIdc)
        assertEquals("4:4:4", info444.chromaSubsampling)
        assertEquals(8, info444.bitDepthLuma)

        val info10 = StudioSmartPlanner.parseAvcSpsInfo(sps10bit)
        assertNotNull(info10)
        assertEquals("4:2:0", info10!!.chromaSubsampling)
        assertEquals(10, info10.bitDepthLuma)

        // Decoder preflight evaluator
        val (ok444, issue444) = StudioSmartPlanner.evaluateVideoDecoderSupport(
            videoMime = "video/avc",
            profile = 64, // AVCProfileHigh444
            chromaSubsampling = "4:4:4",
            bitDepth = 8,
            width = 1080,
            height = 1920,
        )
        assertFalse("yuv444p must fail preflight check", ok444)
        assertTrue("Expected clear yuv444p diagnosis: $issue444", issue444.orEmpty().contains("yuv444p"))

        val (ok420, issue420) = StudioSmartPlanner.evaluateVideoDecoderSupport(
            videoMime = "video/avc",
            profile = 8, // AVCProfileHigh
            chromaSubsampling = "4:2:0",
            bitDepth = 8,
            width = 1080,
            height = 1920,
            deviceSupportedProfiles = setOf(1, 2, 8),
            deviceSupportsSize = true,
        )
        assertTrue("Standard H.264 4:2:0 must pass preflight: $issue420", ok420)
        assertNull(issue420)

        val (okTooBig, issueTooBig) = StudioSmartPlanner.evaluateVideoDecoderSupport(
            videoMime = "video/avc",
            profile = 8,
            chromaSubsampling = "4:2:0",
            bitDepth = 8,
            width = 8192,
            height = 4320,
            deviceSupportedProfiles = setOf(8),
            deviceSupportsSize = false,
        )
        assertFalse("Oversized video must fail preflight", okTooBig)
        assertTrue(issueTooBig.orEmpty().contains("8192×4320"))
    }

    @Test
    fun `formatRenderError collapses giant CodecInfo dumps and parseLayoutAuditIssuesJson catches collapsed and clipped text`() {
        val noisyCause = IllegalStateException(
            "Invalid to call at Released state CodecInfo{configFormat=MediaFormat{mime=video/avc, width=1080, height=1920, profile=64, color-format=2135033992, extra=1234567890}, name=c2.qti.avc.decoder}",
        )
        val exportErr = androidx.media3.transformer.ExportException.createForAssetLoader(
            noisyCause,
            androidx.media3.transformer.ExportException.ERROR_CODE_DECODING_FAILED,
        )
        val badProbe = probe1080p().copy(
            chromaSubsampling = "4:4:4",
            decoderSupported = false,
            decoderIssue = "源视频为 H.264 High 4:4:4 (yuv444p)，Android 硬件与内置解码器均不支持（仅支持 4:2:0 / yuv420p）。",
        )
        val formatted = PiStudioEngine.formatRenderError(exportErr, listOf(badProbe))
        assertTrue("Must include error code 3002: $formatted", formatted.contains("3002"))
        assertTrue("Must surface yuv444p diagnosis prominently: $formatted", formatted.contains("yuv444p"))
        assertTrue("Must include actionable yuv420p fix: $formatted", formatted.contains("yuv420p"))
        assertTrue("Must collapse verbose CodecInfo dump: $formatted", !formatted.contains("extra=1234567890"))

        // Layout audit JSON parsing (exact JSON-encoded string returned by WebView.evaluateJavascript)
        val rawAuditJson = org.json.JSONObject.quote(
            """[
                {"severity":"error","rule":"layout-collapsed-element","selector":"#tag3","timeMs":1500,"text":"核心卖点","width":0,"height":42},
                {"severity":"error","rule":"element-clipped-out-of-bounds","selector":"#reveal","timeMs":2400,"text":"超长标题被截断","ovLeft":48,"ovRight":0,"ovTop":0,"ovBottom":0}
            ]""",
        )
        val parsed = PiStudioEngine.parseLayoutAuditIssuesJson(rawAuditJson, authoredW = 1080, authoredH = 1920)
        assertEquals(2, parsed.size)
        assertEquals("layout-collapsed-element", parsed[0].rule)
        assertEquals("error", parsed[0].severity)
        assertTrue(parsed[0].message.contains("#tag3"))
        assertEquals("element-clipped-out-of-bounds", parsed[1].rule)
        assertEquals("error", parsed[1].severity)
        assertTrue(parsed[1].message.contains("#reveal"))
        assertTrue(parsed[1].message.contains("左超出 48px"))
    }

    @Test
    fun `deterministic clock shim implements upstream HyperFrames runtime protocol hooks`() {
        val shimmed = StudioGpuEffects.injectDeterministicClockShim(
            html = "<!doctype html><html><head></head><body><div data-composition-id=\"c\">hi</div></body></html>",
            authoredW = 1080,
            authoredH = 1920,
            renderW = 1080,
            renderH = 1920,
            transparentBg = true,
            disableWillChange = false,
            reportDirtyBand = false,
        )
        assertTrue(shimmed.contains("hfApi.registerFrameSource"))
        assertTrue(shimmed.contains("window.__hfHasFrameSources"))
        assertTrue(shimmed.contains("window.lottie.getRegisteredAnimations"))
        assertTrue(shimmed.contains("window.anime.running"))
        assertTrue(shimmed.contains("window.__hfThreeTime = sec"))
        assertTrue(shimmed.contains("window.__hfTypegpuTime = sec"))
        assertTrue(shimmed.contains("window.__hfVariables || window.__hyperframesVars"))
        assertTrue(shimmed.contains("window.__renderReady = true"))
        assertTrue(shimmed.contains("document.fonts.forEach"))
        assertTrue(shimmed.contains("face.load()"))
        assertTrue(shimmed.contains("document.fonts.status === 'loading'"))
    }

    @Test
    fun `studio still honors exact timeMs without clamping to 5000ms fallback and infers landscape CSS canvas dimensions`() {
        val htmlNoDuration = """
            <!doctype html>
            <html>
            <head><style>body { width: 1920px; height: 1080px; margin: 0; }</style></head>
            <body><div id="stage"><h1>1932 / THE EMU WAR</h1></div></body>
            </html>
        """.trimIndent()
        val irNoDur = StudioTimelineIr.compileHyperFramesHtml(htmlNoDuration)
        assertEquals(1920, irNoDur.width)
        assertEquals(1080, irNoDur.height)
        assertFalse("Omitted data-duration must set hasExplicitDuration=false", irNoDur.hasExplicitDuration)

        val (t8, w8) = PiStudioEngine.resolveStillTimeMs(8000L, irNoDur)
        val (t22, w22) = PiStudioEngine.resolveStillTimeMs(22_000L, irNoDur)
        val (t30, w30) = PiStudioEngine.resolveStillTimeMs(30_000L, irNoDur)
        assertEquals(8000L, t8)
        assertEquals(22_000L, t22)
        assertEquals(30_000L, t30)
        assertNull(w8)
        assertNull(w22)
        assertNull(w30)

        // Even if a pure-HTML page declared a shorter data-duration, explicit still timeMs is honored with a warning
        val htmlShort = """
            <!doctype html>
            <html data-width="1920" data-height="1080" data-duration="0:05">
            <body><div>short</div></body>
            </html>
        """.trimIndent()
        val irShort = StudioTimelineIr.compileHyperFramesHtml(htmlShort)
        assertEquals(1920, irShort.width)
        assertEquals(1080, irShort.height)
        assertEquals(5000L, irShort.durationMs)
        assertTrue(irShort.hasExplicitDuration)
        val (tHtmlBeyond, warnBeyond) = PiStudioEngine.resolveStillTimeMs(22_000L, irShort)
        assertEquals(22_000L, tHtmlBeyond)
        assertNotNull(warnBeyond)

        // Video timeline with explicit duration still clamps cleanly to EOF so video decode never fails
        val videoIr = StudioTimelineIr.TimelineIr(
            durationMs = 10_000L,
            hasExplicitDuration = true,
            videoClips = listOf(StudioTimelineIr.VideoClipIr("v0", "clip.mp4", durationMs = 10_000L)),
        )
        val (tVid, warnVid) = PiStudioEngine.resolveStillTimeMs(15_000L, videoIr)
        assertEquals(10_000L, tVid)
        assertNotNull(warnVid)
    }

    @Test
    fun `parseLayoutAuditIssuesJson handles upstream layout, WCAG contrast, blank-span, and frozen-motion audits`() {
        val raw = org.json.JSONObject.quote(
            """[
                {"severity":"error","rule":"text_box_overflow","selector":"#headline","timeMs":1000,"text":"溢出标题","message":"Text extends outside its nearest visual/container box.","fixHint":"Widen #headline or reduce font-size."},
                {"severity":"warning","rule":"contrast-low","selector":".caption","timeMs":1500,"text":"浅灰字幕","ratio":2.65,"minRatio":4.5},
                {"severity":"warning","rule":"blank-span","selector":"stage","timeMs":2000,"text":""},
                {"severity":"warning","rule":"frozen-motion","selector":"composition","timeMs":3500,"text":""}
            ]""",
        )
        val parsed = PiStudioEngine.parseLayoutAuditIssuesJson(raw, authoredW = 1080, authoredH = 1920)
        assertEquals(4, parsed.size)
        assertEquals("text_box_overflow", parsed[0].rule)
        assertEquals("error", parsed[0].severity)
        assertTrue(parsed[0].message.contains("#headline"))
        assertTrue(parsed[0].fix.orEmpty().contains("Widen #headline"))

        assertEquals("contrast-low", parsed[1].rule)
        assertTrue(parsed[1].message.contains("2.65:1"))
        assertTrue(parsed[1].message.contains("4.5:1"))

        assertEquals("blank-span", parsed[2].rule)
        assertTrue(parsed[2].message.contains("空白帧"))

        assertEquals("frozen-motion", parsed[3].rule)
        assertTrue(parsed[3].message.contains("几何签名"))
    }

    @Test
    fun `WebViewLocalMediaResponder classifies allowlisted pi-runtime assets and blocks traversal`() {
        val ok = WebViewLocalMediaResponder.classifyLocalPath("/pi-runtime/shader-transitions.js", null)
        assertEquals(WebViewLocalMediaResponder.LocalRoute.RuntimeAsset("shader-transitions.js"), ok)

        assertNull(WebViewLocalMediaResponder.classifyLocalPath("/pi-runtime/../secret.js", null))
        assertNull(WebViewLocalMediaResponder.classifyLocalPath("/pi-runtime/audits/layout-audit.browser.js", null))
        assertNull(WebViewLocalMediaResponder.classifyLocalPath("/pi-runtime/unknown.js", null))
    }

    @Test
    fun `clock shim decodes complete images eagerly, nudges compositor, and honors forceRepaint`() {
        val shim = StudioGpuEffects.injectDeterministicClockShim(
            html = "<html><head></head><body><img src=\"card.png\"></body></html>",
            authoredW = 1080,
            authoredH = 1920,
            renderW = 1080,
            renderH = 1920,
            transparentBg = false,
        )
        assertTrue(shim.contains("function __piDecodeImg("))
        assertTrue(shim.contains("window.__piStudioNudgeCompositor = function()"))
        assertTrue(shim.contains("window.__piStudioSeek = function(ms, forceRepaint)"))
        assertFalse(shim.contains("if (!im.complete && typeof im.decode === 'function')"))
    }

    @Test
    fun `4K scaling handles proportional upscale without warning spam, recovers data-width vs CSS mismatch, and ignores descendant selectors`() {
        // 1. 1080p HTML upscaled to 4K via overrides -> same 16:9 aspect -> info (no warning spam) + 2x !important shim
        val html1080 = """
            <!doctype html>
            <html><head><style>#composition { width: 1920px; height: 1080px; } body .card { width: 400px; height: 200px; }</style></head>
            <body><div id="composition" data-composition-id="c" data-width="1920" data-height="1080" data-duration="5s"><div class="card">Hi</div></div></body></html>
        """.trimIndent()
        val ir4k = StudioTimelineIr.compileHyperFramesHtml(html1080, overrides = JSONObject().put("width", 3840).put("height", 2160))
        assertEquals(1920, ir4k.authoredWidth)
        assertEquals(1080, ir4k.authoredHeight)
        assertEquals(3840, ir4k.width)
        assertEquals(2160, ir4k.height)
        assertTrue(ir4k.issues.none { it.severity == "warning" && it.rule == "dimension-mismatch" })
        assertTrue(ir4k.issues.any { it.severity == "info" && it.rule == "dimension-mismatch" })
        val shim4k = StudioGpuEffects.injectDeterministicClockShim(html1080, 1920, 1080, 3840, 2160, transparentBg = false)
        assertTrue(shim4k.contains("width:3840px!important;height:2160px!important;"))
        assertTrue(shim4k.contains("transform-origin:0 0!important;transform:scale(2.0,2.0)!important;"))

        // 2. data-width="3840" data-height="2160" with unscaled 1920x1080 CSS -> auto-recovers authoredWidth=1920 + warns
        val mismatchHtml = html1080.replace("data-width=\"1920\" data-height=\"1080\"", "data-width=\"3840\" data-height=\"2160\"")
        val irRecover = StudioTimelineIr.compileHyperFramesHtml(mismatchHtml)
        assertEquals(1920, irRecover.authoredWidth)
        assertEquals(1080, irRecover.authoredHeight)
        assertEquals(3840, irRecover.width)
        assertEquals(2160, irRecover.height)
        assertTrue(irRecover.issues.any { it.severity == "warning" && it.rule == "css-canvas-size-mismatch" })

        // 3. CSS-only 1920x1080 (no data-width) + --width 3840 --height 2160 -> CSS takes priority over override for authored size
        val cssOnlyHtml = """
            <html><head><style>body { width: 1920px; height: 1080px; } body .badge { width: 320px; height: 140px; }</style></head>
            <body><div class="badge">Tag</div></body></html>
        """.trimIndent()
        val irCssOnly = StudioTimelineIr.compileHyperFramesHtml(cssOnlyHtml, overrides = JSONObject().put("width", 3840).put("height", 2160))
        assertEquals(1920, irCssOnly.authoredWidth)
        assertEquals(1080, irCssOnly.authoredHeight)
        assertEquals(3840, irCssOnly.width)
        assertEquals(2160, irCssOnly.height)

        // 4. Descendant selector alone (body .card) must NOT trigger css-canvas-size-mismatch on responsive 4K HTML
        val responsive4k = """
            <html><head><style>html, body { width: 100%; height: 100%; } body .card { width: 400px; height: 200px; }</style></head>
            <body><div data-composition-id="r" data-width="3840" data-height="2160" data-duration="5s"><div class="card">4K</div></div></body></html>
        """.trimIndent()
        val irResp4k = StudioTimelineIr.compileHyperFramesHtml(responsive4k)
        assertEquals(3840, irResp4k.authoredWidth)
        assertEquals(2160, irResp4k.authoredHeight)
        assertTrue(irResp4k.issues.none { it.rule == "css-canvas-size-mismatch" })

        // 5. Aspect-ratio distortion (16:9 -> 9:16) MUST still emit severity=warning
        val irDistort = StudioTimelineIr.compileHyperFramesHtml(html1080, overrides = JSONObject().put("width", 1080).put("height", 1920))
        assertTrue(irDistort.issues.any { it.severity == "warning" && it.rule == "dimension-mismatch" })
    }

    @Test
    fun `stripViewportMetaTags neutralizes author viewport meta tags while preserving other metadata for native 4K`() {
        val native4kWithViewport = """
            <!doctype html>
            <html>
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1.0">
              <meta content="width=1920, height=1080" name='viewport' />
              <meta name="description" content="4K scene">
            </head>
            <body data-composition-id="three-4k" data-width="3840" data-height="2160" data-duration="5s">
              <canvas id="c"></canvas>
            </body>
            </html>
        """.trimIndent()

        val shimmed = StudioGpuEffects.injectDeterministicClockShim(
            html = native4kWithViewport,
            authoredW = 3840,
            authoredH = 2160,
            renderW = 3840,
            renderH = 2160,
            transparentBg = false,
        )
        assertFalse(shimmed.contains("width=device-width"))
        assertFalse(shimmed.contains("width=1920"))
        assertTrue(shimmed.contains("""<meta charset="utf-8">"""))
        assertTrue(shimmed.contains("""<meta name="description" content="4K scene">"""))
        assertTrue(shimmed.contains("html{margin:0!important;padding:0!important;width:3840px!important;height:2160px!important;"))
        assertTrue(shimmed.contains("body{margin:0!important;padding:0!important;width:3840px!important;height:2160px!important;"))
        assertFalse(shimmed.contains("transform:scale("))
    }
}


