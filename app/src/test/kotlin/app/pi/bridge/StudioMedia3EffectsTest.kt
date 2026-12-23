package app.pi.bridge

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.GainProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.SpeedProviderUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.ChannelMappingAudioProcessor
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import androidx.media3.transformer.Composition
import app.pi.bridge.studio.PiStudioEngine
import app.pi.bridge.studio.StudioMedia3Effects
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
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure-JVM unit tests for native Jetpack Media3 1.11.1 passthrough and bytecode-verified invariants
 * in [StudioMedia3Effects], [StudioTimelineIr], [StudioSmartPlanner], and [PiStudioEngine].
 */
@OptIn(UnstableApi::class)
class StudioMedia3EffectsTest {

    // ----------------------------------------- 1. Video Effects & Guards ----

    @Test
    fun `parseVideoEffects parses all 15 official Media3 GPU effects and clamps blur_bg scale safely`() {
        val arr = JSONArray()
            .put(JSONObject().put("type", "crop").put("left", -0.5).put("right", 0.5).put("bottom", -0.5).put("top", 0.5))
            .put(JSONObject().put("type", "scale_rotate").put("scaleX", 1.25).put("scaleY", 0.75).put("rotationDegrees", 90))
            .put(JSONObject().put("type", "lanczos").put("width", 1920).put("height", 1080).put("flexibleOrientation", true))
            .put(JSONObject().put("type", "brightness").put("value", 0.3).put("startMs", 500).put("endMs", 2500))
            .put(JSONObject().put("type", "contrast").put("value", -0.2))
            .put(JSONObject().put("type", "hsl").put("hue", 15).put("saturation", 25).put("lightness", -10))
            .put(JSONObject().put("type", "rgb").put("red", 1.1).put("green", 0.95).put("blue", 0.85))
            .put(JSONObject().put("type", "filter").put("mode", "grayscale"))
            .put(JSONObject().put("type", "lut").put("path", "/workspace/film.cube"))
            .put(JSONObject().put("type", "blur").put("sigma", 12.0).put("numStdDev", 2.5))
            .put(JSONObject().put("type", "blur_bg").put("sigma", 24.0).put("scaleX", 0.05).put("scaleY", 2.0))
            .put(JSONObject().put("type", "alpha").put("value", 0.65))
            .put(JSONObject().put("type", "fps").put("targetFps", 24.0))
            .put(JSONObject().put("type", "text").put("text", "LIVE").put("color", "#FF0000").put("backgroundColor", "#80000000").put("sizePx", 64).put("bold", true).put("x", 0.5).put("y", 0.8))
            .put(JSONObject().put("type", "image").put("path", "/workspace/logo.png").put("x", -0.7).put("y", -0.7).put("alpha", 0.8))

        val issues = mutableListOf<StudioTimelineIr.LintIssue>()
        val specs = StudioMedia3Effects.parseVideoEffects(arr, "effects", issues)

        assertTrue("Expected zero lint issues, got: $issues", issues.isEmpty())
        assertEquals(15, specs.size)
        assertEquals(StudioMedia3Effects.SUPPORTED_VIDEO_EFFECT_TYPES, specs.map { it.type }.toSet())

        val brightness = specs.first { it.type == "brightness" }
        assertEquals(500L, brightness.startMs)
        assertEquals(2500L, brightness.endMs)
        assertTrue(brightness.requiresSdrToneMap())

        // blur_bg scale MUST clamp to [0.33, 1.0] to prevent SharpSeparableConvolutionShaderProgram 1/scale GPU OOM
        val blurBg = specs.first { it.type == "blur_bg" }
        assertEquals(0.33f, blurBg.scaleX, 1e-4f)
        assertEquals(1.0f, blurBg.scaleY, 1e-4f)

        // RgbFilter(grayscale) supports native HDR (Rec.2020 matrix), while filter(inverted) requires SDR tone-map
        assertFalse(specs.first { it.type == "filter" }.requiresSdrToneMap())
        assertTrue(StudioMedia3Effects.VideoEffectSpec(type = "filter", mode = "inverted").requiresSdrToneMap())
    }

