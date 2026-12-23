package app.pi.bridge.media

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.FileOutputStreamSeekableMuxerOutput
import androidx.media3.muxer.WavMuxer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Official Media3 `BaseAudioProcessor` analyzers & lossless WAV sink powered by
 * [AudioDspMath]:
 *  - [AudioMetricsAnalyzerProcessor]: BS.1770-5 LUFS, LRA, 4x True-Peak, VAD silence/speech, waveform, FFT BPM/beats
 *  - [WavSinkAudioProcessor]: streams mixed PCM directly into official `androidx.media3.muxer.WavMuxer`
 */
@OptIn(UnstableApi::class)
abstract class BasePcmAudioProcessor : BaseAudioProcessor() {

    protected var sampleRateHz: Int = 48_000
    protected var channels: Int = 2
    protected var isFloatPcm: Boolean = false
    protected var processedFrames: Long = 0L

    private var pendingSampleRateHz: Int = 48_000
    private var pendingChannels: Int = 2
    private var pendingIsFloatPcm: Boolean = false
    private var hasPendingFormat: Boolean = false
    private var configuredOnce: Boolean = false

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        pendingSampleRateHz = inputAudioFormat.sampleRate.coerceAtLeast(8_000)
        pendingChannels = inputAudioFormat.channelCount.coerceAtLeast(1)
        pendingIsFloatPcm = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        hasPendingFormat = true
        return inputAudioFormat
    }

    protected open fun onPcmConfigured(sampleRate: Int, channelCount: Int) = Unit

    override fun onFlush(streamMetadata: StreamMetadata) {
        if (hasPendingFormat) {
            val changed = !configuredOnce ||
                sampleRateHz != pendingSampleRateHz ||
                channels != pendingChannels ||
                isFloatPcm != pendingIsFloatPcm
            sampleRateHz = pendingSampleRateHz
            channels = pendingChannels
            isFloatPcm = pendingIsFloatPcm
            hasPendingFormat = false
            configuredOnce = true
            if (changed) {
                onPcmConfigured(sampleRateHz, channels)
            }
        }
        val offsetUs = streamMetadata.positionOffsetUs
        if (offsetUs != C.TIME_UNSET && offsetUs >= 0L) {
            processedFrames = (offsetUs * sampleRateHz.toLong()) / 1_000_000L
        }
        onPcmFlush()
    }

    protected open fun onPcmFlush() = Unit

    override fun onReset() {
        processedFrames = 0L
        hasPendingFormat = false
        configuredOnce = false
        onPcmReset()
    }

    protected open fun onPcmReset() = Unit

    protected fun readNormalizedSample(buf: ByteBuffer): Double =
        if (isFloatPcm) {
            val f = buf.float.toDouble()
            if (f.isNaN() || f.isInfinite()) 0.0 else f.coerceIn(-16.0, 16.0)
        } else {
            buf.short.toDouble() / 32768.0
        }

    protected fun writeNormalizedSample(buf: ByteBuffer, sample: Double) {
        val safe = if (sample.isNaN() || sample.isInfinite()) 0.0 else sample
        if (isFloatPcm) {
            buf.putFloat(safe.toFloat().coerceIn(-16.0f, 16.0f))
        } else {
            val scaled = (safe * 32767.0).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            buf.putShort(scaled.toShort())
        }
    }

    protected fun bytesPerSample(): Int = if (isFloatPcm) 4 else 2
}

// ------------------------------------------------ Audio Metrics Analyzer ----

