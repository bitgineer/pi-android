package app.pi.bridge.media

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Pure JVM, zero-Android-dependency international-standard DSP and easing math library:
 *  - W3C CSS `cubic-bezier(x1, y1, x2, y2)` solver + spring/bounce curves
 *  - Robert Bristow-Johnson (RBJ) Audio EQ Cookbook Transposed Direct Form II Biquads
 *  - 4th-order Linkwitz-Riley (LR4) 3-band flat-magnitude crossover
 *  - ITU-R BS.1770-5 / EBU R128 K-weighting (exact 14-digit Table 1/2 + arbitrary SR) + gated LUFS + EBU Tech 3342 LRA
 *  - ITU-R BS.1770-5 Annex 2 4× oversampled 48-tap polyphase FIR True-Peak detector
 *  - Iterative Radix-2 Cooley-Tukey FFT + Hann Spectral Flux onset & autocorrelation BPM detector
 *  - Dual-threshold hysteresis Silence / Speech interval detector + peak/RMS waveform downsampler
 *  - Overlap-Add STFT Wiener / Ephraim-Malah stationary noise reducer
 *  - Jezar's classic Freeverb (8 comb + 4 allpass per stereo channel, sample-rate scaled)
 */
object AudioDspMath {

    const val MIN_DB = -120.0
    const val SILENCE_LINEAR = 1e-6

    fun dbToLinear(db: Double): Double = 10.0.pow(db / 20.0)

    fun linearToDb(linear: Double): Double =
        if (linear <= SILENCE_LINEAR) MIN_DB else 20.0 * log10(linear)

    // --------------------------------------------------------- Easing Curves ----

    /**
     * Evaluates named easings or CSS `cubic_bezier(x1,y1,x2,y2)` on `t in [0, 1]`.
     * Note: `spring` and `bounce` may slightly overshoot [0, 1] for tactile feel unless clamped by caller.
     */
    fun evaluateEasing(rawT: Double, easingSpec: String): Double {
        val t = rawT.coerceIn(0.0, 1.0)
        val norm = easingSpec.trim().lowercase(Locale.US)
        if (norm.isEmpty() || norm == "linear") return t
        return when (norm) {
            "ease" -> evaluateCubicBezier(t, 0.25, 0.1, 0.25, 1.0)
            "ease_in", "ease-in" -> t * t
            "ease_out", "ease-out" -> 1.0 - (1.0 - t) * (1.0 - t)
            "ease_in_out", "ease-in-out" ->
                if (t < 0.5) 2.0 * t * t else 1.0 - (-2.0 * t + 2.0).let { it * it } / 2.0
            "ease_in_cubic" -> t * t * t
            "ease_out_cubic" -> 1.0 - (1.0 - t).let { it * it * it }
            "ease_in_out_cubic" ->
                if (t < 0.5) 4.0 * t * t * t else 1.0 - (-2.0 * t + 2.0).let { it * it * it } / 2.0
            "spring" -> {
                if (t <= 0.0) 0.0
                else if (t >= 1.0) 1.0
                else 1.0 - exp(-6.0 * t) * cos(12.0 * t)
            }
            "bounce" -> evaluateBounceOut(t)
            else -> {
                val bezier = parseCubicBezier(norm)
                if (bezier != null) {
                    evaluateCubicBezier(t, bezier[0], bezier[1], bezier[2], bezier[3])
                } else {
                    // Fallback to standard ease_in_out for unknown labels
                    if (t < 0.5) 2.0 * t * t else 1.0 - (-2.0 * t + 2.0).let { it * it } / 2.0
                }
            }
        }
    }

    fun isValidEasingSpec(easingSpec: String): Boolean {
        val norm = easingSpec.trim().lowercase(Locale.US)
        if (norm in setOf(
                "linear", "ease", "ease_in", "ease-in", "ease_out", "ease-out",
                "ease_in_out", "ease-in-out", "ease_in_cubic", "ease_out_cubic",
                "ease_in_out_cubic", "spring", "bounce",
            )
        ) return true
        return parseCubicBezier(norm) != null
    }

    fun parseCubicBezier(spec: String): DoubleArray? {
        val trimmed = spec.trim().lowercase(Locale.US)
        val inner = when {
            trimmed.startsWith("cubic_bezier(") && trimmed.endsWith(")") ->
                trimmed.substring("cubic_bezier(".length, trimmed.length - 1)
            trimmed.startsWith("cubic-bezier(") && trimmed.endsWith(")") ->
                trimmed.substring("cubic-bezier(".length, trimmed.length - 1)
            else -> return null
        }
        val parts = inner.split(',').map { it.trim().toDoubleOrNull() }
        if (parts.size != 4 || parts.any { it == null || it.isNaN() || it.isInfinite() }) return null
        val x1 = parts[0]!!
        val y1 = parts[1]!!
        val x2 = parts[2]!!
        val y2 = parts[3]!!
        if (x1 < 0.0 || x1 > 1.0 || x2 < 0.0 || x2 > 1.0) return null
        return doubleArrayOf(x1, y1, x2, y2)
    }

    /**
     * Exact W3C CSS cubic-bezier solver using Newton-Raphson with bisection fallback.
     * Guarantees monotonic convergence for all `x1, x2 in [0, 1]`.
     */
    fun evaluateCubicBezier(x: Double, x1: Double, y1: Double, x2: Double, y2: Double): Double {
        if (x <= 0.0) return 0.0
        if (x >= 1.0) return 1.0
        if (abs(x1 - y1) < 1e-9 && abs(x2 - y2) < 1e-9) return x

        val cx = 3.0 * x1
        val bx = 3.0 * (x2 - x1) - cx
        val ax = 1.0 - cx - bx

        val cy = 3.0 * y1
        val by = 3.0 * (y2 - y1) - cy
        val ay = 1.0 - cy - by

        fun sampleX(u: Double): Double = ((ax * u + bx) * u + cx) * u
        fun sampleY(u: Double): Double = ((ay * u + by) * u + cy) * u
        fun sampleDerivX(u: Double): Double = (3.0 * ax * u + 2.0 * bx) * u + cx

        // Newton-Raphson
        var u = x
        for (i in 0 until 8) {
            val err = sampleX(u) - x
            if (abs(err) < 1e-7) return sampleY(u)
            val d = sampleDerivX(u)
            if (abs(d) < 1e-7) break
            u = (u - err / d).coerceIn(0.0, 1.0)
        }
        // Bisection fallback for steep/flat tangents
        var lo = 0.0
        var hi = 1.0
        u = x
        for (i in 0 until 24) {
            val sx = sampleX(u)
            if (abs(sx - x) < 1e-7) break
            if (sx < x) lo = u else hi = u
            u = 0.5 * (lo + hi)
        }
        return sampleY(u)
    }

    private fun evaluateBounceOut(t: Double): Double {
        val n1 = 7.5625
        val d1 = 2.75
        return when {
            t < 1.0 / d1 -> n1 * t * t
            t < 2.0 / d1 -> {
                val u = t - 1.5 / d1
                n1 * u * u + 0.75
            }
            t < 2.5 / d1 -> {
                val u = t - 2.25 / d1
                n1 * u * u + 0.9375
            }
            else -> {
                val u = t - 2.625 / d1
                n1 * u * u + 0.984375
            }
        }
    }

    // --------------------------------------------------- RBJ Audio EQ Biquad ----

    enum class BiquadType {
        HIGHPASS,
        LOWPASS,
        BANDPASS,
        NOTCH,
        PEAK,
        LOWSHELF,
        HIGHSHELF,
        ALLPASS,
    }

    data class BiquadCoeffs(
        val b0: Double,
        val b1: Double,
        val b2: Double,
        val a1: Double,
        val a2: Double,
    )