    @Test
    fun `parseVideoEffects rejects invalid definitions and unsafe TimestampWrapper targets`() {
        val arr = JSONArray()
            .put(JSONObject().put("type", "unknown_fx"))
            .put(JSONObject().put("type", "brightness").put("startMs", 2000).put("endMs", 1000))
            .put(JSONObject().put("type", "fps").put("targetFps", 12).put("startMs", 0).put("endMs", 1000))
            .put(JSONObject().put("type", "crop").put("left", -0.5).put("right", 0.5).put("startMs", 100).put("endMs", 500))
            .put(JSONObject().put("type", "crop").put("left", 0.5).put("right", -0.5))
            .put(JSONObject().put("type", "lut"))
            .put(JSONObject().put("type", "text").put("text", "   "))
            .put(JSONObject().put("type", "filter").put("mode", "sepia"))
            .put(JSONObject().put("type", "lanczos").put("width", 0).put("height", 1080))

        val issues = mutableListOf<StudioTimelineIr.LintIssue>()
        val specs = StudioMedia3Effects.parseVideoEffects(arr, "effects", issues)

        assertTrue(specs.isEmpty())
        assertEquals(
            setOf(
                "unsupported-video-effect",
                "invalid-effect-range",
                "invalid-timestamp-wrapper",
                "invalid-crop-bounds",
                "missing-effect-path",
                "missing-effect-text",
                "invalid-filter-mode",
                "invalid-lanczos-size",
            ),
            issues.map { it.rule }.toSet(),
        )
        assertTrue(issues.all { it.severity == "error" })
    }

    // ----------------------------------------- 2. Audio Processors ----

    @Test
    fun `buildAudioProcessors instantiates all 5 official processors, 1-6ch pan, and scaled gain_curve fades`() {
        val arr = JSONArray()
            .put(JSONObject().put("type", "skip_silence").put("minSilenceMs", 180).put("silenceThreshold", 900))
            .put(JSONObject().put("type", "pitch").put("pitch", 1.25).put("outputSampleRateHz", 48000))
            .put(JSONObject().put("type", "channel_mix").put("mode", "mono"))
            .put(JSONObject().put("type", "channel_mix").put("mode", "stereo"))
            .put(JSONObject().put("type", "channel_mix").put("mode", "pan").put("pan", -0.6))
            .put(
                JSONObject()
                    .put("type", "channel_mix")
                    .put("mode", "matrix")
                    .put("inputChannels", 2)
                    .put("outputChannels", 2)
                    .put("matrix", JSONArray().put(0.8).put(0.2).put(0.2).put(0.8)),
            )
            .put(JSONObject().put("type", "channel_map").put("channels", JSONArray().put(0).put(0)))
            .put(
                JSONObject()
                    .put("type", "gain_curve")
                    .put("gain", 0.5)
                    .put(
                        "fades",
                        JSONArray()
                            .put(JSONObject().put("startMs", 0).put("durationMs", 1000).put("mode", "in_linear")),
                    ),
            )

        val issues = mutableListOf<StudioTimelineIr.LintIssue>()
        val specs = StudioMedia3Effects.parseAudioEffects(arr, "audioEffects", issues)
        assertTrue("Expected zero lint issues, got: $issues", issues.isEmpty())

        val processors = StudioMedia3Effects.buildAudioProcessors(specs)
        assertEquals(8, processors.size)
        assertTrue(processors[0] is SilenceSkippingAudioProcessor)
        assertTrue(processors[1] is SonicAudioProcessor)
        assertTrue(processors[2] is ChannelMixingAudioProcessor)
        assertTrue(processors[3] is ChannelMixingAudioProcessor)
        assertTrue(processors[4] is ChannelMixingAudioProcessor)
        assertTrue(processors[5] is ChannelMixingAudioProcessor)
        assertTrue(processors[6] is ChannelMappingAudioProcessor)
        assertTrue(processors[7] is GainProcessor)

        // Verify pan matrices cover ALL 1..8 input channels (including 7.0 / 7.1) cleanly with constant-power gains
        val centerMats = StudioMedia3Effects.buildPanMatrices(0f)
        assertEquals(8, centerMats.size)
        assertEquals((1..8).toList(), centerMats.map { it.inputChannelCount })
        assertTrue(centerMats.all { it.outputChannelCount == 2 })
        assertTrue(centerMats[1].isIdentity) // 2ch center pan is exact identity
        val hardLeft = StudioMedia3Effects.buildPanMatrices(-1f)
        assertEquals(1f, hardLeft[1].getMixingCoefficient(0, 0), 1e-4f)
        assertEquals(0f, hardLeft[1].getMixingCoefficient(1, 1), 1e-4f)

        // Verify gain_curve with baseGain=0.5 scales official FADE_IN_LINEAR smoothly toward 0.5 (never pops up to 1.0!)
        val scaledFade = StudioMedia3Effects.scaleFadeProvider(0.5f, androidx.media3.common.audio.DefaultGainProvider.FADE_IN_LINEAR)
        assertEquals(0.0f, scaledFade.getGainFactorAt(0L, 1000L), 1e-4f)
        assertEquals(0.25f, scaledFade.getGainFactorAt(500L, 1000L), 1e-4f)
        assertEquals(0.50f, scaledFade.getGainFactorAt(1000L, 1000L), 1e-4f)
        // Base gain == 1.0 returns the official FadeProvider constant directly without wrapper overhead
        assertTrue(
            StudioMedia3Effects.scaleFadeProvider(1.0f, androidx.media3.common.audio.DefaultGainProvider.FADE_OUT_EQUAL_POWER)
                === androidx.media3.common.audio.DefaultGainProvider.FADE_OUT_EQUAL_POWER,
        )
    }

