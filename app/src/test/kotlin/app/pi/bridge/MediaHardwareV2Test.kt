package app.pi.bridge

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import app.pi.bridge.media.AudioDspMath
import app.pi.bridge.media.AudioMetricsAnalyzerProcessor
import app.pi.bridge.media.MediaAnalyzerEngine
import app.pi.bridge.media.MediaExecutionScheduler
import app.pi.bridge.media.TargetTimestampMatcher
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import java.io.FileNotFoundException
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin

/**
 * Pure-JVM verification suite for Media Architecture v4 hardware acceleration,
 * concurrency scheduler, DSP fast paths, and MediaStore metadata helpers.
 */
@OptIn(UnstableApi::class)
class MediaHardwareV2Test {

    @Test
    fun `TruePeakOversampler4x processSamplePeakGated is bit-exact against full 48-tap evaluation`() {
        val full = AudioDspMath.TruePeakOversampler4x()
        val gated = AudioDspMath.TruePeakOversampler4x()
        val rng = Random(42L)
        var maxFull = 0.0
        var maxGated = 0.0

        // Mix quiet passages, random noise, sudden full-scale bursts, and classic Fs/4 inter-sample peak (+3dB).
        val n = 48_000
        for (i in 0 until n) {
            val sample = when {
                i in 5_000..5_200 -> sin(2.0 * PI * i / 4.0 + PI / 4.0) * 0.98
                i in 15_000..15_080 -> if (i % 2 == 0) 0.99 else -0.99
                i in 30_000..30_400 -> (rng.nextDouble() * 2.0 - 1.0) * 0.95
                else -> (rng.nextDouble() * 2.0 - 1.0) * 0.15
            }
            val pFull = full.processSamplePeak(sample)
            if (pFull > maxFull) maxFull = pFull
            val pGated = gated.processSamplePeakGated(sample, maxGated)
            if (pGated > maxGated) maxGated = pGated
        }
        assertTrue("Expected inter-sample peak > 1.0, got $maxFull", maxFull > 1.0)
        assertEquals("Gated True-Peak must be bit-identical to full 48-tap FIR", maxFull, maxGated, 1e-12)
    }

    @Test
    fun `O(N) monotonic deque slidingWindowMax matches naive brute force across random and edge inputs`() {
        fun naive(values: DoubleArray, start: Int, endExclusive: Int, radius: Int): DoubleArray {
            val len = (endExclusive - start).coerceAtLeast(0)
            val out = DoubleArray(len)
            for (i in start until endExclusive) {
                var best = Double.NEGATIVE_INFINITY
                val lo = maxOf(start, i - radius)
                val hi = minOf(endExclusive - 1, i + radius)
                for (j in lo..hi) {
                    if (values[j] > best) best = values[j]
                }
                out[i - start] = best
            }
            return out
        }

        val rng = Random(1337L)
        val arr = DoubleArray(500) { rng.nextDouble() * 100.0 - 50.0 }
        val arrList = arr.toList()
        for (radius in intArrayOf(0, 1, 5, 37, 75, 1000)) {
            val expected = naive(arr, 17, 412, radius)
            val actual = AudioDspMath.slidingWindowMax(arrList, 17, 412, radius)
            assertEquals(expected.size, actual.size)
            for (i in expected.indices) {
                assertEquals("Mismatch at radius=$radius idx=$i", expected[i], actual[i], 0.0)
            }
        }
        assertEquals(0, AudioDspMath.slidingWindowMax(emptyList(), 0, 0, 5).size)
    }