data class AudioAnalysisReport(
    val sampleRate: Int,
    val channelCount: Int,
    val durationMs: Long,
    val integratedLufs: Double,
    val maxMomentaryLufs: Double,
    val maxShortTermLufs: Double,
    val loudnessRangeLu: Double,
    val truePeakDbtp: Double,
    val samplePeakDbfs: Double,
    val rmsDbfs: Double,
    val bpm: Double,
    val bpmConfidence: Double,
    val beatsMs: List<Long>,
    val onsetsMs: List<Long>,
    val silenceRanges: List<AudioDspMath.TimeIntervalMs>,
    val speechRanges: List<AudioDspMath.TimeIntervalMs>,
    val waveformPeaks: List<Float>,
    val activeRanges: List<AudioDspMath.TimeIntervalMs> = speechRanges,
    val speechRatio: Double = 0.0,
    val isLikelyMusic: Boolean = false,
    val hasSpeechOverMusic: Boolean = false,
    val timelineCurve: List<DoubleArray> = emptyList(),
    val audioAnomalies: List<JSONObject> = emptyList(),
) {
    fun toJson(
        summary: Boolean = false,
        maxBeats: Int? = null,
        maxOnsets: Int? = null,
        includeBeats: Boolean = !summary,
        includeOnsets: Boolean = !summary,
        includeWaveform: Boolean = !summary,
        includeTimeline: Boolean = false,
        maxTimelinePoints: Int? = null,
    ): JSONObject = JSONObject().apply {
        put("sampleRate", sampleRate)
        put("channelCount", channelCount)
        put("durationMs", durationMs)
        put("integratedLufs", round2(integratedLufs))
        put("maxMomentaryLufs", round2(maxMomentaryLufs))
        put("maxShortTermLufs", round2(maxShortTermLufs))
        put("loudnessRangeLu", round2(loudnessRangeLu))
        put("truePeakDbtp", round2(truePeakDbtp))
        put("samplePeakDbfs", round2(samplePeakDbfs))
        put("rmsDbfs", round2(rmsDbfs))
        put("bpm", bpm)
        put("bpmConfidence", bpmConfidence)
        put("beatCount", beatsMs.size)
        put("onsetCount", onsetsMs.size)
        put("speechRatio", speechRatio)
        put("isLikelyMusic", isLikelyMusic)
        put("hasSpeechOverMusic", hasSpeechOverMusic)

        if (summary) {
            put("summary", true)
            if (beatsMs.isNotEmpty()) {
                put("firstBeatsMs", JSONArray().apply { beatsMs.take(16).forEach { put(it) } })
            }
        }
        if (includeBeats) {
            val cappedBeats = maxBeats?.coerceAtLeast(0)?.let { beatsMs.take(it) } ?: beatsMs
            put("beatsMs", JSONArray().apply { cappedBeats.forEach { put(it) } })
            if (cappedBeats.size < beatsMs.size) put("beatsTruncated", true)
        }
        if (includeOnsets) {
            val cappedOnsets = maxOnsets?.coerceAtLeast(0)?.let { onsetsMs.take(it) } ?: onsetsMs
            put("onsetsMs", JSONArray().apply { cappedOnsets.forEach { put(it) } })
            if (cappedOnsets.size < onsetsMs.size) put("onsetsTruncated", true)
        }

        val maxRangeEntries = if (summary) 40 else Int.MAX_VALUE
        put(
            "silenceRanges",
            JSONArray().apply {
                silenceRanges.take(maxRangeEntries).forEach { r ->
                    put(JSONObject().put("startMs", r.startMs).put("endMs", r.endMs).put("durationMs", r.durationMs))
                }
            },
        )
        put(
            "speechRanges",
            JSONArray().apply {
                speechRanges.take(maxRangeEntries).forEach { r ->
                    put(JSONObject().put("startMs", r.startMs).put("endMs", r.endMs).put("durationMs", r.durationMs))
                }
            },
        )
        if (activeRanges != speechRanges) {
            put(
                "activeRanges",
                JSONArray().apply {
                    activeRanges.take(maxRangeEntries).forEach { r ->
                        put(JSONObject().put("startMs", r.startMs).put("endMs", r.endMs).put("durationMs", r.durationMs))
                    }
                },
            )
        }
        if (includeWaveform) {
            put("waveform", JSONArray().apply { waveformPeaks.forEach { put(it.toDouble()) } })
        }
        if (includeTimeline && timelineCurve.isNotEmpty()) {
            val defaultLimit = if (summary) 120 else 240
            val pointCap = (maxTimelinePoints ?: defaultLimit).coerceIn(16, 1000)
            val sampled = downsampleTimelineCurve(timelineCurve, pointCap)
            val stepMs = if (sampled.size >= 2) {
                ((sampled[1][0] - sampled[0][0]).toLong()).coerceAtLeast(100L)
            } else {
                100L
            }
            put("curveColumns", JSONArray(listOf("tMs", "shortTermLufs", "peakDbfs", "clippingPct", "dcOffset")))
            put("timelineTotalPoints", timelineCurve.size)
            put("timelineStepMs", stepMs)
            put("timelineDownsampled", sampled.size < timelineCurve.size)
            val curveArr = JSONArray()
            for (row in sampled) {
                val r = JSONArray()
                r.put(row[0].toLong())
                r.put(round2(row[1]))
                r.put(round2(row[2]))
                r.put(round2(row[3]))
                r.put((row[4] * 10000.0).roundToInt() / 10000.0)
                curveArr.put(r)
            }
            put("curve", curveArr)
            val anomArr = JSONArray()
            for (a in audioAnomalies) anomArr.put(a)
            put("anomalies", anomArr)
        }
    }

    private fun downsampleTimelineCurve(rows: List<DoubleArray>, maxPoints: Int): List<DoubleArray> {
        if (rows.size <= maxPoints) return rows
        val out = ArrayList<DoubleArray>(maxPoints)
        val n = rows.size
        for (b in 0 until maxPoints) {
            val start = (b * n) / maxPoints
            val end = (((b + 1) * n) / maxPoints).coerceAtLeast(start + 1).coerceAtMost(n)
            val count = (end - start).toDouble()
            val tMs = rows[start][0]
            var lufsSum = 0.0
            var peakMax = AudioDspMath.MIN_DB
            var clipMax = 0.0
            var dcMaxAbs = 0.0
            for (i in start until end) {
                val r = rows[i]
                lufsSum += r[1]
                if (r[2] > peakMax) peakMax = r[2]
                if (r[3] > clipMax) clipMax = r[3]
                if (abs(r[4]) > abs(dcMaxAbs)) dcMaxAbs = r[4]
            }
            out.add(doubleArrayOf(tMs, lufsSum / count, peakMax, clipMax, dcMaxAbs))
        }
        return out
    }

    private fun round2(v: Double): Double =
        if (v.isNaN() || v.isInfinite()) AudioDspMath.MIN_DB else (v * 100.0).roundToInt() / 100.0
}