    @Test
    fun `parseAudioEffects validates unsupported type, missing channel map, and bad or negative matrix`() {
        val arr = JSONArray()
            .put(JSONObject().put("type", "reverb_custom"))
            .put(JSONObject().put("type", "channel_map"))
            .put(
                JSONObject()
                    .put("type", "channel_mix")
                    .put("mode", "matrix")
                    .put("inputChannels", 2)
                    .put("outputChannels", 2)
                    .put("matrix", JSONArray().put(1.0).put(-0.5).put(0.0).put(1.0)),
            )

        val issues = mutableListOf<StudioTimelineIr.LintIssue>()
        assertTrue(StudioMedia3Effects.parseAudioEffects(arr, "audioEffects", issues).isEmpty())
        assertEquals(
            setOf("unsupported-audio-effect", "missing-channel-map", "invalid-channel-matrix"),
            issues.map { it.rule }.toSet(),
        )
    }

    // ----------------------------------------- 3. SpeedProvider + Official SpeedProviderUtil ----

    @Test
    fun `buildSpeedProvider satisfies official Media3 SpeedProviderMapper and SpeedProviderUtil`() {
        // 0..2s @ 1.0x (2s) + 2..4s @ 0.5x (4s) + 4..8s @ 2.0x (2s) => exact 8s output
        val arr = JSONArray()
            .put(JSONObject().put("startMs", 2000).put("endMs", 4000).put("speed", 0.5))
            .put(JSONObject().put("startMs", 4000).put("speed", 2.0))

        val issues = mutableListOf<StudioTimelineIr.LintIssue>()
        val segments = StudioMedia3Effects.parseSpeedSegments(arr, "clips[0].speedSegments", issues)
        assertTrue(issues.isEmpty())

        val provider = StudioMedia3Effects.buildSpeedProvider(1.0f, segments)
        assertNotNull(provider)
        assertEquals(1.0f, provider!!.getSpeed(0L), 1e-4f)
        assertEquals(2_000_000L, provider.getNextSpeedChangeTimeUs(0L))
        assertEquals(0.5f, provider.getSpeed(2_000_000L), 1e-4f)
        assertEquals(4_000_000L, provider.getNextSpeedChangeTimeUs(2_000_000L))
        assertEquals(2.0f, provider.getSpeed(4_500_000L), 1e-4f)
        assertEquals(C.TIME_UNSET, provider.getNextSpeedChangeTimeUs(4_500_000L))

        // Direct validation through Media3's OWN internal SpeedProviderMapper
        val mapper = SpeedProviderUtil.SpeedProviderMapper(provider)
        assertEquals(2_000_000L, mapper.getAdjustedTimeUs(2_000_000L))
        assertEquals(6_000_000L, mapper.getAdjustedTimeUs(4_000_000L))
        assertEquals(8_000_000L, mapper.getAdjustedTimeUs(8_000_000L))
        assertEquals(8000L, StudioMedia3Effects.computeSpeedMappedDurationMs(8000L, 1.0f, segments))
        // Reverse mapping for studio still() seeking: output 6000ms -> source 4000ms!
        assertEquals(4000L, StudioMedia3Effects.mapOutputTimeToSourceMs(6000L, 1.0f, segments))
        assertNull(StudioMedia3Effects.buildSpeedProvider(1.0f, emptyList()))
    }