    @Test
    fun `AudioMetricsAnalyzerProcessor sinkOnly mode matches standard mode with zero output allocation`() {
        val sr = 48_000
        val channels = 2
        val totalFrames = sr * 2
        val pcm = DoubleArray(totalFrames * channels)
        val amp = AudioDspMath.dbToLinear(-16.0)
        for (i in 0 until totalFrames) {
            val s = amp * sin(2.0 * PI * 997.0 * i / sr)
            pcm[i * 2] = s
            pcm[i * 2 + 1] = s
        }

        fun run(sinkOnly: Boolean): Pair<AudioMetricsAnalyzerProcessor, Int> {
            val proc = AudioMetricsAnalyzerProcessor(computeBeats = true, sinkOnly = sinkOnly)
            val fmt = AudioProcessor.AudioFormat(sr, channels, C.ENCODING_PCM_16BIT)
            proc.configure(fmt)
            proc.flush(AudioProcessor.StreamMetadata.DEFAULT)
            var outBytes = 0
            var pos = 0
            while (pos < totalFrames) {
                val n = minOf(1024, totalFrames - pos)
                val buf = ByteBuffer.allocate(n * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until n * channels) {
                    val v = (pcm[pos * channels + i].coerceIn(-1.0, 0.99996948) * 32767.0).toInt().toShort()
                    buf.putShort(v)
                }
                buf.flip()
                proc.queueInput(buf)
                while (true) {
                    val out = proc.output
                    if (!out.hasRemaining()) break
                    outBytes += out.remaining()
                    out.position(out.limit())
                }
                pos += n
            }
            proc.queueEndOfStream()
            while (true) {
                val out = proc.output
                if (!out.hasRemaining()) break
                outBytes += out.remaining()
                out.position(out.limit())
            }
            return proc to outBytes
        }

        val (stdProc, stdBytes) = run(sinkOnly = false)
        val (sinkProc, sinkBytes) = run(sinkOnly = true)
        assertTrue("Standard processor should pass audio bytes downstream", stdBytes > 0)
        assertEquals("sinkOnly processor should skip output buffer allocation/copy", 0, sinkBytes)

        val stdReport = stdProc.buildReport()
        val sinkReport = sinkProc.buildReport()
        assertEquals(stdReport.integratedLufs, sinkReport.integratedLufs, 1e-6)
        assertEquals(stdReport.truePeakDbtp, sinkReport.truePeakDbtp, 1e-6)
        assertEquals(stdReport.samplePeakDbfs, sinkReport.samplePeakDbfs, 1e-6)
        assertEquals(stdReport.durationMs, sinkReport.durationMs)
    }

    @Test
    fun `TargetTimestampMatcher accepts discrete targets and optional scene interval union accurately`() {
        val discrete = TargetTimestampMatcher(
            sortedTargetsUs = longArrayOf(1_000_000L, 3_000_000L, 5_000_000L),
            minIntervalUs = 0L,
            toleranceUs = 15_000L,
        )
        assertFalse(discrete.shouldKeep(0L))
        assertFalse(discrete.shouldKeep(500_000L))
        assertTrue(discrete.shouldKeep(990_000L)) // within 15ms tolerance of 1_000_000L
        assertFalse(discrete.shouldKeep(1_020_000L))
        assertFalse(discrete.shouldKeep(2_500_000L))
        assertTrue(discrete.shouldKeep(3_000_000L))
        assertTrue(discrete.shouldKeep(5_050_000L))
        assertFalse(discrete.shouldKeep(6_000_000L))

        val unified = TargetTimestampMatcher(
            sortedTargetsUs = longArrayOf(250_000L, 1_250_000L),
            minIntervalUs = 500_000L,
            toleranceUs = 15_000L,
        )
        assertTrue(unified.shouldKeep(0L)) // first interval frame
        assertFalse(unified.shouldKeep(100_000L))
        assertTrue(unified.shouldKeep(250_000L)) // strip target
        assertFalse(unified.shouldKeep(400_000L))
        assertTrue(unified.shouldKeep(500_000L)) // interval hit
        assertTrue(unified.shouldKeep(1_000_000L)) // interval hit
        assertTrue(unified.shouldKeep(1_250_000L)) // strip target
    }

