package app.pi.ui.components

import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.isActive

/**
 * Shared replacement for `rememberInfiniteTransition().animateFloat(...)` on long-lived
 * "working/active" indicators (spinner, streaming/running pulses).
 *
 * Why: an infinite transition writes a new value on every vsync (120 Hz on this device),
 * which invalidates the reading node's layer/draw every frame even for a slow ~800 ms
 * pulse — that is the ~122 fps / ~88%-of-one-core draw loop seen while a turn is active
 * on an otherwise near-static screen (idle/background/screen-off stay at 0, because the
 * existing `active` gates already remove these nodes / stop vsync).
 *
 * This helper keeps the exact same contract the call sites already rely on:
 *  - returns `null` when [active] is false (callers keep their existing gating:
 *    streaming/running only, system animators enabled; leaving composition cancels
 *    the loop via [LaunchedEffect]);
 *  - the returned [State] is meant to be read only in the draw phase
 *    (`Canvas` draw lambda / `graphicsLayer` / `drawBehind`), so a value change
 *    redraws only that leaf node — it never recomposes parents/transcript;
 *  - but the state is written at most once per 33 ms bucket (~30 Hz) instead of
 *    every vsync, so those leaf redraws drop from ~120 fps to ~30 fps.
 *
 * Driver choice: `withFrameNanos` quantisation (variant A of the design) rather than a
 * `delay(33)` + `repeatOnLifecycle(RESUMED)` ticker. `core:designsystem` does not depend
 * on `lifecycle-runtime-compose` (only `:app` does; see `gradle/libs.versions.toml` and
 * the module build files), and no new dependency is added. Quantised `withFrameNanos`
 * needs no lifecycle dep and auto-pauses when there is no vsync at all
 * (background/screen-off), preserving the existing 0-CPU idle behaviour exactly.
 *
 * Animation shape is preserved: [initialValue] -> [targetValue] over [durationMillis]
 * with [easing]; [reverse] = true ping-pongs (RepeatMode.Reverse), false restarts
 * (RepeatMode.Restart, e.g. the spinner's 0->360 sweep).
 */
@Composable
fun rememberThrottledPulseState(
    active: Boolean,
    initialValue: Float,
    targetValue: Float,
    durationMillis: Int,
    easing: Easing = FastOutSlowInEasing,
    reverse: Boolean = true,
): State<Float>? {
    if (!active) return null
    val state = remember { mutableFloatStateOf(initialValue) }
    LaunchedEffect(durationMillis, reverse, easing) {
        var startNanos = -1L
        var lastBucket = -1L
        val durationMs = durationMillis.coerceAtLeast(1).toLong()
        while (isActive) {
            val frameTimeNanos = withFrameNanos { it }
            if (startNanos < 0L) startNanos = frameTimeNanos
            val elapsedMs = (frameTimeNanos - startNanos) / 1_000_000L
            val bucket = elapsedMs / PULSE_BUCKET_MS
            if (bucket != lastBucket) {
                lastBucket = bucket
                val cycleMs = if (reverse) durationMs * 2L else durationMs
                val posMs = if (cycleMs > 0L) elapsedMs % cycleMs else 0L
                val rawFraction = if (reverse) {
                    if (posMs <= durationMs) {
                        posMs.toFloat() / durationMs.toFloat()
                    } else {
                        1f - (posMs - durationMs).toFloat() / durationMs.toFloat()
                    }
                } else {
                    posMs.toFloat() / durationMs.toFloat()
                }
                val eased = easing.transform(rawFraction.coerceIn(0f, 1f))
                state.floatValue = initialValue + (targetValue - initialValue) * eased
            }
        }
    }
    return state
}

/** State-write throttle: 33 ms buckets ≈ 30 fps, independent of the panel vsync rate. */
private const val PULSE_BUCKET_MS = 33L
