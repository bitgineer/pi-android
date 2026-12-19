package app.pi.bridge

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import app.pi.bridge.media.AudioDspMath
import app.pi.bridge.media.AudioMetricsAnalyzerProcessor
import app.pi.bridge.media.MediaAnalyzerEngine
import app.pi.bridge.media.PiMuxerFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-JVM mathematical & architectural test suite for Pi Android's Media v4 DSP,
 * Analysis, Multi-Container Muxer, and Live Draft routing stack:
 * - ITU-R BS.1770-4 LUFS & gating
 * - 4x Kaiser-sinc True-Peak oversampler
 * - Cooley-Tukey FFT + Spectral-Flux BPM detector
 * - VAD + AudioMetricsAnalyzerProcessor
 * - HSV Bhattacharyya scene cut + flash rejection
 * - Multi-container PiMuxerFactory
 * - MediaAnalyzerEngine batch contact sheet & clip range validation
 */
@OptIn(UnstableApi::class)
class ProMediaEngineTest {

    private fun runProcessorPcm16(
        processor: AudioProcessor,
        samples: DoubleArray,
        sampleRate: Int = 48000,
        channels: Int = 2,
        chunkFrames: Int = 512,
    ): DoubleArray {
        val fmt = AudioProcessor.AudioFormat(sampleRate, channels, C.ENCODING_PCM_16BIT)
        processor.configure(fmt)
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val totalFrames = samples.size / channels
        val outList = ArrayList<Double>(samples.size + 4096)

        fun drain() {
            while (true) {
                val outBuf = processor.output
                if (!outBuf.hasRemaining()) break
                while (outBuf.remaining() >= 2) {
                    outList.add(outBuf.short.toDouble() / 32768.0)
                }
            }
        }

        var pos = 0
        while (pos < totalFrames) {
            val n = minOf(chunkFrames, totalFrames - pos)
            val inBuf = ByteBuffer.allocate(n * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until n * channels) {
                val v = (samples[pos * channels + i].coerceIn(-1.0, 0.99996948) * 32767.0).toInt().toShort()
                inBuf.putShort(v)
            }
            inBuf.flip()
            processor.queueInput(inBuf)
            drain()
            pos += n
        }

        processor.queueEndOfStream()
        drain()
        processor.reset()
        return outList.toDoubleArray()
    }

    // ----------------------------------------- 1. ITU-R BS.1770-4 Loudness ----

    @Test
    fun `ITU-R BS1770-4 loudness meter matches standard calibration at 48kHz and 44_1kHz`() {
        val (s1, s2) = AudioDspMath.designItuKWeighting(48000.0)
        assertEquals(1.53512485958697, s1.b0, 1e-12)
        assertEquals(-2.69169618940638, s1.b1, 1e-12)
        assertEquals(1.19839281085285, s1.b2, 1e-12)
        assertEquals(-1.69065929318241, s1.a1, 1e-12)
        assertEquals(0.73248077421585, s1.a2, 1e-12)
        assertEquals(1.0, s2.b0, 1e-12)
        assertEquals(-2.0, s2.b1, 1e-12)
        assertEquals(1.0, s2.b2, 1e-12)
        assertEquals(-1.99004745483398, s2.a1, 1e-12)
        assertEquals(0.99007225036621, s2.a2, 1e-12)

        for (sr in intArrayOf(48000, 44100)) {
            val meterStereo = AudioDspMath.ItuBs1770LoudnessMeter(sampleRate = sr, channelCount = 2)
            val amp = AudioDspMath.dbToLinear(-18.0)
            val frames = sr * 3
            val frame = DoubleArray(2)
            for (i in 0 until frames) {
                val s = amp * sin(2.0 * PI * 997.0 * i / sr)
                frame[0] = s
                frame[1] = s
                meterStereo.pushFrame(frame)
            }
            val resStereo = meterStereo.finish()
            assertEquals("Stereo 997Hz -18dBFS at ${sr}Hz", -18.00, resStereo.integratedLufs, 0.10)

            val meterMonoRef = AudioDspMath.ItuBs1770LoudnessMeter(sampleRate = sr, channelCount = 1)
            val monoFrame = DoubleArray(1)
            for (i in 0 until sr * 2) {
                monoFrame[0] = sin(2.0 * PI * 997.0 * i / sr)
                meterMonoRef.pushFrame(monoFrame)
            }
            assertEquals("Mono 997Hz 0dBFS ITU-R BS.1770-5 ref at ${sr}Hz", -3.01, meterMonoRef.finish().integratedLufs, 0.10)

            val meterQuiet = AudioDspMath.ItuBs1770LoudnessMeter(sampleRate = sr, channelCount = 2)
            val ampQuiet = AudioDspMath.dbToLinear(-30.0)
            for (i in 0 until frames) {
                val s = ampQuiet * sin(2.0 * PI * 997.0 * i / sr)
                frame[0] = s
                frame[1] = s
                meterQuiet.pushFrame(frame)
            }
            val resQuiet = meterQuiet.finish()
            assertEquals("12 dB linearity at ${sr}Hz", 12.0, resStereo.integratedLufs - resQuiet.integratedLufs, 0.10)
        }
    }