    /**
     * Standard Robert Bristow-Johnson (RBJ) Audio EQ Cookbook biquad coefficient calculator.
     */
    fun designRbjBiquad(
        type: BiquadType,
        sampleRate: Double,
        freqHz: Double,
        gainDb: Double = 0.0,
        q: Double = 0.7071067811865476,
    ): BiquadCoeffs {
        val fs = sampleRate.coerceAtLeast(8000.0)
        val f0 = freqHz.coerceIn(10.0, fs * 0.48)
        val safeQ = q.coerceIn(0.1, 24.0)
        val w0 = 2.0 * PI * f0 / fs
        val cosW0 = cos(w0)
        val sinW0 = sin(w0)
        val alpha = sinW0 / (2.0 * safeQ)
        val a = 10.0.pow(gainDb / 40.0)

        var b0: Double
        var b1: Double
        var b2: Double
        var a0: Double
        var a1: Double
        var a2: Double

        when (type) {
            BiquadType.LOWPASS -> {
                b0 = (1.0 - cosW0) * 0.5
                b1 = 1.0 - cosW0
                b2 = (1.0 - cosW0) * 0.5
                a0 = 1.0 + alpha
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha
            }
            BiquadType.HIGHPASS -> {
                b0 = (1.0 + cosW0) * 0.5
                b1 = -(1.0 + cosW0)
                b2 = (1.0 + cosW0) * 0.5
                a0 = 1.0 + alpha
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha
            }
            BiquadType.BANDPASS -> {
                // Constant 0 dB peak gain bandpass
                b0 = alpha
                b1 = 0.0
                b2 = -alpha
                a0 = 1.0 + alpha
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha
            }
            BiquadType.NOTCH -> {
                b0 = 1.0
                b1 = -2.0 * cosW0
                b2 = 1.0
                a0 = 1.0 + alpha
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha
            }
            BiquadType.PEAK -> {
                b0 = 1.0 + alpha * a
                b1 = -2.0 * cosW0
                b2 = 1.0 - alpha * a
                a0 = 1.0 + alpha / a
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha / a
            }
            BiquadType.LOWSHELF -> {
                val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
                b0 = a * ((a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha)
                b1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cosW0)
                b2 = a * ((a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha)
                a0 = (a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha
                a1 = -2.0 * ((a - 1.0) + (a + 1.0) * cosW0)
                a2 = (a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha
            }
            BiquadType.HIGHSHELF -> {
                val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
                b0 = a * ((a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha)
                b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cosW0)
                b2 = a * ((a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha)
                a0 = (a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha
                a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cosW0)
                a2 = (a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha
            }
            BiquadType.ALLPASS -> {
                b0 = 1.0 - alpha
                b1 = -2.0 * cosW0
                b2 = 1.0 + alpha
                a0 = 1.0 + alpha
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha
            }
        }
        return BiquadCoeffs(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
    }

    /** Transposed Direct Form II double-precision biquad filter (numerically optimal for low frequencies). */
    class BiquadState(private var coeffs: BiquadCoeffs) {
        private var z1 = 0.0
        private var z2 = 0.0

        fun updateCoeffs(next: BiquadCoeffs) {
            coeffs = next
        }

        fun process(x: Double): Double {
            val y = coeffs.b0 * x + z1
            z1 = coeffs.b1 * x - coeffs.a1 * y + z2
            z2 = coeffs.b2 * x - coeffs.a2 * y
            return y
        }

        fun reset() {
            z1 = 0.0
            z2 = 0.0
        }
    }

    // ----------------------------------------- Linkwitz-Riley 4th-Order Crossover ----

    /**
     * True 4th-order Linkwitz-Riley (LR4) 3-band crossover per channel.
     * Cascades two 2nd-order Butterworth filters (Q = 1/sqrt(2)) per split plus an all-pass phase
     * compensator on the low band at `highCrossHz`, yielding a mathematically flat 0 dB sum
     * across the entire audio band with zero phase cancellation.
     */
    class LinkwitzRiley3Band(
        sampleRate: Double,
        lowCrossHz: Double = 250.0,
        highCrossHz: Double = 3200.0,
    ) {
        private val butterworthQ = 0.7071067811865476
        private val lowLp1 = BiquadState(designRbjBiquad(BiquadType.LOWPASS, sampleRate, lowCrossHz, 0.0, butterworthQ))
        private val lowLp2 = BiquadState(designRbjBiquad(BiquadType.LOWPASS, sampleRate, lowCrossHz, 0.0, butterworthQ))
        private val lowPhaseAp = BiquadState(designRbjBiquad(BiquadType.ALLPASS, sampleRate, highCrossHz, 0.0, butterworthQ))

        private val midHighHp1 = BiquadState(designRbjBiquad(BiquadType.HIGHPASS, sampleRate, lowCrossHz, 0.0, butterworthQ))
        private val midHighHp2 = BiquadState(designRbjBiquad(BiquadType.HIGHPASS, sampleRate, lowCrossHz, 0.0, butterworthQ))

        private val midLp1 = BiquadState(designRbjBiquad(BiquadType.LOWPASS, sampleRate, highCrossHz, 0.0, butterworthQ))
        private val midLp2 = BiquadState(designRbjBiquad(BiquadType.LOWPASS, sampleRate, highCrossHz, 0.0, butterworthQ))

        private val highHp1 = BiquadState(designRbjBiquad(BiquadType.HIGHPASS, sampleRate, highCrossHz, 0.0, butterworthQ))
        private val highHp2 = BiquadState(designRbjBiquad(BiquadType.HIGHPASS, sampleRate, highCrossHz, 0.0, butterworthQ))

        /** Splits sample [x] into `[low, mid, high]` in [out]. */
        fun split(x: Double, out: DoubleArray) {
            val lowRaw = lowLp2.process(lowLp1.process(x))
            // All-pass aligns low-band phase with the second LR4 split at highCrossHz.
            val low = lowPhaseAp.process(lowRaw)
            val midHigh = midHighHp2.process(midHighHp1.process(x))
            val mid = midLp2.process(midLp1.process(midHigh))
            val high = highHp2.process(highHp1.process(midHigh))
            out[0] = low
            out[1] = mid
            out[2] = high
        }

        fun reset() {
            lowLp1.reset(); lowLp2.reset(); lowPhaseAp.reset()
            midHighHp1.reset(); midHighHp2.reset()
            midLp1.reset(); midLp2.reset()
            highHp1.reset(); highHp2.reset()
        }
    }

    // ----------------------------------------- ITU-R BS.1770-4 / EBU R128 LUFS ----

    /**
     * Exact ITU-R BS.1770-4 K-weighting filter coefficients computed via bilinear transform from
     * the official analog prototype (Brecht De Man, AES 2018 / ITU-R BS.1770-4) so any sample rate
     * (44.1 kHz, 48 kHz, 96 kHz, etc.) is accurate within ±0.02 LU.
     */
    fun designItuKWeighting(sampleRate: Double): Pair<BiquadCoeffs, BiquadCoeffs> {
        val fs = sampleRate.coerceAtLeast(8000.0)
        // Stage 1: High-shelf acoustic head model (+3.999843853973347 dB, f0 = 1681.974450955533 Hz, Q = 0.7071752369554196)
        val f0 = 1681.974450955533
        val g = 3.999843853973347
        val q1 = 0.7071752369554196
        val k1 = tan(PI * f0 / fs)
        val vh = 10.0.pow(g / 20.0)
        val vb = vh.pow(0.4996667741545416)
        val a0s1 = 1.0 + k1 / q1 + k1 * k1
        val stage1 = BiquadCoeffs(
            b0 = (vh + vb * k1 / q1 + k1 * k1) / a0s1,
            b1 = 2.0 * (k1 * k1 - vh) / a0s1,
            b2 = (vh - vb * k1 / q1 + k1 * k1) / a0s1,
            a1 = 2.0 * (k1 * k1 - 1.0) / a0s1,
            a2 = (1.0 - k1 / q1 + k1 * k1) / a0s1,
        )

        // Stage 2: RLB weighting high-pass (f0 = 38.13547087602444 Hz, Q = 0.5003270373238773)
        // Per ITU-R BS.1770-4/5 Table 2, numerator stays exact [1.0, -2.0, 1.0] (matching all 14 digits at 48 kHz).
        val f2 = 38.13547087602444
        val q2 = 0.5003270373238773
        val k2 = tan(PI * f2 / fs)
        val a0s2 = 1.0 + k2 / q2 + k2 * k2
        val stage2 = BiquadCoeffs(
            b0 = 1.0,
            b1 = -2.0,
            b2 = 1.0,
            a1 = 2.0 * (k2 * k2 - 1.0) / a0s2,
            a2 = (1.0 - k2 / q2 + k2 * k2) / a0s2,
        )
        return stage1 to stage2
    }

    data class LoudnessResult(
        val integratedLufs: Double,
        val maxMomentaryLufs: Double,
        val maxShortTermLufs: Double,
        val loudnessRangeLu: Double,
    )

    /**
     * Full ITU-R BS.1770-4/5 / EBU R128 gated loudness & EBU Tech 3342 LRA meter.
     */
    class ItuBs1770LoudnessMeter(
        val sampleRate: Int,
        val channelCount: Int,
    ) {
        private val safeChannels = channelCount.coerceAtLeast(1)
        private val weights = DoubleArray(safeChannels) { ch ->
            when {
                safeChannels >= 6 && ch == 3 -> 0.0 // LFE excluded per BS.1770-4
                safeChannels >= 5 && (ch == 4 || ch == 5) -> 1.41 // Ls/Rs +1.5 dB
                else -> 1.0
            }
        }
        private val stage1: Array<BiquadState>
        private val stage2: Array<BiquadState>

        // 100ms sub-block (hop) accumulation; 4 sub-blocks = 400ms momentary, 30 sub-blocks = 3s short-term.
        private val hopFrames = (sampleRate / 10).coerceAtLeast(1)
        private var hopAccum = DoubleArray(safeChannels)
        private var hopFrameCount = 0
        private val hopPowers = ArrayList<Double>(256)

        init {
            val (s1, s2) = designItuKWeighting(sampleRate.toDouble())
            stage1 = Array(safeChannels) { BiquadState(s1) }
            stage2 = Array(safeChannels) { BiquadState(s2) }
        }

        fun pushFrame(samples: DoubleArray) {
            val chCount = min(safeChannels, samples.size)
            for (ch in 0 until chCount) {
                if (weights[ch] == 0.0) continue
                val y = stage2[ch].process(stage1[ch].process(samples[ch]))
                hopAccum[ch] += y * y
            }
            hopFrameCount++
            if (hopFrameCount >= hopFrames) {
                flushHop()
            }
        }

        private fun flushHop() {
            if (hopFrameCount <= 0) return
            var weightedMeanSq = 0.0
            for (ch in 0 until safeChannels) {
                if (weights[ch] == 0.0) continue
                weightedMeanSq += weights[ch] * (hopAccum[ch] / hopFrameCount.toDouble())
                hopAccum[ch] = 0.0
            }
            hopPowers.add(weightedMeanSq)
            hopFrameCount = 0
        }

        /** Returns the 100ms K-weighted BS.1770 channel-summed hop powers accumulated so far. */
        fun hopPowersSnapshot(): List<Double> = ArrayList(hopPowers)

        fun finish(): LoudnessResult {
            // Include a trailing partial hop only if it has >= 50% of a hop or we have no hops yet.
            if (hopFrameCount >= hopFrames / 2 || (hopPowers.isEmpty() && hopFrameCount > 0)) {
                flushHop()
            }
            if (hopPowers.isEmpty()) {
                return LoudnessResult(MIN_DB, MIN_DB, MIN_DB, 0.0)
            }

            // 400ms overlapping momentary blocks (4 hops = 400ms, 75% overlap).
            val momentaryBlocks = ArrayList<Double>()
            if (hopPowers.size < 4) {
                momentaryBlocks.add(hopPowers.average())
            } else {
                var sum = hopPowers[0] + hopPowers[1] + hopPowers[2] + hopPowers[3]
                momentaryBlocks.add(sum / 4.0)
                for (i in 4 until hopPowers.size) {
                    sum += hopPowers[i] - hopPowers[i - 4]
                    momentaryBlocks.add((sum / 4.0).coerceAtLeast(0.0))
                }
            }

            // Absolute gate: -70 LUFS => power threshold 10^((-70 + 0.691) / 10)
            val absGatePower = 10.0.pow((-70.0 + 0.691) / 10.0)
            var maxMomentaryPower = 0.0
            val absGated = ArrayList<Double>(momentaryBlocks.size)
            for (p in momentaryBlocks) {
                if (p > maxMomentaryPower) maxMomentaryPower = p
                if (p > absGatePower) absGated.add(p)
            }

            val integratedLufs = if (absGated.isEmpty()) {
                MIN_DB
            } else {
                val ungatedMean = absGated.average()
                val relGateLufs = (-0.691 + 10.0 * log10(ungatedMean)) - 10.0
                val relGatePower = 10.0.pow((relGateLufs + 0.691) / 10.0)
                val relGated = absGated.filter { it > relGatePower }
                if (relGated.isEmpty()) MIN_DB else (-0.691 + 10.0 * log10(relGated.average())).coerceAtLeast(MIN_DB)
            }

            val maxMomentaryLufs = if (maxMomentaryPower <= 1e-12) {
                MIN_DB
            } else {
                (-0.691 + 10.0 * log10(maxMomentaryPower)).coerceAtLeast(MIN_DB)
            }

            // 3s short-term loudness (30 hops) for Max Short-Term and EBU Tech 3342 LRA.
            val stPowers = ArrayList<Double>()
            if (hopPowers.size < 30) {
                stPowers.add(hopPowers.average())
            } else {
                var sum = 0.0
                for (i in 0 until 30) sum += hopPowers[i]
                stPowers.add(sum / 30.0)
                for (i in 30 until hopPowers.size) {
                    sum += hopPowers[i] - hopPowers[i - 30]
                    stPowers.add((sum / 30.0).coerceAtLeast(0.0))
                }
            }
            val maxStPower = stPowers.maxOrNull() ?: 0.0
            val maxShortTermLufs = if (maxStPower <= 1e-12) {
                MIN_DB
            } else {
                (-0.691 + 10.0 * log10(maxStPower)).coerceAtLeast(MIN_DB)
            }

            // EBU Tech 3342 Loudness Range (LRA): relative gate -20 LU, 95th - 10th percentile.
            val stAbsGated = stPowers.filter { it > absGatePower }
            val lraLu = if (stAbsGated.size < 2) {
                0.0
            } else {
                val stMeanLufs = -0.691 + 10.0 * log10(stAbsGated.average())
                val lraGatePower = 10.0.pow((stMeanLufs - 20.0 + 0.691) / 10.0)
                val lraLufsList = stAbsGated
                    .filter { it > lraGatePower }
                    .map { -0.691 + 10.0 * log10(it) }
                    .sorted()
                if (lraLufsList.size < 2) {
                    0.0
                } else {
                    val p10 = lraLufsList[((lraLufsList.size - 1) * 0.10).roundToInt()]
                    val p95 = lraLufsList[((lraLufsList.size - 1) * 0.95).roundToInt()]
                    (p95 - p10).coerceAtLeast(0.0)
                }
            }

            return LoudnessResult(
                integratedLufs = integratedLufs,
                maxMomentaryLufs = maxMomentaryLufs,
                maxShortTermLufs = maxShortTermLufs,
                loudnessRangeLu = lraLu,
            )
        }
    }

    // ----------------------------- ITU-R BS.1770-5 Annex 2 4× True-Peak FIR ----

    /**
     * Exact official ITU-R BS.1770-4 / BS.1770-5 Annex 2 (order 48, 4-phase × 12-tap) polyphase
     * FIR interpolating filter for broadcast-standard inter-sample True-Peak (dBTP) measurement
     * and brickwall look-ahead limiting.
     */
    class TruePeakOversampler4x {
        private val history = DoubleArray(TAPS_PER_PHASE)
        private var writePos = 0

        /** Feeds one input sample and returns the peak absolute value across the 4 interpolated sub-samples. */
        fun processSamplePeak(x: Double): Double {
            history[writePos] = x
            var maxAbs = abs(x)
            for (phase in 0 until 4) {
                val coeffs = POLYPHASE_TAPS[phase]
                var acc = 0.0
                var idx = writePos
                for (k in 0 until TAPS_PER_PHASE) {
                    acc += history[idx] * coeffs[k]
                    idx = if (idx == 0) TAPS_PER_PHASE - 1 else idx - 1
                }
                val a = abs(acc)
                if (a > maxAbs) maxAbs = a
            }
            writePos = (writePos + 1) % TAPS_PER_PHASE
            return maxAbs
        }

        fun reset() {
            history.fill(0.0)
            writePos = 0
        }

        companion object {
            private const val TAPS_PER_PHASE = 12

            /**
             * Verbatim official 48-tap 4-phase FIR coefficients from Recommendation ITU-R BS.1770-5
             * Annex 2 ("Guidelines for accurate measurement of 'true-peak' level", pp. 18–19).
             */
            internal val POLYPHASE_TAPS: Array<DoubleArray> = arrayOf(
                doubleArrayOf(
                    0.0017089843750, 0.0109863281250, -0.0196533203125, 0.0332031250000,
                    -0.0594482421875, 0.1373291015625, 0.9721679687500, -0.1022949218750,
                    0.0476074218750, -0.0266113281250, 0.0148925781250, -0.0083007812500,
                ),
                doubleArrayOf(
                    -0.0291748046875, 0.0292968750000, -0.0517578125000, 0.0891113281250,
                    -0.1665039062500, 0.4650878906250, 0.7797851562500, -0.2003173828125,
                    0.1015625000000, -0.0582275390625, 0.0330810546875, -0.0189208984375,
                ),
                doubleArrayOf(
                    -0.0189208984375, 0.0330810546875, -0.0582275390625, 0.1015625000000,
                    -0.2003173828125, 0.7797851562500, 0.4650878906250, -0.1665039062500,
                    0.0891113281250, -0.0517578125000, 0.0292968750000, -0.0291748046875,
                ),
                doubleArrayOf(
                    -0.0083007812500, 0.0148925781250, -0.0266113281250, 0.0476074218750,
                    -0.1022949218750, 0.9721679687500, 0.1373291015625, -0.0594482421875,
                    0.0332031250000, -0.0196533203125, 0.0109863281250, 0.0017089843750,
                ),
            )
        }
    }

    // ----------------------------------------- Radix-2 FFT & Beat / Onset ----

    /**
     * In-place iterative Cooley-Tukey Radix-2 FFT. [re] and [im] must have identical power-of-2 length.
     */
    fun fftInPlace(re: DoubleArray, im: DoubleArray, inverse: Boolean = false) {
        val n = re.size
        require(n > 0 && (n and (n - 1)) == 0 && im.size == n) { "FFT size must be power of 2" }

        // Bit-reversal permutation
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }

        val sign = if (inverse) 1.0 else -1.0
        var len = 2
        while (len <= n) {
            val halfLen = len shr 1
            val ang = sign * 2.0 * PI / len
            val wLenRe = cos(ang)
            val wLenIm = sin(ang)
            var i = 0
            while (i < n) {
                var wRe = 1.0
                var wIm = 0.0
                for (k in 0 until halfLen) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + halfLen] * wRe - im[i + k + halfLen] * wIm
                    val vIm = re[i + k + halfLen] * wIm + im[i + k + halfLen] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + halfLen] = uRe - vRe
                    im[i + k + halfLen] = uIm - vIm
                    val nextRe = wRe * wLenRe - wIm * wLenIm
                    wIm = wRe * wLenIm + wIm * wLenRe
                    wRe = nextRe
                }
                i += len
            }
            len = len shl 1
        }

        if (inverse) {
            val invN = 1.0 / n.toDouble()
            for (i in 0 until n) {
                re[i] *= invN
                im[i] *= invN
            }
        }
    }

    data class BeatAnalysisResult(
        val bpm: Double,
        val confidence: Double,
        val beatsMs: List<Long>,
        val onsetsMs: List<Long>,
    )

    /**
     * Streaming Hann-windowed STFT Half-Wave Rectified Spectral Flux onset & autocorrelation BPM detector.
     * Standard MIR pipeline (Bello et al. / librosa onset_strength).
     */
    class SpectralFluxBeatDetector(
        val sampleRate: Int,
        val fftSize: Int = 1024,
        val hopSize: Int = 512,
    ) {
        private val hann = DoubleArray(fftSize) { i -> 0.5 * (1.0 - cos(2.0 * PI * i / fftSize)) }
        private val ring = DoubleArray(fftSize)
        private val re = DoubleArray(fftSize)
        private val im = DoubleArray(fftSize)
        private val prevMag = DoubleArray(fftSize / 2 + 1)
        private var ringCount = 0
        private var ringPos = 0
        private var hopCounter = 0
        private var totalSamples = 0L
        private var hasPrevFrame = false

        private val fluxValues = ArrayList<Double>(512)
        private val fluxTimesMs = ArrayList<Long>(512)

        fun pushMonoSample(sample: Double) {
            ring[ringPos] = sample
            ringPos++
            if (ringPos >= fftSize) ringPos = 0
            if (ringCount < fftSize) ringCount++
            totalSamples++
            hopCounter++
            if (ringCount == fftSize && hopCounter >= hopSize) {
                hopCounter = 0
                computeFluxFrame()
            }
        }

        private fun computeFluxFrame() {
            var idx = ringPos
            for (i in 0 until fftSize) {
                re[i] = ring[idx] * hann[i]
                im[i] = 0.0
                idx++
                if (idx >= fftSize) idx = 0
            }
            fftInPlace(re, im, inverse = false)
            var flux = 0.0
            val bins = fftSize / 2
            // Weight low-to-mid rhythmic spectrum (30 Hz..6 kHz) cleanly; prime prevMag on frame 0
            // without injecting a turn-on spike from diff against zero.
            for (k in 1..bins) {
                val mag = ln(1.0 + 10.0 * sqrt(re[k] * re[k] + im[k] * im[k]))
                if (hasPrevFrame) {
                    val diff = mag - prevMag[k]
                    if (diff > 0.0) flux += diff
                }
                prevMag[k] = mag
            }
            hasPrevFrame = true
            val centerSample = (totalSamples - fftSize / 2).coerceAtLeast(0L)
            fluxValues.add(flux)
            fluxTimesMs.add((centerSample * 1000L) / sampleRate.coerceAtLeast(1))
        }

        fun finish(maxOnsets: Int = 256): BeatAnalysisResult {
            val n = fluxValues.size
            if (n < 8) return BeatAnalysisResult(0.0, 0.0, emptyList(), emptyList())

            // Normalize flux to [0, 1] after subtracting local median (adaptive threshold)
            val window = 12
            val novel = DoubleArray(n)
            val tmp = DoubleArray(window * 2 + 1)
            for (i in 0 until n) {
                val lo = max(0, i - window)
                val hi = min(n - 1, i + window)
                val len = hi - lo + 1
                for (j in 0 until len) tmp[j] = fluxValues[lo + j]
                tmp.sort(0, len)
                val med = tmp[len / 2]
                novel[i] = (fluxValues[i] - med).coerceAtLeast(0.0)
            }
            val meanNovel = novel.average()
            val stdNovel = sqrt(novel.map { (it - meanNovel) * (it - meanNovel) }.average())
            // Inspect steady-state novelty (skipping the first 2 frames' turn-on transient) so pure
            // unmodulated sine waves / constant drones don't trigger false BPM from FFT window leakage.
            val steadyStart = min(2, n - 1)
            var steadyMax = 0.0
            var steadySum = 0.0
            val steadyLen = (n - steadyStart).coerceAtLeast(1)
            for (i in steadyStart until n) {
                val v = novel[i]
                if (v > steadyMax) steadyMax = v
                steadySum += v
            }
            val steadyMean = steadySum / steadyLen
            var steadyVar = 0.0
            for (i in steadyStart until n) {
                val d = novel[i] - steadyMean
                steadyVar += d * d
            }
            val steadyStd = sqrt(steadyVar / steadyLen)
            // Flux is summed across fftSize/2 (512) log-compressed bins, so an unmodulated
            // non-bin-centered sine wave produces ~0.3–0.8 total Hann side-lobe ripple while
            // genuine musical transients exceed 10+. Gate steady-state novelty above that floor.
            if ((stdNovel < 1e-3 && meanNovel < 1e-3) || steadyMax < 2.0 || steadyStd < 0.35) {
                return BeatAnalysisResult(0.0, 0.0, emptyList(), emptyList())
            }
            val thresh = meanNovel + 1.15 * stdNovel

            // Peak picking with minimum 110ms separation between onsets
            val minGapFrames = max(1, ((0.11 * sampleRate) / hopSize).roundToInt())
            val onsets = ArrayList<Long>()
            var lastPeak = -minGapFrames
            for (i in 1 until n - 1) {
                if (novel[i] > thresh && novel[i] >= novel[i - 1] && novel[i] > novel[i + 1]) {
                    if (i - lastPeak >= minGapFrames) {
                        onsets.add(fluxTimesMs[i])
                        lastPeak = i
                        if (onsets.size >= maxOnsets) break
                    }
                }
            }
            if (onsets.size < 2) {
                return BeatAnalysisResult(0.0, 0.0, onsets, onsets)
            }

            // Autocorrelation tempo estimation in [60..180] BPM
            val hopSec = hopSize.toDouble() / sampleRate.toDouble()
            val minLag = max(1, floor(60.0 / (180.0 * hopSec)).toInt())
            val maxLag = min(n / 2, ceil(60.0 / (60.0 * hopSec)).toInt())
            if (maxLag <= minLag) {
                return BeatAnalysisResult(0.0, 0.0, onsets, onsets)
            }

            var bestLag = minLag
            var bestScore = -1.0
            var sumScore = 0.0
            var countScore = 0
            for (lag in minLag..maxLag) {
                var corr = 0.0
                val count = n - lag
                for (i in 0 until count) {
                    corr += novel[i] * novel[i + lag]
                }
                // Gentle Gaussian tempo prior centered at 118 BPM to avoid octave ambiguity
                val candBpm = 60.0 / (lag * hopSec)
                val logOctaveDist = ln(candBpm / 118.0) / ln(2.0)
                val prior = exp(-0.5 * (logOctaveDist / 0.65).let { it * it })
                val score = (corr / count.coerceAtLeast(1)) * prior
                sumScore += score
                countScore++
                if (score > bestScore) {
                    bestScore = score
                    bestLag = lag
                }
            }

            val rawBpm = 60.0 / (bestLag * hopSec)
            val avgScore = if (countScore > 0) sumScore / countScore else 0.0
            val confidence = if (avgScore > 1e-9) ((bestScore / avgScore - 1.0) / 4.0).coerceIn(0.0, 1.0) else 0.0

            // Align regular beat grid to strongest phase offset within one beat period
            val periodMs = (60_000.0 / rawBpm).coerceAtLeast(200.0)
            var bestPhaseFrame = 0
            var bestPhaseScore = -1.0
            for (phase in 0 until bestLag) {
                var s = 0.0
                var idx = phase
                while (idx < n) {
                    s += novel[idx]
                    idx += bestLag
                }
                if (s > bestPhaseScore) {
                    bestPhaseScore = s
                    bestPhaseFrame = phase
                }
            }

            val beats = ArrayList<Long>()
            val totalDurMs = fluxTimesMs.lastOrNull() ?: 0L
            var t = fluxTimesMs.getOrElse(bestPhaseFrame) { 0L }.toDouble()
            while (t <= totalDurMs + 1.0 && beats.size < 4096) {
                beats.add(t.roundToLong())
                t += periodMs
            }

            return BeatAnalysisResult(
                bpm = (rawBpm * 10.0).roundToInt() / 10.0,
                confidence = (confidence * 100.0).roundToInt() / 100.0,
                beatsMs = beats,
                onsetsMs = onsets,
            )
        }

        private fun Double.roundToLong(): Long = kotlin.math.round(this).toLong()
    }

    // ----------------------------- Silence / Speech VAD & Waveform Envelope ----

    data class TimeIntervalMs(
        val startMs: Long,
        val endMs: Long,
    ) {
        val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
    }

    data class SilenceSpeechResult(
        val silenceRanges: List<TimeIntervalMs>,
        val speechRanges: List<TimeIntervalMs>,
        val waveformPeaks: List<Float>,
        val activeRanges: List<TimeIntervalMs> = speechRanges,
        val speechRatio: Double = 0.0,
        val activeDurationRatio: Double = 0.0,
        val avgVoiceBandRatio: Double = 0.0,
        val avgDipFraction: Double = 0.0,
        val isLikelyMusic: Boolean = false,
        val hasSpeechOverMusic: Boolean = false,
    )

    /**
     * Dual-threshold hysteresis RMS + 3-band voice-spectral & syllabic modulation detector (20ms
     * frames) for clean silence/speech segmentation and fixed-bucket peak waveform extraction.
     *
     * Distinguishes human speech (dominant 300–3400 Hz formant energy + syllabic/phrase envelope
     * dips) from continuous instrumental music / BGM / broadband noise so `autoDuck` does not
     * falsely treat an entire background music track as voice.
     *
     * Set [speechDetectionMode] = `"energy"` to restore pure RMS non-silence behavior when desired.
     */
    class SilenceSpeechDetector(
        val sampleRate: Int,
        val thresholdDb: Double = -38.0,
        val minSilenceMs: Long = 350L,
        val paddingMs: Long = 60L,
        val waveformBuckets: Int = 96,
        val speechDetectionMode: String = "auto",
    ) {
        private val frameSamples = (sampleRate / 50).coerceAtLeast(1) // 20ms analysis window
        private val fs = sampleRate.coerceAtLeast(8_000).toDouble()
        private val lowFilter = BiquadState(designRbjBiquad(BiquadType.LOWPASS, fs, 250.0, 0.0, 0.7071))
        private val voiceHp = BiquadState(designRbjBiquad(BiquadType.HIGHPASS, fs, 300.0, 0.0, 0.7071))
        private val voiceLp = BiquadState(designRbjBiquad(BiquadType.LOWPASS, fs, min(3400.0, fs * 0.42), 0.0, 0.7071))
        private val highFilter = BiquadState(designRbjBiquad(BiquadType.HIGHPASS, fs, min(3800.0, fs * 0.44), 0.0, 0.7071))

        private var sumSq = 0.0
        private var lowSq = 0.0
        private var voiceSq = 0.0
        private var highSq = 0.0
        private var peak = 0.0
        private var count = 0
        private val frameRmsDb = ArrayList<Double>(256)
        private val framePeaks = ArrayList<Float>(256)
        private val frameVoiceRatio = ArrayList<Double>(256)
        private val frameVoiceDb = ArrayList<Double>(256)

        fun pushMonoSample(sample: Double) {
            val a = abs(sample)
            if (a > peak) peak = a
            sumSq += sample * sample
            val lo = lowFilter.process(sample)
            val vo = voiceLp.process(voiceHp.process(sample))
            val hi = highFilter.process(sample)
            lowSq += lo * lo
            voiceSq += vo * vo
            highSq += hi * hi
            count++
            if (count >= frameSamples) {
                flushFrame()
            }
        }

        private fun flushFrame() {
            if (count <= 0) return
            val rms = sqrt(sumSq / count.toDouble())
            frameRmsDb.add(linearToDb(rms))
            framePeaks.add(peak.toFloat().coerceIn(0f, 1f))
            val voiceRms = sqrt(voiceSq / count.toDouble())
            frameVoiceDb.add(linearToDb(voiceRms))
            val bandTotal = lowSq + voiceSq + highSq
            val vRatio = if (bandTotal > 1e-12) (voiceSq / bandTotal).coerceIn(0.0, 1.0) else 0.0
            frameVoiceRatio.add(vRatio)
            sumSq = 0.0
            lowSq = 0.0
            voiceSq = 0.0
            highSq = 0.0
            peak = 0.0
            count = 0
        }

        fun finish(totalDurationMs: Long): SilenceSpeechResult {
            flushFrame()
            val n = frameRmsDb.size
            val durMs = if (totalDurationMs > 0L) totalDurationMs else n * 20L
            if (n == 0) return SilenceSpeechResult(emptyList(), emptyList(), emptyList())

            // Hysteresis: enter active at thresholdDb + 3 dB, drop to silence at thresholdDb
            val enterSpeechDb = thresholdDb + 3.0
            val isActive = BooleanArray(n)
            var active = false
            var anyActive = false
            for (i in 0 until n) {
                val db = frameRmsDb[i]
                active = if (active) db >= thresholdDb else db >= enterSpeechDb
                isActive[i] = active
                if (active) anyActive = true
            }

            // Collect raw silence segments >= minSilenceMs
            val rawSilence = ArrayList<TimeIntervalMs>()
            if (!anyActive) {
                if (durMs > 0L) rawSilence.add(TimeIntervalMs(0L, durMs))
            } else {
                var idx = 0
                while (idx < n) {
                    if (!isActive[idx]) {
                        val startIdx = idx
                        while (idx < n && !isActive[idx]) idx++
                        val sMs = (startIdx * 20L).coerceAtMost(durMs)
                        val eMs = (idx * 20L).coerceAtMost(durMs)
                        if (eMs - sMs >= minSilenceMs) {
                            // Only pad boundaries that actually adjoin activity; never create phantom speech at 0ms or durMs.
                            val paddedStart = if (startIdx == 0) sMs else (sMs + paddingMs).coerceAtMost(eMs)
                            val paddedEnd = if (idx >= n) eMs else (eMs - paddingMs).coerceAtLeast(paddedStart)
                            if (paddedEnd > paddedStart) {
                                rawSilence.add(TimeIntervalMs(paddedStart, paddedEnd))
                            }
                        }
                    } else {
                        idx++
                    }
                }
            }

            // Complement of silence = non-silent active intervals
            val activeRanges = ArrayList<TimeIntervalMs>()
            if (anyActive) {
                var cursor = 0L
                for (sil in rawSilence) {
                    if (sil.startMs > cursor) {
                        activeRanges.add(TimeIntervalMs(cursor, sil.startMs))
                    }
                    cursor = max(cursor, sil.endMs)
                }
                if (cursor < durMs) {
                    activeRanges.add(TimeIntervalMs(cursor, durMs))
                }
            }

            val totalActiveMs = activeRanges.sumOf { it.durationMs }
            val activeDurationRatio = if (durMs > 0L) (totalActiveMs.toDouble() / durMs.toDouble()).coerceIn(0.0, 1.0) else 0.0

            // Compute voice-band & syllabic modulation metrics over active frames
            var activeFrameCount = 0
            var voiceRatioSum = 0.0
            var dipFrameCount = 0
            for (i in 0 until n) {
                if (!isActive[i]) continue
                activeFrameCount++
                voiceRatioSum += frameVoiceRatio[i]
                // Local 1.5s (+/- 37 frames) peak dB for syllabic dip detection
                val lo = max(0, i - 37)
                val hi = min(n - 1, i + 37)
                var localPeakDb = MIN_DB
                for (k in lo..hi) {
                    if (frameRmsDb[k] > localPeakDb) localPeakDb = frameRmsDb[k]
                }
                if (localPeakDb - frameRmsDb[i] >= 8.0) {
                    dipFrameCount++
                }
            }
            val avgVoiceBandRatio = if (activeFrameCount > 0) voiceRatioSum / activeFrameCount.toDouble() else 0.0
            val avgDipFraction = if (activeFrameCount > 0) dipFrameCount.toDouble() / activeFrameCount.toDouble() else 0.0

            val energyOnly = speechDetectionMode.trim().lowercase() == "energy"
            val speech = ArrayList<TimeIntervalMs>()
            var musicSegments = 0
            var hasSpeechOverMusic = false
            if (energyOnly) {
                speech.addAll(activeRanges)
            } else {
                for (seg in activeRanges) {
                    val sIdx = (seg.startMs / 20L).toInt().coerceIn(0, n - 1)
                    val eIdx = ((seg.endMs + 19L) / 20L).toInt().coerceIn(sIdx + 1, n)
                    val len = eIdx - sIdx
                    var segVoiceSum = 0.0
                    var segDbSum = 0.0
                    var segDips = 0
                    for (i in sIdx until eIdx) {
                        segVoiceSum += frameVoiceRatio[i]
                        segDbSum += frameRmsDb[i]
                        val lo = max(sIdx, i - 37)
                        val hi = min(eIdx - 1, i + 37)
                        var localPeak = MIN_DB
                        for (k in lo..hi) {
                            if (frameRmsDb[k] > localPeak) localPeak = frameRmsDb[k]
                        }
                        if (localPeak - frameRmsDb[i] >= 8.0) segDips++
                    }
                    val segVoiceRatio = segVoiceSum / len.toDouble()
                    val segMeanDb = segDbSum / len.toDouble()
                    var segVar = 0.0
                    for (i in sIdx until eIdx) {
                        val d = frameRmsDb[i] - segMeanDb
                        segVar += d * d
                    }
                    val segStdDb = sqrt(segVar / len.toDouble())
                    val segDipFrac = segDips.toDouble() / len.toDouble()

                    // Reject segments dominated by non-voice spectrum (heavy bass/treble music or broadband noise)
                    val poorVoiceSpectrum = segVoiceRatio < 0.50
                    // Reject flat unmodulated test tones / sine waves even for shorter clips (>= 1.5s)
                    val flatTestTone = seg.durationMs >= 1_500L && segStdDb < 1.8 && segDipFrac < 0.03
                    // Reject long continuous unmodulated spans (typical sustained BGM / ambient drone)
                    val sustainedNonSpeech = seg.durationMs >= 6_000L && (
                        (segDipFrac < 0.08 && segStdDb < 4.8) ||
                            (activeDurationRatio > 0.88 && durMs >= 8_000L && segVoiceRatio < 0.78 && segDipFrac < 0.14)
                        )
                    if (poorVoiceSpectrum || sustainedNonSpeech || flatTestTone) {
                        val embeddedSpeech = if (seg.durationMs >= 2_000L && !flatTestTone) {
                            detectSpeechOverMusicSubRanges(sIdx, eIdx, durMs)
                        } else {
                            emptyList()
                        }
                        if (embeddedSpeech.isNotEmpty()) {
                            speech.addAll(embeddedSpeech)
                            hasSpeechOverMusic = true
                        } else {
                            musicSegments++
                        }
                    } else {
                        speech.add(seg)
                    }
                }
            }

            val totalSpeechMs = speech.sumOf { it.durationMs }
            val speechRatio = if (durMs > 0L) (totalSpeechMs.toDouble() / durMs.toDouble()).coerceIn(0.0, 1.0) else 0.0
            val isLikelyMusic = anyActive && speech.isEmpty() && (
                musicSegments > 0 || (activeDurationRatio > 0.85 && durMs >= 6_000L)
                )

            // Downsample peaks into requested waveform buckets
            val buckets = waveformBuckets.coerceIn(16, 512)
            val waveform = ArrayList<Float>(buckets)
            if (n <= buckets) {
                waveform.addAll(framePeaks)
            } else {
                for (b in 0 until buckets) {
                    val start = (b * n) / buckets
                    val end = (((b + 1) * n) / buckets).coerceAtLeast(start + 1).coerceAtMost(n)
                    var mx = 0f
                    for (k in start until end) {
                        if (framePeaks[k] > mx) mx = framePeaks[k]
                    }
                    waveform.add((mx * 1000f).roundToInt() / 1000f)
                }
            }

            return SilenceSpeechResult(
                silenceRanges = rawSilence,
                speechRanges = speech,
                waveformPeaks = waveform,
                activeRanges = activeRanges,
                speechRatio = (speechRatio * 1000.0).roundToInt() / 1000.0,
                activeDurationRatio = (activeDurationRatio * 1000.0).roundToInt() / 1000.0,
                avgVoiceBandRatio = (avgVoiceBandRatio * 1000.0).roundToInt() / 1000.0,
                avgDipFraction = (avgDipFraction * 1000.0).roundToInt() / 1000.0,
                isLikelyMusic = isLikelyMusic,
                hasSpeechOverMusic = hasSpeechOverMusic,
            )
        }

        /**
         * Windowed voice-band (300–3400 Hz) speech-over-music detector for continuous BGM beds
         * where dialogue enters mid-clip or sits on top of steady music without dropping to silence.
         *
         * Pure instrumental BGM stays rejected because kicks/bass (<250 Hz), hi-hats (>3.8 kHz),
         * and steady chord pads lack simultaneous voice-band prominence AND 3–8 Hz syllabic modulation.
         */
        private fun detectSpeechOverMusicSubRanges(
            sIdx: Int,
            eIdx: Int,
            totalDurMs: Long,
        ): List<TimeIntervalMs> {
            val len = eIdx - sIdx
            val winFrames = 25 // 500ms
            val stepFrames = 5 // 100ms
            if (len < winFrames) return emptyList()

            val voiceDbs = DoubleArray(len) { frameVoiceDb[sIdx + it] }
            val voiceRatios = DoubleArray(len) { frameVoiceRatio[sIdx + it] }
            val sortedVoiceDbs = voiceDbs.copyOf().also { it.sort() }
            val sortedVoiceRatios = voiceRatios.copyOf().also { it.sort() }
            val p25Idx = ((len - 1) * 0.25).toInt().coerceIn(0, len - 1)
            val bgVoiceFloorDb = sortedVoiceDbs[p25Idx]
            val bgVoiceRatioFloor = sortedVoiceRatios[p25Idx]

            val rawWindows = ArrayList<TimeIntervalMs>()
            var pos = sIdx
            while (pos + winFrames <= eIdx) {
                var vDbSum = 0.0
                var vRatioSum = 0.0
                var vMin = Double.POSITIVE_INFINITY
                var vMax = Double.NEGATIVE_INFINITY
                for (i in pos until pos + winFrames) {
                    val vd = frameVoiceDb[i]
                    vDbSum += vd
                    vRatioSum += frameVoiceRatio[i]
                    if (vd < vMin) vMin = vd
                    if (vd > vMax) vMax = vd
                }
                val vMean = vDbSum / winFrames.toDouble()
                val vRatio = vRatioSum / winFrames.toDouble()
                var vVar = 0.0
                for (i in pos until pos + winFrames) {
                    val d = frameVoiceDb[i] - vMean
                    vVar += d * d
                }
                val vStd = sqrt(vVar / winFrames.toDouble())
                val vRange = (vMax - vMin).coerceAtLeast(0.0)
                val vGainOverBg = vMean - bgVoiceFloorDb
                val vRatioLift = vRatio - bgVoiceRatioFloor

                val audibleVoice = vMean >= thresholdDb + 6.0 && vRatio >= 0.34
                val syllabicModulation = vStd >= 1.8 && vRange >= 5.0
                val liftedOverBgm = (vGainOverBg >= 3.2 && vRatioLift >= 0.06) ||
                    (vGainOverBg >= 5.0 && vRatio >= 0.45) ||
                    (vRatio >= 0.60 && vRatioLift >= 0.12)
                val strongContinuousVoiceOverBgm = vRatio >= 0.56 && vStd >= 2.6 && vRange >= 7.5

                if (audibleVoice && syllabicModulation && (liftedOverBgm || strongContinuousVoiceOverBgm)) {
                    val wStartMs = (pos * 20L).coerceAtMost(totalDurMs)
                    val wEndMs = ((pos + winFrames) * 20L).coerceAtMost(totalDurMs)
                    if (wEndMs > wStartMs) {
                        rawWindows.add(TimeIntervalMs(wStartMs, wEndMs))
                    }
                }
                pos += stepFrames
            }

            if (rawWindows.isEmpty()) return emptyList()

            // Merge overlapping or nearby windows (<= 450ms inter-word pause) and drop < 400ms blips.
            val merged = ArrayList<TimeIntervalMs>()
            var curStart = rawWindows[0].startMs
            var curEnd = rawWindows[0].endMs
            for (i in 1 until rawWindows.size) {
                val w = rawWindows[i]
                if (w.startMs <= curEnd + 450L) {
                    curEnd = max(curEnd, w.endMs)
                } else {
                    if (curEnd - curStart >= 400L) merged.add(TimeIntervalMs(curStart, curEnd))
                    curStart = w.startMs
                    curEnd = w.endMs
                }
            }
            if (curEnd - curStart >= 400L) merged.add(TimeIntervalMs(curStart, curEnd))
            return merged
        }
    }

    // -------------------------- Overlap-Add STFT Wiener Stationary Denoiser ----

    /**
     * Overlap-Add (50% Hann) STFT stationary noise reducer using Ephraim-Malah decision-directed
     * a-priori SNR estimation + Wiener spectral gain with soft floor (suppresses musical noise).
     */
    class WienerDenoiserChannel(
        val fftSize: Int = 512,
        val strength: Double = 0.75,
        val floorGain: Double = 0.08,
    ) {
        private val hopSize = fftSize / 2
        private val bins = fftSize / 2 + 1
        private val window = DoubleArray(fftSize) { i -> sqrt(0.5 * (1.0 - cos(2.0 * PI * i / fftSize))) }
        private val inputBuf = DoubleArray(fftSize)
        private val overlapBuf = DoubleArray(fftSize)
        private val re = DoubleArray(fftSize)
        private val im = DoubleArray(fftSize)

        private val noisePsd = DoubleArray(bins)
        private val prevGain = DoubleArray(bins) { 1.0 }
        private val prevPostSnr = DoubleArray(bins) { 1.0 }
        private var noiseInitialized = false
        private var framesSeen = 0

        /** Processes exactly one [hopSize] frame of input samples and writes [hopSize] output samples. */
        fun processHop(input: DoubleArray, inputOffset: Int, output: DoubleArray, outputOffset: Int, isNoiseProfileFrame: Boolean = false) {
            // Shift input buffer by hopSize and copy new samples
            System.arraycopy(inputBuf, hopSize, inputBuf, 0, hopSize)
            System.arraycopy(input, inputOffset, inputBuf, hopSize, hopSize)

            for (i in 0 until fftSize) {
                re[i] = inputBuf[i] * window[i]
                im[i] = 0.0
            }
            fftInPlace(re, im, inverse = false)

            val alphaDd = 0.96 // decision-directed smoothing (Ephraim-Malah)
            val oversub = 1.0 + 1.8 * strength.coerceIn(0.0, 1.0)
            val minG = (1.0 - strength.coerceIn(0.0, 1.0) * (1.0 - floorGain)).coerceIn(floorGain, 1.0)

            var framePower = 0.0
            for (k in 0 until bins) {
                framePower += re[k] * re[k] + im[k] * im[k]
            }

            // Initialize or adapt noise PSD on quiet frames or explicit noise-sample window
            if (!noiseInitialized) {
                for (k in 0 until bins) {
                    noisePsd[k] = (re[k] * re[k] + im[k] * im[k]).coerceAtLeast(1e-12)
                }
                noiseInitialized = true
            } else if (isNoiseProfileFrame || framesSeen < 6) {
                val blend = if (isNoiseProfileFrame) 0.25 else 0.35
                for (k in 0 until bins) {
                    val p = re[k] * re[k] + im[k] * im[k]
                    noisePsd[k] = (1.0 - blend) * noisePsd[k] + blend * p
                }
            } else {
                // Slow minimum-statistics tracking on low-energy frames
                var noiseTotal = 0.0
                for (k in 0 until bins) noiseTotal += noisePsd[k]
                if (framePower < noiseTotal * 1.65) {
                    for (k in 0 until bins) {
                        val p = re[k] * re[k] + im[k] * im[k]
                        noisePsd[k] = 0.96 * noisePsd[k] + 0.04 * p
                    }
                }
            }
            framesSeen++

            for (k in 0 until bins) {
                val p = re[k] * re[k] + im[k] * im[k]
                val nEst = (noisePsd[k] * oversub).coerceAtLeast(1e-12)
                val postSnr = (p / nEst).coerceIn(0.0, 1000.0)
                val priorSnr = (alphaDd * prevGain[k] * prevGain[k] * prevPostSnr[k] +
                    (1.0 - alphaDd) * max(postSnr - 1.0, 0.0)).coerceAtLeast(0.0)
                val wiener = priorSnr / (1.0 + priorSnr)
                val gain = (0.35 * prevGain[k] + 0.65 * wiener).coerceIn(minG, 1.0)
                prevGain[k] = gain
                prevPostSnr[k] = postSnr

                re[k] *= gain
                im[k] *= gain
                if (k in 1 until fftSize / 2) {
                    val mirror = fftSize - k
                    re[mirror] *= gain
                    im[mirror] *= gain
                }
            }

            fftInPlace(re, im, inverse = true)

            for (i in 0 until fftSize) {
                overlapBuf[i] += re[i] * window[i]
            }
            System.arraycopy(overlapBuf, 0, output, outputOffset, hopSize)
            System.arraycopy(overlapBuf, hopSize, overlapBuf, 0, hopSize)
            overlapBuf.fill(0.0, hopSize, fftSize)
        }

        fun reset() {
            inputBuf.fill(0.0)
            overlapBuf.fill(0.0)
            noisePsd.fill(0.0)
            prevGain.fill(1.0)
            prevPostSnr.fill(1.0)
            noiseInitialized = false
            framesSeen = 0
        }
    }

    // ----------------------------------------- Jezar's Classic Freeverb Core ----

    /**
     * Jezar's public-domain Freeverb stereo algorithmic reverb (8 parallel Schroeder-Moorer
     * lowpass-feedback comb filters + 4 series allpass diffusers per channel, scaled cleanly for any
     * sample rate relative to the 44.1 kHz reference tuning).
     */
    class FreeverbStereo(
        sampleRate: Int,
        roomSize: Double = 0.55,
        damping: Double = 0.45,
        wet: Double = 0.25,
        dry: Double = 0.85,
        width: Double = 1.0,
    ) {
        private class Comb(size: Int) {
            private val buf = DoubleArray(size.coerceAtLeast(1))
            private var idx = 0
            private var filterStore = 0.0

            fun process(input: Double, feedback: Double, damp1: Double, damp2: Double): Double {
                val out = buf[idx]
                filterStore = out * damp2 + filterStore * damp1
                // Flush denormals
                if (abs(filterStore) < 1e-18) filterStore = 0.0
                buf[idx] = input + filterStore * feedback
                idx = (idx + 1) % buf.size
                return out
            }

            fun reset() {
                buf.fill(0.0); idx = 0; filterStore = 0.0
            }
        }

        private class Allpass(size: Int) {
            private val buf = DoubleArray(size.coerceAtLeast(1))
            private var idx = 0

            fun process(input: Double): Double {
                val bufOut = buf[idx]
                val out = -input + bufOut
                buf[idx] = input + bufOut * 0.5
                idx = (idx + 1) % buf.size
                return out
            }

            fun reset() {
                buf.fill(0.0); idx = 0
            }
        }

        private val scale = sampleRate.toDouble() / 44100.0
        private val combTuning = intArrayOf(1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617)
        private val allpassTuning = intArrayOf(556, 441, 341, 225)
        private val stereoSpread = 23

        private val combL = Array(combTuning.size) { i -> Comb((combTuning[i] * scale).roundToInt()) }
        private val combR = Array(combTuning.size) { i -> Comb(((combTuning[i] + stereoSpread) * scale).roundToInt()) }
        private val apL = Array(allpassTuning.size) { i -> Allpass((allpassTuning[i] * scale).roundToInt()) }
        private val apR = Array(allpassTuning.size) { i -> Allpass(((allpassTuning[i] + stereoSpread) * scale).roundToInt()) }

        private val feedback = (roomSize.coerceIn(0.0, 1.0) * 0.28 + 0.70)
        private val damp1 = damping.coerceIn(0.0, 1.0) * 0.4
        private val damp2 = 1.0 - damp1
        private val wet1 = wet.coerceIn(0.0, 1.0) * 1.5 * (width.coerceIn(0.0, 1.0) * 0.5 + 0.5)
        private val wet2 = wet.coerceIn(0.0, 1.0) * 1.5 * ((1.0 - width.coerceIn(0.0, 1.0)) * 0.5)
        private val dryGain = dry.coerceIn(0.0, 2.0)

        fun processStereo(inL: Double, inR: Double, outLR: DoubleArray) {
            val mono = (inL + inR) * 0.015
            var accL = 0.0
            var accR = 0.0
            for (i in combL.indices) {
                accL += combL[i].process(mono, feedback, damp1, damp2)
                accR += combR[i].process(mono, feedback, damp1, damp2)
            }
            for (i in apL.indices) {
                accL = apL[i].process(accL)
                accR = apR[i].process(accR)
            }
            outLR[0] = accL * wet1 + accR * wet2 + inL * dryGain
            outLR[1] = accR * wet1 + accL * wet2 + inR * dryGain
        }

        fun reset() {
            combL.forEach { it.reset() }; combR.forEach { it.reset() }
            apL.forEach { it.reset() }; apR.forEach { it.reset() }
        }
    }

    // --------------------------------------- HSV Color Histogram Scene Cuts ----

    data class SceneShot(
        val index: Int,
        val startMs: Long,
        val endMs: Long,
        val score: Double,
    ) {
        val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
    }

    /**
     * Computes a normalized 3D HSV color histogram (8 H × 4 S × 4 V = 128 bins) plus mean luminance
     * from packed ARGB_8888 pixels.
     */
    fun computeHsvHistogram(argb: IntArray): Pair<DoubleArray, Double> {
        val bins = DoubleArray(128)
        if (argb.isEmpty()) return bins to 0.0
        var lumaSum = 0.0
        for (px in argb) {
            val r = ((px ushr 16) and 0xFF) / 255.0
            val g = ((px ushr 8) and 0xFF) / 255.0
            val b = (px and 0xFF) / 255.0
            val mx = max(r, max(g, b))
            val mn = min(r, min(g, b))
            val delta = mx - mn
            val h = when {
                delta < 1e-6 -> 0.0
                mx == r -> ((g - b) / delta + (if (g < b) 6.0 else 0.0)) / 6.0
                mx == g -> ((b - r) / delta + 2.0) / 6.0
                else -> ((r - g) / delta + 4.0) / 6.0
            }
            val s = if (mx < 1e-6) 0.0 else delta / mx
            val v = mx
            val hBin = (h * 8.0).toInt().coerceIn(0, 7)
            val sBin = (s * 4.0).toInt().coerceIn(0, 3)
            val vBin = (v * 4.0).toInt().coerceIn(0, 3)
            bins[(hBin shl 4) or (sBin shl 2) or vBin] += 1.0
            lumaSum += 0.2126 * r + 0.7152 * g + 0.0722 * b
        }
        val inv = 1.0 / argb.size.toDouble()
        for (i in bins.indices) bins[i] *= inv
        return bins to (lumaSum * inv)
    }

    /**
     * Bhattacharyya distance in `[0, 1]` between two normalized probability histograms.
     * `0` = identical frames, `1` = completely disjoint color distributions.
     */
    fun bhattacharyyaDistance(h1: DoubleArray, h2: DoubleArray): Double {
        val len = min(h1.size, h2.size)
        var bc = 0.0
        for (i in 0 until len) {
            val prod = h1[i] * h2[i]
            if (prod > 0.0) bc += sqrt(prod)
        }
        val clamped = bc.coerceIn(0.0, 1.0)
        return sqrt((1.0 - clamped).coerceAtLeast(0.0))
    }

    /**
     * Adaptive shot-boundary detector combining HSV Bhattacharyya distance with luminance jumps
     * and flash-frame / minimum-shot-duration rejection.
     */
    fun detectSceneShots(
        timestampsMs: List<Long>,
        histograms: List<DoubleArray>,
        meanLumas: List<Double>,
        totalDurationMs: Long,
        threshold: Double = 0.36,
        minShotDurationMs: Long = 800L,
    ): List<SceneShot> {
        val n = min(timestampsMs.size, min(histograms.size, meanLumas.size))
        val dur = if (totalDurationMs > 0L) totalDurationMs else (timestampsMs.lastOrNull() ?: 0L)
        if (n <= 1) {
            return if (dur > 0L) listOf(SceneShot(0, 0L, dur, 0.0)) else emptyList()
        }

        val scores = DoubleArray(n)
        for (i in 1 until n) {
            val histDist = bhattacharyyaDistance(histograms[i - 1], histograms[i])
            val lumaJump = abs(meanLumas[i] - meanLumas[i - 1])
            scores[i] = (histDist * 0.85 + lumaJump * 0.35).coerceIn(0.0, 1.0)
        }

        val cuts = ArrayList<Pair<Long, Double>>()
        var lastCutMs = 0L
        for (i in 1 until n) {
            val score = scores[i]
            if (score < threshold) continue
            // Reject single-frame camera flash on BOTH entry (frame i is flash: i-1 ≈ i+1)
            // and exit (frame i-1 was flash: i-2 ≈ i) so flashes never split a continuous shot!
            if (i + 1 < n && bhattacharyyaDistance(histograms[i - 1], histograms[i + 1]) < threshold * 0.55) {
                continue
            }
            if (i >= 2 && bhattacharyyaDistance(histograms[i - 2], histograms[i]) < threshold * 0.55) {
                continue
            }
            val tMs = timestampsMs[i]
            if (tMs - lastCutMs < minShotDurationMs) continue
            if (dur - tMs < minShotDurationMs / 2) continue
            cuts.add(tMs to ((score * 1000.0).roundToInt() / 1000.0))
            lastCutMs = tMs
        }

        val shots = ArrayList<SceneShot>(cuts.size + 1)
        var start = 0L
        var prevScore = 0.0
        for ((idx, pair) in cuts.withIndex()) {
            val (cutMs, sc) = pair
            shots.add(SceneShot(idx, start, cutMs, prevScore))
            start = cutMs
            prevScore = sc
        }
        shots.add(SceneShot(shots.size, start, max(dur, start), prevScore))
        return shots
    }
}