    // ----------------------------------------- 4. Adobe .cube 3D LUT Parser ----

    @Test
    fun `parseAdobeCubeLut handles tabs, exact cube r g b axis order, and 65-to-33 GPU texture subsampling`() {
        val cube2 = """
            # Tab-separated header
            TITLE "Unit Test"
            LUT_3D_SIZE	2
            0.0 0.0 0.0
            1.0 0.0 0.0
            0.0 1.0 0.0
            1.0 1.0 0.0
            0.0 0.0 1.0
            1.0 0.0 1.0
            0.0 1.0 1.0
            1.0 1.0 1.0
        """.trimIndent()
        val c2 = StudioMedia3Effects.parseAdobeCubeLut(cube2)
        assertEquals(2, c2.size)
        assertEquals(0xFFFF0000.toInt(), c2[1][0][0])
        assertEquals(0xFF00FF00.toInt(), c2[0][1][0])
        assertEquals(0xFF0000FF.toInt(), c2[0][0][1])
        assertEquals(0xFFFFFFFF.toInt(), c2[1][1][1])

        // 65-point DaVinci cube MUST downsample cleanly to 33^3 so N^2=1089 <= 4096 GPU limit
        val sb = StringBuilder("LUT_3D_SIZE 65\n")
        for (b in 0 until 65) {
            for (g in 0 until 65) {
                for (r in 0 until 65) {
                    sb.append(r / 64f).append(' ').append(g / 64f).append(' ').append(b / 64f).append('\n')
                }
            }
        }
        val c33 = StudioMedia3Effects.parseAdobeCubeLut(sb.toString())
        assertEquals(33, c33.size)
        assertEquals(0xFF000000.toInt(), c33[0][0][0])
        assertEquals(0xFFFF0000.toInt(), c33[32][0][0])
        assertEquals(0xFFFFFFFF.toInt(), c33[32][32][32])
    }

    @Test
    fun `parseAdobeCubeLut rejects 1D LUT and mismatched row counts`() {
        try {
            StudioMedia3Effects.parseAdobeCubeLut("LUT_1D_SIZE 2\n0.0 0.0 0.0\n1.0 1.0 1.0\n")
            fail("Expected BAD_REQUEST for 1D LUT")
        } catch (e: DeviceActionException) {
            assertEquals(DeviceDenial.BAD_REQUEST, e.denial.code)
        }
        try {
            StudioMedia3Effects.parseAdobeCubeLut("LUT_3D_SIZE 2\n0.0 0.0 0.0\n1.0 1.0 1.0\n")
            fail("Expected BAD_REQUEST for truncated 3D LUT")
        } catch (e: DeviceActionException) {
            assertEquals(DeviceDenial.BAD_REQUEST, e.denial.code)
        }
    }

    // ----------------------------------------- 5. Timeline IR, SmartPlanner & HDR ----