    @Test
    fun `ITU-R BS1770-4 gating excludes silence blocks from integrated loudness`() {
        val sr = 48000
        val meter = AudioDspMath.ItuBs1770LoudnessMeter(sr, 1)
        val amp = AudioDspMath.dbToLinear(-14.0)
        val frame = DoubleArray(1)
        for (i in 0 until sr * 2) {
            frame[0] = amp * sin(2.0 * PI * 997.0 * i / sr)
            meter.pushFrame(frame)
        }
        frame[0] = 0.0
        for (i in 0 until sr * 4) {
            meter.pushFrame(frame)
        }
        val res = meter.finish()
        assertEquals(-17.35, res.integratedLufs, 0.05)
    }

    // ----------------------------------------- 2. 4x Oversampled True-Peak ----

    @Test
    fun `4x Kaiser-sinc polyphase TruePeakOversampler detects +3dB inter-sample peaks`() {
        val tp = AudioDspMath.TruePeakOversampler4x()
        val s = sqrt(0.5)
        var maxSamplePeak = 0.0
        var maxTruePeak = 0.0
        for (i in 0 until 256) {
            val x = when (i and 3) {
                0, 1 -> s
                else -> -s
            }
            maxSamplePeak = max(maxSamplePeak, abs(x))
            maxTruePeak = max(maxTruePeak, tp.processSamplePeak(x))
        }
        assertEquals(0.7071, maxSamplePeak, 0.001)
        assertTrue("Expected true peak > 0.98 for fs/4 pi/4 wave, got $maxTruePeak", maxTruePeak > 0.98)
        assertTrue("True peak must be bounded near 1.0, got $maxTruePeak", maxTruePeak < 1.05)
    }

    // ----------------- 3. FFT, Spectral-Flux BPM, VAD & Metrics Processor -----

    @Test
    fun `Cooley-Tukey radix-2 FFT forward-inverse roundtrip is exact and SpectralFlux detects 120 BPM`() {
        val n = 1024
        val origRe = DoubleArray(n) { i -> sin(2.0 * PI * 7 * i / n) + 0.5 * cos(2.0 * PI * 23 * i / n) }
        val re = origRe.copyOf()
        val im = DoubleArray(n)
        AudioDspMath.fftInPlace(re, im, inverse = false)
        AudioDspMath.fftInPlace(re, im, inverse = true)
        for (i in 0 until n) {
            assertEquals(origRe[i], re[i], 1e-10)
            assertEquals(0.0, im[i], 1e-10)
        }

        val sr = 44100
        val beatDet = AudioDspMath.SpectralFluxBeatDetector(sr)
        val beatPeriodSamples = sr / 2
        for (i in 0 until sr * 6) {
            val posInBeat = i % beatPeriodSamples
            val sample = if (posInBeat < 1200) {
                val env = kotlin.math.exp(-posInBeat / 220.0)
                env * (0.6 * sin(2.0 * PI * 120.0 * posInBeat / sr) + 0.4 * sin(2.0 * PI * 1800.0 * posInBeat / sr))
            } else {
                0.0
            }
            beatDet.pushMonoSample(sample)
        }
        val beatRes = beatDet.finish()
        assertTrue("Expected ~120 BPM, got ${beatRes.bpm}", abs(beatRes.bpm - 120.0) <= 3.0)
        assertTrue("Expected non-zero confidence, got ${beatRes.confidence}", beatRes.confidence > 0.2)
        assertTrue("Expected >= 8 detected onsets, got ${beatRes.onsetsMs.size}", beatRes.onsetsMs.size >= 8)
    }

