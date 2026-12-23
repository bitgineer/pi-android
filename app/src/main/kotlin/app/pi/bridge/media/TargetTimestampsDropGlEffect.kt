package app.pi.bridge.media

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.GlObjectsProvider
import androidx.media3.common.GlTextureInfo
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.PassthroughShaderProgram

/**
 * Pure-JVM stateful matcher used by [TargetTimestampsDropGlEffect] to decide in O(1) whether
 * an incoming monotonically increasing video frame timestamp should be kept for downstream
 * GPU->CPU readback or dropped immediately on the GPU side.
 *
 * Supports two composable modes:
 *  - Discrete target timestamps (`sortedTargetsUs`): keeps the first frame whose PTS reaches
 *    each target timestamp (within [toleranceUs]), advancing past any already-covered targets.
 *  - Periodic interval (`minIntervalUs > 0`): additionally keeps frames at least `minIntervalUs`
 *    apart (used by unified `analyze` to drive both `strip` targets and `scene_cuts` histograms
 *    in a single hardware decode pass).
 */
internal class TargetTimestampMatcher(
    sortedTargetsUs: LongArray,
    private val minIntervalUs: Long = 0L,
    private val toleranceUs: Long = DEFAULT_TOLERANCE_US,
) {
    private val targets: LongArray = sortedTargetsUs.copyOf().also { it.sort() }
    private var cursor: Int = 0
    private var lastIntervalAcceptedUs: Long = Long.MIN_VALUE

    /**
     * Evaluates the next frame PTS. Returns `true` if the frame should be forwarded to downstream
     * `ByteBufferGlEffect`, or `false` to drop immediately without GPU->CPU readback.
     */
    fun shouldKeep(presentationTimeUs: Long): Boolean {
        var matchedTarget = false
        while (cursor < targets.size && presentationTimeUs + toleranceUs >= targets[cursor]) {
            matchedTarget = true
            cursor++
        }
        var matchedInterval = false
        if (minIntervalUs > 0L) {
            if (lastIntervalAcceptedUs == Long.MIN_VALUE ||
                (presentationTimeUs - lastIntervalAcceptedUs) >= (minIntervalUs - INTERVAL_JITTER_US)
            ) {
                matchedInterval = true
                lastIntervalAcceptedUs = presentationTimeUs
            }
        }
        return matchedTarget || matchedInterval
    }

    /** True once every discrete target has been satisfied and no periodic interval is active. */
    fun isExhausted(): Boolean = minIntervalUs <= 0L && cursor >= targets.size

    fun reset() {
        cursor = 0
        lastIntervalAcceptedUs = Long.MIN_VALUE
    }

    companion object {
        const val DEFAULT_TOLERANCE_US = 20_000L
        private const val INTERVAL_JITTER_US = 2_000L
    }
}

/**
 * Zero-copy Media3 [GlEffect] placed directly before `ByteBufferGlEffect` to drop unrequested
 * video frames on the GPU before any FBO downscale or `glReadPixels`/PBO CPU readback occurs.
 *
 * Mirrors Media3's own `SimpleFrameDroppingShaderProgram` contract over [PassthroughShaderProgram]:
 * dropped textures are returned immediately via `inputListener.onInputFrameProcessed()` and
 * `inputListener.onReadyToAcceptInputFrame()`.
 */
@OptIn(UnstableApi::class)
internal class TargetTimestampsDropGlEffect(
    private val sortedTargetsUs: LongArray,
    private val minIntervalUs: Long = 0L,
    private val toleranceUs: Long = TargetTimestampMatcher.DEFAULT_TOLERANCE_US,
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        val matcher = TargetTimestampMatcher(
            sortedTargetsUs = sortedTargetsUs,
            minIntervalUs = minIntervalUs,
            toleranceUs = toleranceUs,
        )
        return object : PassthroughShaderProgram() {
            override fun queueInputFrame(
                glObjectsProvider: GlObjectsProvider,
                inputTexture: GlTextureInfo,
                presentationTimeUs: Long,
            ) {
                if (matcher.shouldKeep(presentationTimeUs)) {
                    super.queueInputFrame(glObjectsProvider, inputTexture, presentationTimeUs)
                } else {
                    inputListener.onInputFrameProcessed(inputTexture)
                    inputListener.onReadyToAcceptInputFrame()
                }
            }

            override fun signalEndOfCurrentInputStream() {
                super.signalEndOfCurrentInputStream()
                matcher.reset()
            }

            override fun flush() {
                super.flush()
                matcher.reset()
            }

            @Throws(VideoFrameProcessingException::class)
            override fun release() {
                super.release()
                matcher.reset()
            }
        }
    }
}