    private fun sampleSdrProbe(durationMs: Long = 5000L) = StudioSmartPlanner.StreamProbe(
        valid = true, hasVideo = true, hasAudio = true,
        width = 1080, height = 1920, rotation = 0, durationMs = durationMs,
        videoMime = "video/avc", audioMime = "audio/mp4a-latm",
        colorTransfer = C.COLOR_TRANSFER_SDR, decoderSupported = true,
    )

    private fun sampleHdrProbe(durationMs: Long = 5000L) = sampleSdrProbe(durationMs).copy(
        videoMime = "video/hevc", colorTransfer = C.COLOR_TRANSFER_HLG,
    )

    @Test
    fun `timeline JSON, SmartPlanner Tier routing, HDR auto tone-map, and verifyTimesMs work end-to-end`() {
        val cleanSpec = JSONObject().put("clips", JSONArray().put(JSONObject().put("source", "/workspace/a.mp4")))
        val cleanIr = StudioTimelineIr.parseTimelineJson(cleanSpec)
        val cleanPass = StudioSmartPlanner.evaluatePassthrough(cleanIr, listOf(sampleSdrProbe()), explicitResize = false)
        assertTrue(cleanPass.canTransmuxVideo)
        assertTrue(cleanPass.canTransmuxAudio)
        assertEquals(StudioTimelineIr.RenderTier.TIER_0_PASSTHROUGH, StudioSmartPlanner.selectTier(cleanIr, cleanPass))

        val fxSpec = JSONObject(cleanSpec.toString())
            .put("hdrMode", "tone_map")
            .put("iFrameIntervalSec", 2.0)
            .put("maxBFrames", 2)
            .put("effects", JSONArray().put(JSONObject().put("type", "contrast").put("value", 0.25)))
            .put("audioEffects", JSONArray().put(JSONObject().put("type", "skip_silence")))
        fxSpec.getJSONArray("clips").getJSONObject(0)
            .put("inMs", 0).put("outMs", 4000)
            .put("speedSegments", JSONArray().put(JSONObject().put("startMs", 0).put("endMs", 4000).put("speed", 2.0)))
        val fxIr = StudioTimelineIr.parseTimelineJson(fxSpec)
        assertFalse(fxIr.hasBlockingErrors())
        assertEquals(2000L, fxIr.videoClips[0].durationMs)
        assertNotEquals(cleanIr.contentFingerprint(), fxIr.contentFingerprint())
        val fxPass = StudioSmartPlanner.evaluatePassthrough(fxIr, listOf(sampleSdrProbe()), explicitResize = false)
        assertFalse(fxPass.canTransmuxVideo)
        assertEquals(StudioTimelineIr.RenderTier.TIER_1_MEDIA3_HARDWARE, StudioSmartPlanner.selectTier(fxIr, fxPass))

        // Audio-only effect keeps video transmuxing while re-encoding audio
        val audioFxSpec = JSONObject(cleanSpec.toString())
            .put("audioEffects", JSONArray().put(JSONObject().put("type", "pitch").put("pitch", 1.1)))
        val audioFxPass = StudioSmartPlanner.evaluatePassthrough(
            StudioTimelineIr.parseTimelineJson(audioFxSpec), listOf(sampleSdrProbe()), explicitResize = false,
        )
        assertTrue(audioFxPass.canTransmuxVideo)
        assertFalse(audioFxPass.canTransmuxAudio)

        // HDR safety: HDR-capable blur/grayscale keep HDR; SDR-only LUT forces OpenGL tone-map even if hdrMode="keep"
        val hdrProbe = listOf(sampleHdrProbe())
        val hdrGrayIr = StudioTimelineIr.parseTimelineJson(
            JSONObject(cleanSpec.toString()).put("effects", JSONArray().put(JSONObject().put("type", "filter").put("mode", "grayscale"))),
        )
        assertEquals(Composition.HDR_MODE_KEEP_HDR, PiStudioEngine.resolveCompositionHdrMode(hdrGrayIr, hdrProbe, false))

        val hdrLutIr = StudioTimelineIr.parseTimelineJson(
            JSONObject(cleanSpec.toString())
                .put("hdrMode", "keep")
                .put("effects", JSONArray().put(JSONObject().put("type", "lut").put("path", "/workspace/look.cube"))),
        )
        assertEquals(
            Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
            PiStudioEngine.resolveCompositionHdrMode(hdrLutIr, hdrProbe, false),
        )

        // Explicit verifyTimesMs clamping
        val times = PiStudioEngine.parseVerifyFrameTimes(
            JSONObject().put("verifyTimesMs", JSONArray().put(1500).put(300).put(99999).put(300)),
            durationMs = 5000L,
        )
        assertEquals(listOf(300L, 1500L, 4920L), times)
        StudioSmartPlanner.clearProbeCache()
    }