    @Test
    fun `SilenceSpeechDetector and AudioMetricsAnalyzerProcessor detect speech intervals accurately`() {
        val sr = 48000
        val totalSec = 5.0
        val samples = DoubleArray((sr * totalSec).toInt() * 2)
        for (f in 0 until (sr * totalSec).toInt()) {
            val sec = f.toDouble() / sr
            val active = (sec in 1.0..2.0) || (sec in 3.0..4.2)
            val v = if (active) 0.25 * sin(2.0 * PI * 600.0 * sec) else 0.0
            samples[f * 2] = v
            samples[f * 2 + 1] = v
        }

        val analyzer = AudioMetricsAnalyzerProcessor(
            silenceThresholdDb = -38.0,
            minSilenceMs = 350L,
            paddingMs = 50L,
            waveformBuckets = 50,
            computeBeats = false,
        )
        runProcessorPcm16(analyzer, samples, sr, channels = 2)
        val report = analyzer.buildReport()
        assertEquals(sr, report.sampleRate)
        assertEquals(2, report.channelCount)
        assertEquals(50, report.waveformPeaks.size)
        assertEquals("Expected 2 speech intervals", 2, report.speechRanges.size)
        assertTrue("First speech around 1000..2000ms: ${report.speechRanges[0]}", report.speechRanges[0].startMs in 850L..1100L)
        assertTrue("Second speech around 3000..4200ms: ${report.speechRanges[1]}", report.speechRanges[1].endMs in 4100L..4350L)
    }

    // ------------------- 4. HSV Bhattacharyya Scene Cut + Flash Rejection -----

    @Test
    fun `HSV Bhattacharyya detector finds exact scene cuts and rejects single-frame flashes`() {
        fun solidFrame(argb: Int): IntArray = IntArray(64 * 36) { argb }
        val red = AudioDspMath.computeHsvHistogram(solidFrame(0xFFFF2020.toInt()))
        val green = AudioDspMath.computeHsvHistogram(solidFrame(0xFF20CC30.toInt()))
        val blue = AudioDspMath.computeHsvHistogram(solidFrame(0xFF2040FF.toInt()))
        val whiteFlash = AudioDspMath.computeHsvHistogram(solidFrame(0xFFFFFFFF.toInt()))

        assertEquals(0.0, AudioDspMath.bhattacharyyaDistance(red.first, red.first), 1e-6)
        assertTrue(AudioDspMath.bhattacharyyaDistance(red.first, green.first) > 0.85)

        val frames = listOf(
            red, red, red, red, red,
            green, green, whiteFlash, green, green,
            blue, blue, blue, blue, blue,
        )
        val timestamps = frames.indices.map { it * 500L }
        val shots = AudioDspMath.detectSceneShots(
            timestampsMs = timestamps,
            histograms = frames.map { it.first },
            meanLumas = frames.map { it.second },
            totalDurationMs = 7500L,
            threshold = 0.36,
            minShotDurationMs = 800L,
        )
        assertEquals("Flash frame must be rejected; exactly 3 shots expected", 3, shots.size)
        assertEquals(0L, shots[0].startMs)
        assertEquals(2500L, shots[1].startMs)
        assertEquals(5000L, shots[2].startMs)
        assertEquals(7500L, shots[2].endMs)
    }

    // --------------- 6. PiMuxerFactory Multi-Container & Codec Constraints ----

    @Test
    fun `PiMuxerFactory resolves all 7 containers and enforces Media3 1_11_1 MIME constraints`() {
        assertEquals(PiMuxerFactory.OutputContainer.MP4, PiMuxerFactory.resolveContainer(null, "out.mp4"))
        assertEquals(PiMuxerFactory.OutputContainer.FMP4, PiMuxerFactory.resolveContainer("fmp4", "out.mp4"))
        assertEquals(PiMuxerFactory.OutputContainer.M4A, PiMuxerFactory.resolveContainer(null, "voice.m4a"))
        assertEquals(PiMuxerFactory.OutputContainer.AAC, PiMuxerFactory.resolveContainer(null, "voice.aac"))
        assertEquals(PiMuxerFactory.OutputContainer.OGG, PiMuxerFactory.resolveContainer(null, "clip.ogg"))
        assertEquals(PiMuxerFactory.OutputContainer.WEBM, PiMuxerFactory.resolveContainer(null, "clip.webm"))
        assertEquals(PiMuxerFactory.OutputContainer.WAV, PiMuxerFactory.resolveContainer(null, "master.wav"))

        val webmDefaults = PiMuxerFactory.resolveEffectiveMimes(PiMuxerFactory.OutputContainer.WEBM, null, null)
        assertEquals(MimeTypes.VIDEO_VP9, webmDefaults.first)
        assertEquals(MimeTypes.AUDIO_OPUS, webmDefaults.second)
        var rejectedH264InWebm = false
        try {
            PiMuxerFactory.resolveEffectiveMimes(PiMuxerFactory.OutputContainer.WEBM, MimeTypes.VIDEO_H264, null)
        } catch (_: DeviceActionException) {
            rejectedH264InWebm = true
        }
        assertTrue("WebM must reject H.264 with clear error", rejectedH264InWebm)

        val oggDefaults = PiMuxerFactory.resolveEffectiveMimes(PiMuxerFactory.OutputContainer.OGG, null, null)
        assertEquals(MimeTypes.AUDIO_OPUS, oggDefaults.second)

        assertTrue(PiMuxerFactory.OutputContainer.MP4.supportsResume)
        assertFalse(PiMuxerFactory.OutputContainer.WEBM.supportsResume)
        assertFalse(PiMuxerFactory.OutputContainer.WAV.supportsResume)
        assertTrue(PiMuxerFactory.OutputContainer.WAV.isAudioOnly)
        assertTrue(PiMuxerFactory.OutputContainer.OGG.isAudioOnly)
    }