/**
 * Pass-through Media3 [BaseAudioProcessor] that computes BS.1770-5 LUFS, LRA, 4x True-Peak,
 * silence/speech intervals, peak waveform, and FFT Spectral Flux BPM/beats in one streaming pass.
 */
@OptIn(UnstableApi::class)
class AudioMetricsAnalyzerProcessor(
    private val silenceThresholdDb: Double = -38.0,
    private val minSilenceMs: Long = 350L,
    private val paddingMs: Long = 60L,
    private val waveformBuckets: Int = 96,
    private val computeBeats: Boolean = true,
    private val speechDetectionMode: String = "auto",
    private val sinkOnly: Boolean = false,
) : BasePcmAudioProcessor() {

    private var loudnessMeter: AudioDspMath.ItuBs1770LoudnessMeter? = null
    private var truePeaks: Array<AudioDspMath.TruePeakOversampler4x> = emptyArray()
    private var silenceDetector: AudioDspMath.SilenceSpeechDetector? = null
    private var beatDetector: AudioDspMath.SpectralFluxBeatDetector? = null
    private var frameScratch = DoubleArray(2)
    private var shortChunk = ShortArray(4096)
    private var floatChunk = FloatArray(4096)

    private var totalFrames = 0L
    private var maxSamplePeak = 0.0
    private var maxTruePeak = 0.0
    private var totalSumSq = 0.0
    private var totalSamples = 0L
    private var hopSizeFrames = 4800
    private var curHopFrames = 0
    private var curHopPeak = 0.0
    private var curHopClipped = 0
    private var curHopSamples = 0
    private var curHopSumSq = 0.0
    private var curHopDcSum = 0.0
    private val hopTimelineRows = ArrayList<DoubleArray>(256)

    override fun onPcmConfigured(sampleRate: Int, channelCount: Int) {
        if (totalFrames > 0L && loudnessMeter != null && loudnessMeter?.sampleRate == sampleRate && loudnessMeter?.channelCount == channelCount) {
            return
        }
        loudnessMeter = AudioDspMath.ItuBs1770LoudnessMeter(sampleRate, channelCount)
        truePeaks = Array(channelCount) { AudioDspMath.TruePeakOversampler4x() }
        silenceDetector = AudioDspMath.SilenceSpeechDetector(
            sampleRate = sampleRate,
            thresholdDb = silenceThresholdDb,
            minSilenceMs = minSilenceMs,
            paddingMs = paddingMs,
            waveformBuckets = waveformBuckets,
            speechDetectionMode = speechDetectionMode,
        )
        beatDetector = if (computeBeats) AudioDspMath.SpectralFluxBeatDetector(sampleRate) else null
        frameScratch = DoubleArray(channelCount)
        hopSizeFrames = (sampleRate / 10).coerceAtLeast(1)
        curHopFrames = 0
        curHopPeak = 0.0
        curHopClipped = 0
        curHopSamples = 0
        curHopSumSq = 0.0
        curHopDcSum = 0.0
        hopTimelineRows.clear()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val chCount = channels
        val bps = bytesPerSample()
        val frameBytes = chCount * bps
        val frames = remaining / frameBytes
        if (frames <= 0) return
        val consumeBytes = frames * frameBytes

        // In sinkOnly mode (ExperimentalAnalyzerModeFactory DroppingEncoder), consume the input
        // buffer directly without allocating or copying output samples. In passthrough mode,
        // bulk-copy raw bytes via native ByteBuffer.put() instead of per-sample Double->Short math.
        val startPos = inputBuffer.position()
        if (!sinkOnly) {
            val out = replaceOutputBuffer(consumeBytes)
            val slice = inputBuffer.duplicate()
            slice.limit(startPos + consumeBytes)
            out.put(slice)
            out.flip()
        }

        val lMeter = loudnessMeter
        val sDet = silenceDetector
        val bDet = beatDetector
        val invCh = 1.0 / chCount.toDouble()
        val sampleCount = frames * chCount
        val scratch = frameScratch
        val tpArray = truePeaks

        if (isFloatPcm) {
            val fb = inputBuffer.asFloatBuffer()
            var offset = 0
            while (offset < sampleCount) {
                val maxFramesChunk = (floatChunk.size / chCount).coerceAtLeast(1)
                val chunkFrames = minOf(maxFramesChunk, (sampleCount - offset) / chCount)
                val chunkSamples = chunkFrames * chCount
                fb.get(floatChunk, 0, chunkSamples)
                var idx = 0
                for (f in 0 until chunkFrames) {
                    var monoSum = 0.0
                    for (ch in 0 until chCount) {
                        val raw = floatChunk[idx++].toDouble()
                        val s = if (raw.isNaN() || raw.isInfinite()) 0.0 else raw.coerceIn(-16.0, 16.0)
                        scratch[ch] = s
                        val a = abs(s)
                        if (a > maxSamplePeak) maxSamplePeak = a
                        val tp = tpArray[ch].processSamplePeakGated(s, maxTruePeak)
                        if (tp > maxTruePeak) maxTruePeak = tp
                        val sq = s * s
                        totalSumSq += sq
                        totalSamples++
                        curHopSumSq += sq
                        curHopDcSum += s
                        if (a > curHopPeak) curHopPeak = a
                        if (a >= 0.999) curHopClipped++
                        curHopSamples++
                        monoSum += s
                    }
                    val mono = monoSum * invCh
                    lMeter?.pushFrame(scratch)
                    sDet?.pushMonoSample(mono)
                    bDet?.pushMonoSample(mono)
                    totalFrames++
                    curHopFrames++
                    if (curHopFrames >= hopSizeFrames) {
                        flushTimelineHop()
                    }
                }
                offset += chunkSamples
            }
        } else {
            val sb = inputBuffer.asShortBuffer()
            var offset = 0
            val inv32768 = 1.0 / 32768.0
            while (offset < sampleCount) {
                val maxFramesChunk = (shortChunk.size / chCount).coerceAtLeast(1)
                val chunkFrames = minOf(maxFramesChunk, (sampleCount - offset) / chCount)
                val chunkSamples = chunkFrames * chCount
                sb.get(shortChunk, 0, chunkSamples)
                var idx = 0
                for (f in 0 until chunkFrames) {
                    var monoSum = 0.0
                    for (ch in 0 until chCount) {
                        val s = shortChunk[idx++].toDouble() * inv32768
                        scratch[ch] = s
                        val a = abs(s)
                        if (a > maxSamplePeak) maxSamplePeak = a
                        val tp = tpArray[ch].processSamplePeakGated(s, maxTruePeak)
                        if (tp > maxTruePeak) maxTruePeak = tp
                        val sq = s * s
                        totalSumSq += sq
                        totalSamples++
                        curHopSumSq += sq
                        curHopDcSum += s
                        if (a > curHopPeak) curHopPeak = a
                        if (a >= 0.999) curHopClipped++
                        curHopSamples++
                        monoSum += s
                    }
                    val mono = monoSum * invCh
                    lMeter?.pushFrame(scratch)
                    sDet?.pushMonoSample(mono)
                    bDet?.pushMonoSample(mono)
                    totalFrames++
                    curHopFrames++
                    if (curHopFrames >= hopSizeFrames) {
                        flushTimelineHop()
                    }
                }
                offset += chunkSamples
            }
        }
        inputBuffer.position(startPos + consumeBytes)
        processedFrames += frames
    }

    private fun flushTimelineHop() {
        if (curHopFrames <= 0 || curHopSamples <= 0) return
        val tMs = if (sampleRateHz > 0) ((totalFrames - curHopFrames).coerceAtLeast(0L) * 1000.0) / sampleRateHz.toDouble() else 0.0
        val meanSq = curHopSumSq / curHopSamples.toDouble()
        val rmsDb = if (meanSq > 1e-12) 10.0 * kotlin.math.log10(meanSq) else AudioDspMath.MIN_DB
        val peakDb = if (curHopPeak > 1e-12) 20.0 * kotlin.math.log10(curHopPeak) else AudioDspMath.MIN_DB
        val clipPct = (curHopClipped * 100.0) / curHopSamples.toDouble()
        val dcOffset = curHopDcSum / curHopSamples.toDouble()
        if (hopTimelineRows.size < 36_000) {
            hopTimelineRows.add(doubleArrayOf(tMs, rmsDb, peakDb, clipPct, dcOffset, meanSq))
        }
        curHopFrames = 0
        curHopPeak = 0.0
        curHopClipped = 0
        curHopSamples = 0
        curHopSumSq = 0.0
        curHopDcSum = 0.0
    }

    override fun onPcmFlush() {
        if (loudnessMeter == null && sampleRateHz > 0 && channels > 0) {
            loudnessMeter = AudioDspMath.ItuBs1770LoudnessMeter(sampleRateHz, channels)
            truePeaks = Array(channels) { AudioDspMath.TruePeakOversampler4x() }
            silenceDetector = AudioDspMath.SilenceSpeechDetector(
                sampleRate = sampleRateHz,
                thresholdDb = silenceThresholdDb,
                minSilenceMs = minSilenceMs,
                paddingMs = paddingMs,
                waveformBuckets = waveformBuckets,
                speechDetectionMode = speechDetectionMode,
            )
            beatDetector = if (computeBeats) AudioDspMath.SpectralFluxBeatDetector(sampleRateHz) else null
        }
    }

    override fun onPcmReset() {
        // Keep accumulated report intact across AudioGraph.release() -> pipeline.reset().
    }

    fun buildReport(): AudioAnalysisReport {
        if (curHopFrames >= hopSizeFrames / 2) flushTimelineHop()
        val durMs = if (sampleRateHz > 0) (totalFrames * 1000L) / sampleRateHz.toLong() else 0L
        val loudness = loudnessMeter?.finish()
            ?: AudioDspMath.LoudnessResult(AudioDspMath.MIN_DB, AudioDspMath.MIN_DB, AudioDspMath.MIN_DB, 0.0)
        val vad = silenceDetector?.finish(durMs)
            ?: AudioDspMath.SilenceSpeechResult(emptyList(), emptyList(), emptyList())
        val beats = beatDetector?.finish()
            ?: AudioDspMath.BeatAnalysisResult(0.0, 0.0, emptyList(), emptyList())
        val rms = if (totalSamples > 0L) sqrt(totalSumSq / totalSamples.toDouble()) else 0.0

        val energyOnly = speechDetectionMode.trim().lowercase() == "energy"
        val beatConfirmsContinuousMusic = !energyOnly &&
            !vad.hasSpeechOverMusic &&
            computeBeats &&
            durMs >= 8_000L &&
            beats.confidence >= 0.35 &&
            vad.activeDurationRatio >= 0.85 &&
            vad.avgVoiceBandRatio < 0.78 &&
            vad.avgDipFraction < 0.16
        val finalSpeechRanges = if (beatConfirmsContinuousMusic) emptyList() else vad.speechRanges
        val finalSpeechRatio = if (beatConfirmsContinuousMusic) 0.0 else vad.speechRatio
        val finalLikelyMusic = vad.isLikelyMusic || beatConfirmsContinuousMusic

        val kHopPowers = loudnessMeter?.hopPowersSnapshot().orEmpty()
        val timelineCurve = buildAudioTimelineCurve(kHopPowers)
        val audioAnomalies = detectAudioAnomalies(timelineCurve)

        return AudioAnalysisReport(
            sampleRate = sampleRateHz,
            channelCount = channels,
            durationMs = durMs,
            integratedLufs = loudness.integratedLufs,
            maxMomentaryLufs = loudness.maxMomentaryLufs,
            maxShortTermLufs = loudness.maxShortTermLufs,
            loudnessRangeLu = loudness.loudnessRangeLu,
            truePeakDbtp = AudioDspMath.linearToDb(maxTruePeak),
            samplePeakDbfs = AudioDspMath.linearToDb(maxSamplePeak),
            rmsDbfs = AudioDspMath.linearToDb(rms),
            bpm = beats.bpm,
            bpmConfidence = beats.confidence,
            beatsMs = beats.beatsMs,
            onsetsMs = beats.onsetsMs,
            silenceRanges = vad.silenceRanges,
            speechRanges = finalSpeechRanges,
            waveformPeaks = vad.waveformPeaks,
            activeRanges = vad.activeRanges,
            speechRatio = finalSpeechRatio,
            isLikelyMusic = finalLikelyMusic,
            hasSpeechOverMusic = vad.hasSpeechOverMusic && !beatConfirmsContinuousMusic,
            timelineCurve = timelineCurve,
            audioAnomalies = audioAnomalies,
        )
    }

    private fun buildAudioTimelineCurve(kWeightedHopPowers: List<Double>): List<DoubleArray> {
        if (hopTimelineRows.isEmpty()) return emptyList()
        val winSize = minOf(30, hopTimelineRows.size)
        val out = ArrayList<DoubleArray>(hopTimelineRows.size)
        val hopPowerSeries = DoubleArray(hopTimelineRows.size) { i ->
            if (i < kWeightedHopPowers.size) {
                kWeightedHopPowers[i]
            } else {
                // Fallback: approximate BS.1770 channel-summed power if meter snapshot is shorter
                hopTimelineRows[i][5] * channels.coerceAtLeast(1).toDouble()
            }
        }
        var runningPower = 0.0
        for (i in hopTimelineRows.indices) {
            runningPower += hopPowerSeries[i]
            if (i >= winSize) runningPower -= hopPowerSeries[i - winSize]
            val count = minOf(i + 1, winSize)
            val avgPow = (runningPower / count.toDouble()).coerceAtLeast(0.0)
            val shortTermLufs = if (avgPow > 1e-12) (-0.691 + 10.0 * kotlin.math.log10(avgPow)).coerceAtLeast(AudioDspMath.MIN_DB) else AudioDspMath.MIN_DB
            val row = hopTimelineRows[i]
            out.add(doubleArrayOf(row[0], shortTermLufs, row[2], row[3], row[4]))
        }
        return out
    }

    private fun detectAudioAnomalies(curve: List<DoubleArray>): List<JSONObject> {
        if (curve.isEmpty()) return emptyList()
        val anomalies = ArrayList<JSONObject>()
        val lastTypeMs = HashMap<String, Long>(4)
        for (i in curve.indices) {
            val row = curve[i]
            val tMs = row[0].toLong()
            val lufs = row[1]
            val peakDb = row[2]
            val clipPct = row[3]
            val dc = row[4]
            if (clipPct >= 0.1 || peakDb >= -0.05) {
                val prev = lastTypeMs["clipping"]
                if (prev == null || (tMs - prev) >= 500L) {
                    lastTypeMs["clipping"] = tMs
                    anomalies.add(
                        JSONObject().apply {
                            put("tMs", tMs)
                            put("type", "clipping")
                            put("value", (clipPct * 100.0).roundToInt() / 100.0)
                            put("peakDbfs", (peakDb * 100.0).roundToInt() / 100.0)
                        },
                    )
                }
            }
            if (abs(dc) >= 0.01) {
                val prev = lastTypeMs["dc_offset"]
                if (prev == null || (tMs - prev) >= 1000L) {
                    lastTypeMs["dc_offset"] = tMs
                    anomalies.add(
                        JSONObject().apply {
                            put("tMs", tMs)
                            put("type", "dc_offset")
                            put("value", (dc * 10000.0).roundToInt() / 10000.0)
                        },
                    )
                }
            }
            if (i >= 10 && i % 5 == 0) {
                val baseLufs = curve[i - 10][1]
                if (baseLufs > -55.0 && lufs > -55.0 && abs(lufs - baseLufs) >= 6.0) {
                    val prev = lastTypeMs["loudness_jump"]
                    if (prev == null || (tMs - prev) >= 1000L) {
                        lastTypeMs["loudness_jump"] = tMs
                        anomalies.add(
                            JSONObject().apply {
                                put("tMs", tMs)
                                put("type", "loudness_jump")
                                put("deltaDb", ((lufs - baseLufs) * 100.0).roundToInt() / 100.0)
                                put("value", (lufs * 100.0).roundToInt() / 100.0)
                            },
                        )
                    }
                }
            }
            if (anomalies.size >= 64) break
        }
        return anomalies
    }
}