    // ----------------------------------------- 6. Audit Fixes & Media3 1.11.1 Edge Cases ----

    @Test
    fun `gain_curve rejects gain above 1_0 to prevent Media3 GainProcessor short wrap-around`() {
        val arr = JSONArray()
            .put(JSONObject().put("type", "gain_curve").put("gain", 1.5))
            .put(JSONObject().put("type", "gain_curve").put("gain", -0.1))
        val issues = mutableListOf<StudioTimelineIr.LintIssue>()
        assertTrue(StudioMedia3Effects.parseAudioEffects(arr, "audioEffects", issues).isEmpty())
        assertEquals(2, issues.size)
        assertTrue(issues.all { it.rule == "invalid-gain-curve" && it.severity == "error" })
    }

    @Test
    fun `flattenSlowMotion rejects trim and multi-clip timelines per Media3 EditedMediaItem contract`() {
        val trimmedSpec = JSONObject().put(
            "clips",
            JSONArray().put(
                JSONObject()
                    .put("source", "/workspace/slomo.mp4")
                    .put("inMs", 500)
                    .put("flattenSlowMotion", true),
            ),
        )
        val trimmedIr = StudioTimelineIr.parseTimelineJson(trimmedSpec)
        assertTrue(trimmedIr.hasBlockingErrors())
        assertTrue(trimmedIr.issues.any { it.rule == "flatten-slow-motion-with-trim" })

        val multiSpec = JSONObject().put(
            "clips",
            JSONArray()
                .put(JSONObject().put("source", "/workspace/slomo.mp4").put("flattenSlowMotion", true))
                .put(JSONObject().put("source", "/workspace/b.mp4")),
        )
        val multiIr = StudioTimelineIr.parseTimelineJson(multiSpec)
        assertTrue(multiIr.hasBlockingErrors())
        assertTrue(multiIr.issues.any { it.rule == "flatten-slow-motion-multi-clip" })
    }

    @Test
    fun `speedSegments with explicit durationMs computes outMs via mapOutputTimeToSourceMs`() {
        // 0..2s @ 0.5x (outputs 4s) + 2..end @ 2.0x => 5s output requires 2s + 2s = 4s source!
        val spec = JSONObject().put(
            "clips",
            JSONArray().put(
                JSONObject()
                    .put("source", "/workspace/a.mp4")
                    .put("inMs", 1000)
                    .put("durationMs", 5000)
                    .put(
                        "speedSegments",
                        JSONArray()
                            .put(JSONObject().put("startMs", 0).put("endMs", 2000).put("speed", 0.5))
                            .put(JSONObject().put("startMs", 2000).put("speed", 2.0)),
                    ),
            ),
        )
        val ir = StudioTimelineIr.parseTimelineJson(spec)
        assertFalse(ir.hasBlockingErrors())
        assertEquals(5000L, ir.videoClips[0].outMs)
        assertTrue(StudioMedia3Effects.hasSpeedUp(1.0f, ir.videoClips[0].speedSegments))
        assertFalse(StudioMedia3Effects.hasSpeedUp(0.5f, emptyList()))
    }