    // ---------- 7. Batch Contact Sheet ---------------------------------------

    @Test
    fun `MediaAnalyzerEngine batch contact sheet layout, sampling, and badge formatting are deterministic`() {
        assertEquals(1, MediaAnalyzerEngine.computeBatchGridColumns(sourceCount = 1))
        assertEquals(4, MediaAnalyzerEngine.computeBatchGridColumns(sourceCount = 4))
        assertEquals(3, MediaAnalyzerEngine.computeBatchGridColumns(sourceCount = 9))
        assertEquals(4, MediaAnalyzerEngine.computeBatchGridColumns(sourceCount = 16))
        assertEquals(5, MediaAnalyzerEngine.computeBatchGridColumns(sourceCount = 24))
        assertEquals(8, MediaAnalyzerEngine.computeBatchGridColumns(sourceCount = 50))
        assertEquals(3, MediaAnalyzerEngine.computeBatchGridColumns(sourceCount = 12, framesPerSource = 3))
        assertEquals(6, MediaAnalyzerEngine.computeBatchGridColumns(sourceCount = 12, framesPerSource = 3, explicitColumns = 6))

        assertEquals(listOf(2500L), MediaAnalyzerEngine.computeBatchSampleTimestamps(durationMs = 10_000L, framesPerSource = 1))
        assertEquals(listOf(1666L, 5000L, 8333L), MediaAnalyzerEngine.computeBatchSampleTimestamps(durationMs = 10_000L, framesPerSource = 3))
        assertEquals(listOf(0L), MediaAnalyzerEngine.computeBatchSampleTimestamps(durationMs = 0L, framesPerSource = 1))

        assertEquals("#01 0:12", MediaAnalyzerEngine.formatBatchBadgeLabel(index = 1, durationOrTimeMs = 12_300L, isVideo = true))
        assertEquals("#12 1:05", MediaAnalyzerEngine.formatBatchBadgeLabel(index = 12, durationOrTimeMs = 65_000L, isVideo = true))
        assertEquals("#03", MediaAnalyzerEngine.formatBatchBadgeLabel(index = 3, durationOrTimeMs = 0L, isVideo = false))

        assertTrue(MediaAnalyzerEngine.isLikelyImageSource("/sdcard/DCIM/IMG_001.jpg", null))
        assertTrue(MediaAnalyzerEngine.isLikelyImageSource("content://media/external/images/media/42", "image/jpeg"))
        assertFalse(MediaAnalyzerEngine.isLikelyImageSource("/sdcard/DCIM/VID_001.mp4", null))
        assertFalse(MediaAnalyzerEngine.isLikelyImageSource("content://media/external/video/media/42", "video/mp4"))
    }

    @Test
    fun `MediaAnalyzerEngine validateClipRange rejects inverted ranges and allows valid ranges`() {
        MediaAnalyzerEngine.validateClipRange(-1L, -1L)
        MediaAnalyzerEngine.validateClipRange(0L, 5000L)
        MediaAnalyzerEngine.validateClipRange(2000L, -1L)
        for ((s, e) in listOf(5000L to 5000L, 6000L to 2000L)) {
            var threw = false
            try {
                MediaAnalyzerEngine.validateClipRange(s, e)
            } catch (ex: DeviceActionException) {
                threw = ex.denial.code == DeviceDenial.BAD_REQUEST
            }
            assertTrue("Expected BAD_REQUEST for startMs=$s endMs=$e", threw)
        }
    }
}