// ------------------------------------------------------ Official WavMuxer Sink ----

/**
 * Terminal Media3 [BaseAudioProcessor] used under `ExperimentalAnalyzerModeFactory` to stream
 * mixed PCM audio directly into Google's official [WavMuxer].
 */
@OptIn(UnstableApi::class)
class WavSinkAudioProcessor(
    private val outputFile: File,
) : BasePcmAudioProcessor() {

    private val ioLock = Any()
    private var fos: FileOutputStream? = null
    private var muxer: WavMuxer? = null
    private var trackId: Int = -1
    private var wavSampleRate: Int = 0
    private var wavChannels: Int = 0
    private var totalWrittenFrames: Long = 0L
    @Volatile
    private var closed = false
    private var writeFailure: Throwable? = null
    private var pcmScratch: ByteBuffer = ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN)

    val durationMs: Long
        get() = synchronized(ioLock) {
            val sr = if (wavSampleRate > 0) wavSampleRate else sampleRateHz
            if (sr > 0) (totalWrittenFrames * 1000L) / sr.toLong() else 0L
        }

    override fun onPcmConfigured(sampleRate: Int, channelCount: Int) {
        synchronized(ioLock) {
            if (closed) return
            if (muxer != null) {
                if (sampleRate != wavSampleRate || channelCount != wavChannels) {
                    throw IllegalStateException(
                        "WAV 导出不支持音频流中途切换格式：${wavSampleRate}Hz/${wavChannels}ch -> ${sampleRate}Hz/${channelCount}ch",
                    )
                }
                return
            }
            outputFile.parentFile?.mkdirs()
            val stream = FileOutputStream(outputFile)
            try {
                val wav = WavMuxer(FileOutputStreamSeekableMuxerOutput(stream))
                val format = Format.Builder()
                    .setSampleMimeType(MimeTypes.AUDIO_RAW)
                    .setPcmEncoding(C.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelCount(channelCount)
                    .build()
                trackId = wav.addTrack(format)
                wavSampleRate = sampleRate
                wavChannels = channelCount
                fos = stream
                muxer = wav
                closed = false
            } catch (err: Throwable) {
                runCatching { stream.close() }
                throw err
            }
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val frameBytes = channels * bytesPerSample()
        val frames = remaining / frameBytes
        if (frames <= 0) return

        val pcm16Bytes = frames * channels * 2
        if (pcmScratch.capacity() < pcm16Bytes) {
            pcmScratch = ByteBuffer.allocate(pcm16Bytes).order(ByteOrder.LITTLE_ENDIAN)
        }
        pcmScratch.clear()
        val out = replaceOutputBuffer(frames * frameBytes)

        for (i in 0 until frames * channels) {
            val s = readNormalizedSample(inputBuffer)
            writeNormalizedSample(out, s)
            val pcm16 = (s.coerceIn(-1.0, 1.0) * 32767.0).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
            pcmScratch.putShort(pcm16)
        }
        pcmScratch.flip()
        synchronized(ioLock) {
            if (!closed) {
                val activeMuxer = muxer
                if (activeMuxer != null) {
                    val ptsUs = (totalWrittenFrames * 1_000_000L) / wavSampleRate.coerceAtLeast(1).toLong()
                    try {
                        activeMuxer.writeSampleData(trackId, pcmScratch, BufferInfo(ptsUs, pcm16Bytes, 0))
                        totalWrittenFrames += frames
                    } catch (err: Throwable) {
                        if (writeFailure == null) writeFailure = err
                        throw err
                    }
                }
            }
        }
        processedFrames += frames
        out.flip()
    }

    override fun onQueueEndOfStream() {
        runCatching { finishAndClose() }.onFailure { err ->
            synchronized(ioLock) {
                if (writeFailure == null) writeFailure = err
            }
        }
    }

    override fun onPcmReset() {
        closeQuietly()
    }

    /** Finalizes WAV headers and propagates any I/O error from writing or closing. */
    fun finishAndClose() {
        synchronized(ioLock) {
            var closeErr: Throwable? = writeFailure
            if (!closed) {
                closed = true
                try {
                    muxer?.close()
                } catch (err: Throwable) {
                    if (closeErr == null) closeErr = err
                }
                try {
                    fos?.close()
                } catch (err: Throwable) {
                    if (closeErr == null) closeErr = err
                }
                muxer = null
                fos = null
            }
            if (closeErr != null) throw closeErr
        }
    }

    fun closeQuietly() {
        synchronized(ioLock) {
            if (closed) return
            closed = true
            runCatching { muxer?.close() }
            runCatching { fos?.close() }
            muxer = null
            fos = null
        }
    }
}