    @Test
    fun `MediaAnalyzerEngine isSparseGop detects long-GOP screen recordings`() {
        // Dense camera video: 12 distinct keyframes for 12 requested buckets -> not sparse
        assertFalse(MediaAnalyzerEngine.isSparseGop(uniqueSyncCount = 12, totalRequested = 12))
        // 9 of 12 distinct keyframes (75%) -> acceptable coverage
        assertFalse(MediaAnalyzerEngine.isSparseGop(uniqueSyncCount = 9, totalRequested = 12))
        // Screen recording collapsing 12 buckets onto only 2 keyframes -> sparse GOP!
        assertTrue(MediaAnalyzerEngine.isSparseGop(uniqueSyncCount = 2, totalRequested = 12))
        // 8 of 12 distinct keyframes (< 75%) -> sparse GOP
        assertTrue(MediaAnalyzerEngine.isSparseGop(uniqueSyncCount = 8, totalRequested = 12))
        // Single bucket request is never sparse
        assertFalse(MediaAnalyzerEngine.isSparseGop(uniqueSyncCount = 1, totalRequested = 1))
    }

    @Test
    fun `MediaExecutionScheduler coalesce deduplicates parallel identical work and LRU evicts cleanly`() {
        val executions = AtomicInteger(0)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(6)
        try {
            val futures = (0 until 6).map {
                pool.submit(
                    Callable {
                        MediaExecutionScheduler.coalesce("test:dedup:key") {
                            executions.incrementAndGet()
                            started.countDown()
                            release.await(5, TimeUnit.SECONDS)
                            "shared-result"
                        }
                    },
                )
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            Thread.sleep(60)
            release.countDown()
            for (f in futures) {
                assertEquals("shared-result", f.get(5, TimeUnit.SECONDS))
            }
            assertEquals("Concurrent identical keys must execute compute() only once", 1, executions.get())
        } finally {
            pool.shutdownNow()
        }

        val lru = MediaExecutionScheduler.BoundedLru<String, Int>(2)
        lru.put("a", 1)
        lru.put("b", 2)
        assertEquals(1, lru.get("a")) // refresh 'a' so 'b' becomes eldest
        lru.put("c", 3)
        assertEquals(1, lru.get("a"))
        assertNull(lru.get("b"))
        assertEquals(3, lru.get("c"))
        lru.clear()
        assertEquals(0, lru.size())

        // Verify cache storage & PiMemoryTrimmer clearCaches contract
        MediaExecutionScheduler.putCachedAlbums("k1", JSONObject().put("albums", 1))
        MediaExecutionScheduler.putCachedInspect("fp1", JSONObject().put("kind", "video"))
        MediaExecutionScheduler.clearCaches(aggressive = false)
        assertNull(MediaExecutionScheduler.getCachedAlbums("k1"))
        assertNotNull(MediaExecutionScheduler.getCachedInspect("fp1"))
        MediaExecutionScheduler.clearCaches(aggressive = true)
        assertNull(MediaExecutionScheduler.getCachedInspect("fp1"))

        // Verify MIME hardware blacklist normalization
        assertFalse(MediaExecutionScheduler.isHwFrameExtractorMimeBlacklisted("video/x-test-custom"))
        MediaExecutionScheduler.markHwFrameExtractorMimeUnsupported("VIDEO/X-TEST-CUSTOM")
        assertTrue(MediaExecutionScheduler.isHwFrameExtractorMimeBlacklisted("video/x-test-custom"))
    }

    @Test
    fun `MediaExecutionScheduler withFrameExtractorLock enforces strict mutual exclusion`() {
        val active = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (0 until 8).map {
                pool.submit {
                    MediaExecutionScheduler.withFrameExtractorLock {
                        val cur = active.incrementAndGet()
                        maxConcurrent.updateAndGet { prev -> max(prev, cur) }
                        Thread.sleep(15)
                        active.decrementAndGet()
                    }
                }
            }
            for (f in futures) f.get(5, TimeUnit.SECONDS)
            assertEquals(1, maxConcurrent.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `MediaLibraryEngine display dimensions and ISO-6709 GPS parsing cover all edge cases`() {
        assertEquals(1920 to 1080, MediaLibraryEngine.computeDisplayDimensions(1920, 1080, 0))
        assertEquals(1080 to 1920, MediaLibraryEngine.computeDisplayDimensions(1920, 1080, 90))
        assertEquals(1920 to 1080, MediaLibraryEngine.computeDisplayDimensions(1920, 1080, 180))
        assertEquals(1080 to 1920, MediaLibraryEngine.computeDisplayDimensions(1920, 1080, 270))
        assertEquals(1080 to 1920, MediaLibraryEngine.computeDisplayDimensions(1920, 1080, -90))

        val tokyo = MediaLibraryEngine.parseIso6709Location("+35.6762+139.6503/")
        assertNotNull(tokyo)
        assertEquals(35.6762, tokyo!!.first, 1e-6)
        assertEquals(139.6503, tokyo.second, 1e-6)

        val shanghaiAlt = MediaLibraryEngine.parseIso6709Location("+31.2304+121.4737+015.0/")
        assertNotNull(shanghaiAlt)
        assertEquals(31.2304, shanghaiAlt!!.first, 1e-6)
        assertEquals(121.4737, shanghaiAlt.second, 1e-6)

        val rio = MediaLibraryEngine.parseIso6709Location("-22.9068-043.1729/")
        assertNotNull(rio)
        assertEquals(-22.9068, rio!!.first, 1e-6)
        assertEquals(-43.1729, rio.second, 1e-6)

        assertNull(MediaLibraryEngine.parseIso6709Location("+0.0000+0.0000/"))
        assertNull(MediaLibraryEngine.parseIso6709Location("invalid"))
        assertNull(MediaLibraryEngine.parseIso6709Location(null))
    }

    @Test
    fun `FrameExtractor MIME blacklist rejects container MIMEs and transient timeout errors`() {
        for (containerMime in listOf("video/mp4", "video/x-matroska", "video/quicktime", "video/webm", "application/mp4", "")) {
            assertTrue("Expected container MIME: $containerMime", MediaExecutionScheduler.isContainerVideoMime(containerMime))
            MediaExecutionScheduler.markHwFrameExtractorMimeUnsupported(containerMime)
            assertFalse(
                "Container MIME $containerMime must never poison hardware blacklist",
                MediaExecutionScheduler.isHwFrameExtractorMimeBlacklisted(containerMime),
            )
        }
        assertFalse(MediaExecutionScheduler.isContainerVideoMime("video/av01"))
        assertFalse(MediaExecutionScheduler.isContainerVideoMime("video/hevc"))

        assertFalse(MediaExecutionScheduler.isBlacklistableDecodeError(TimeoutException("frame timeout")))
        assertFalse(MediaExecutionScheduler.isBlacklistableDecodeError(ExecutionException(TimeoutException("wrapped"))))
        assertFalse(MediaExecutionScheduler.isBlacklistableDecodeError(InterruptedException()))
        assertFalse(MediaExecutionScheduler.isBlacklistableDecodeError(CancellationException()))
        assertFalse(MediaExecutionScheduler.isBlacklistableDecodeError(SecurityException("denied")))
        assertFalse(MediaExecutionScheduler.isBlacklistableDecodeError(FileNotFoundException("missing")))
        assertTrue(MediaExecutionScheduler.isBlacklistableDecodeError(IllegalStateException("MediaCodec configure failed")))
        assertTrue(MediaExecutionScheduler.isBlacklistableDecodeError(RuntimeException("EGL error")))
    }

    @Test
    fun `computeEffectiveVideoDecoderCapacity excludes secure DRM and software decoders`() {
        val probes = listOf(
            // Real SoC hardware decoders (16 instances)
            MediaExecutionScheduler.DecoderInstanceProbe("c2.qti.avc.decoder", "video/avc", false, true, false, 16),
            MediaExecutionScheduler.DecoderInstanceProbe("c2.qti.hevc.decoder", "video/hevc", false, true, false, 16),
            // DRM .secure decoders commonly report only 2 instances — must be ignored!
            MediaExecutionScheduler.DecoderInstanceProbe("c2.qti.avc.decoder.secure", "video/avc", false, true, true, 2),
            MediaExecutionScheduler.DecoderInstanceProbe("c2.qti.hevc.decoder.secure", "video/hevc", false, true, false, 2),
            // Low-instance auxiliary HW decoder must not hide the primary 16-instance decoder
            MediaExecutionScheduler.DecoderInstanceProbe("c2.qti.avc.decoder.low_latency", "video/avc", false, true, false, 4),
            // Encoders and software decoders must be ignored
            MediaExecutionScheduler.DecoderInstanceProbe("c2.qti.avc.encoder", "video/avc", true, true, false, 2),
            MediaExecutionScheduler.DecoderInstanceProbe("c2.android.avc.decoder", "video/avc", false, false, false, 32),
        )
        assertEquals(16, MediaExecutionScheduler.computeEffectiveVideoDecoderCapacity(probes))

        val tightDevice = listOf(
            MediaExecutionScheduler.DecoderInstanceProbe("omx.mtk.video.decoder.avc", "video/avc", false, true, false, 4),
            MediaExecutionScheduler.DecoderInstanceProbe("omx.mtk.video.decoder.hevc", "video/hevc", false, true, false, 3),
        )
        assertEquals(3, MediaExecutionScheduler.computeEffectiveVideoDecoderCapacity(tightDevice))
        assertEquals(0, MediaExecutionScheduler.computeEffectiveVideoDecoderCapacity(emptyList()))
    }

    @Test
    fun `MediaAnalyzerEngine duration guard, matcher exhaustion, and gallery cache invalidation work cleanly`() {
        assertFalse(MediaAnalyzerEngine.shouldUseSinglePassForVideoDuration(0L))
        assertTrue(MediaAnalyzerEngine.shouldUseSinglePassForVideoDuration(1L))
        assertTrue(MediaAnalyzerEngine.shouldUseSinglePassForVideoDuration(MediaAnalyzerEngine.UNIFIED_SINGLE_PASS_MAX_DURATION_MS))
        assertFalse(MediaAnalyzerEngine.shouldUseSinglePassForVideoDuration(MediaAnalyzerEngine.UNIFIED_SINGLE_PASS_MAX_DURATION_MS + 1L))
        assertFalse(MediaAnalyzerEngine.shouldUseSinglePassForVideoDuration(1_800_000L))

        val matcher = TargetTimestampMatcher(longArrayOf(1_000_000L, 2_000_000L))
        assertFalse(matcher.isExhausted())
        assertTrue(matcher.shouldKeep(1_000_000L))
        assertFalse(matcher.isExhausted())
        assertTrue(matcher.shouldKeep(2_000_000L))
        assertTrue(matcher.isExhausted())

        MediaExecutionScheduler.putCachedAlbums("k_inv", JSONObject().put("albums", 2))
        MediaExecutionScheduler.putCachedStats("s_inv", JSONObject().put("totalCount", 10))
        MediaExecutionScheduler.putCachedInspect("fp_inv", JSONObject().put("kind", "video"))
        MediaExecutionScheduler.invalidateGalleryCaches()
        assertNull(MediaExecutionScheduler.getCachedAlbums("k_inv"))
        assertNull(MediaExecutionScheduler.getCachedStats("s_inv"))
        assertNotNull(MediaExecutionScheduler.getCachedInspect("fp_inv"))
        MediaExecutionScheduler.clearCaches(aggressive = true)
    }
}