    @Test
    fun `custom encoder flags disable Tier 0 passthrough and update contentFingerprint`() {
        val baseSpec = JSONObject().put("clips", JSONArray().put(JSONObject().put("source", "/workspace/a.mp4")))
        val baseIr = StudioTimelineIr.parseTimelineJson(baseSpec)
        for ((k, v) in listOf(
            "iFrameIntervalSec" to 1.0,
            "maxBFrames" to 0,
            "portraitEncoding" to true,
            "retainUltraHdr" to true,
        )) {
            val modified = JSONObject(baseSpec.toString()).put(k, v)
            val ir = StudioTimelineIr.parseTimelineJson(modified)
            val pass = StudioSmartPlanner.evaluatePassthrough(ir, listOf(sampleSdrProbe()), explicitResize = false)
            assertFalse("Expected passthrough disabled when $k=$v", pass.canTransmuxVideo)
            assertEquals("custom_encoder_settings", pass.reason)
            assertNotEquals("Expected fingerprint change when $k=$v", baseIr.contentFingerprint(), ir.contentFingerprint())
        }
    }

    @Test
    fun `dynamic CanvasOverlay text, HDR static text, 4K blur_bg clamping, simple FrameDrop, and isActiveAt work accurately`() {
        // Static text supports HDR; dynamic CanvasOverlay text requires SDR tone-map
        val staticText = StudioMedia3Effects.VideoEffectSpec(type = "text", text = "TITLE")
        val dynamicText = StudioMedia3Effects.VideoEffectSpec(type = "text", text = "T+{timecode} ({seconds})")
        assertFalse(staticText.isDynamicText())
        assertFalse(staticText.requiresSdrToneMap())
        assertTrue(dynamicText.isDynamicText())
        assertTrue(dynamicText.requiresSdrToneMap())
        assertEquals("T+00:01:02.500 (62.5s)", StudioMedia3Effects.formatDynamicText("T+{timecode} ({seconds})", 62_500L))
        assertEquals("00:05.0", StudioMedia3Effects.formatDynamicText("{time}", 5_000L))

        // 4K blur_bg caps intermediate texture dim <= 4096 so scaleX=0.33 on 3840px raises to ~0.9375
        val (safeX, safeY) = StudioMedia3Effects.computeSafeBlurBgScale(0.33f, 0.33f, 3840, 2160)
        assertTrue("3840 / safeX must be <= 4096, got ${3840f / safeX}", 3840f / safeX <= 4096.5f)
        assertTrue("2160 / safeY must be <= 4096, got ${2160f / safeY}", 2160f / safeY <= 4096.5f)

        // FrameDropEffect simple integer divisor detection
        assertTrue(StudioMedia3Effects.shouldUseSimpleFrameDrop(60f, 30f))
        assertTrue(StudioMedia3Effects.shouldUseSimpleFrameDrop(60f, 15f))
        assertFalse(StudioMedia3Effects.shouldUseSimpleFrameDrop(60f, 24f))
        assertFalse(StudioMedia3Effects.shouldUseSimpleFrameDrop(30f, 60f))
        assertFalse(StudioMedia3Effects.shouldUseSimpleFrameDrop(0f, 30f))

        // 7ch & 8ch constant-power downmix matrices stay positive & bounded
        val mat8to2 = StudioMedia3Effects.constantPowerMatrix(8, 2)
        assertEquals(8, mat8to2.inputChannelCount)
        assertEquals(2, mat8to2.outputChannelCount)
        assertTrue(mat8to2.getMixingCoefficient(0, 0) > 0f)
        assertEquals(0f, mat8to2.getMixingCoefficient(0, 1), 1e-6f)
        val mat7to1 = StudioMedia3Effects.constantPowerMatrix(7, 1)
        assertEquals(7, mat7to1.inputChannelCount)
        assertEquals(1, mat7to1.outputChannelCount)

        // Timed effect window evaluation for FrameExtractor still rendering
        val timed = StudioMedia3Effects.VideoEffectSpec(type = "contrast", value = 0.3f, startMs = 1000L, endMs = 3000L)
        assertFalse(timed.isActiveAt(999L))
        assertTrue(timed.isActiveAt(1000L))
        assertTrue(timed.isActiveAt(3000L))
        assertFalse(timed.isActiveAt(3001L))
    }
}
