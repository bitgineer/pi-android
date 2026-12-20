package app.pi.ui.theme

import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Unified flagship navigation & predictive-back motion primitives.
 *
 * - **Spatial depth transitions**: Forward navigation slides & scales the new
 *   destination on top (`zIndex = 1f`) while the previous screen recedes slightly;
 *   backward navigation peels the leaving screen off on top (`zIndex = 0f` for
 *   target) with gentle scale-down + crisp decelerated exit while the underlying
 *   screen breathes smoothly back to `1.0f`.
 * - **Finger-tracking Predictive Back**: Edge-aware translation, subtle scale-down
 *   (`1.0f -> 0.925f`), dynamic rounded-corner morphing (`0dp -> 24dp`), elevation
 *   lift, and smooth spring recovery on gesture cancel.
 */
object PiNavTransition {

    fun horizontal(forward: Boolean): ContentTransform {
        val slideSpec = PiMotion.standard<IntOffset>()
        val scaleSpec = PiMotion.standard<Float>()
        return if (forward) {
            (
                slideInHorizontally(slideSpec) { (it * 0.22f).toInt() } +
                    scaleIn(scaleSpec, initialScale = 0.985f) +
                    fadeIn(tween(durationMillis = 210, easing = PiMotion.decelerate))
                )
                .togetherWith(
                    slideOutHorizontally(slideSpec) { -(it * 0.08f).toInt() } +
                        scaleOut(scaleSpec, targetScale = 0.965f) +
                        fadeOut(tween(durationMillis = 150, easing = PiMotion.accelerate)),
                )
                .apply { targetContentZIndex = 1f }
        } else {
            (
                slideInHorizontally(slideSpec) { -(it * 0.08f).toInt() } +
                    scaleIn(scaleSpec, initialScale = 0.965f) +
                    fadeIn(tween(durationMillis = 200, easing = PiMotion.decelerate))
                )
                .togetherWith(
                    slideOutHorizontally(slideSpec) { (it * 0.26f).toInt() } +
                        scaleOut(scaleSpec, targetScale = 0.945f) +
                        fadeOut(tween(durationMillis = 145, easing = PiMotion.accelerate)),
                )
                .apply { targetContentZIndex = 0f }
        }
    }

    /**
     * Dual-page finger-tracking Predictive Back transition for Navigation 3 `NavDisplay`
     * (`SeekableTransitionState`): the leaving top screen peels smoothly off with scale-down
     * while the real underlying previous screen simultaneously glides and scales up from behind.
     */
    fun predictivePop(): ContentTransform =
        (
            slideInHorizontally(tween(durationMillis = 260, easing = PiMotion.decelerate)) { -(it * 0.14f).toInt() } +
                scaleIn(tween(durationMillis = 260, easing = PiMotion.decelerate), initialScale = 0.94f) +
                fadeIn(tween(durationMillis = 220, easing = PiMotion.decelerate))
            )
            .togetherWith(
                slideOutHorizontally(tween(durationMillis = 260, easing = PiMotion.emphasized)) { (it * 0.34f).toInt() } +
                    scaleOut(tween(durationMillis = 260, easing = PiMotion.emphasized), targetScale = 0.90f) +
                    fadeOut(tween(durationMillis = 200, easing = PiMotion.accelerate)),
            )
            .apply { targetContentZIndex = 0f }
}

@Stable
class PiPredictiveBackState {
    private val progressAnim = Animatable(0f)
    var swipeEdge: Int by mutableIntStateOf(BackEventCompat.EDGE_LEFT)
        private set

    val progress: Float get() = progressAnim.value

    suspend fun snap(progress: Float, edge: Int) {
        swipeEdge = edge
        progressAnim.snapTo(progress.coerceIn(0f, 1f))
    }

    suspend fun resetImmediate() {
        if (progressAnim.value != 0f) progressAnim.snapTo(0f)
    }

    suspend fun animateBackToRest() {
        progressAnim.animateTo(
            targetValue = 0f,
            animationSpec = PiMotion.gentle(),
        )
    }

    /**
     * Collects a `PredictiveBackHandler` progress flow, updates live gesture state,
     * invokes [onCommit] if completed, or springs smoothly back to rest if cancelled.
     */
    suspend fun handle(
        flow: Flow<BackEventCompat>,
        onCommit: () -> Unit,
    ) {
        try {
            flow.collect { event ->
                snap(event.progress, event.swipeEdge)
            }
            onCommit()
            resetImmediate()
        } catch (ce: CancellationException) {
            throw ce
        }
    }
}

@Composable
fun rememberPiPredictiveBackState(): PiPredictiveBackState = remember { PiPredictiveBackState() }

/**
 * Drop-in Android 14–17 Predictive Back handler bound to a [PiPredictiveBackState]:
 * tracks finger progress continuously, commits [onCommit] on completion, and springs
 * back to rest smoothly when the user cancels the edge swipe.
 */
@Composable
fun PiPredictiveBackHandler(
    enabled: Boolean,
    state: PiPredictiveBackState,
    onCommit: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    PredictiveBackHandler(enabled = enabled) { progress ->
        try {
            state.handle(progress, onCommit = onCommit)
        } catch (_: CancellationException) {
            scope.launch { state.animateBackToRest() }
        }
    }
}

/**
 * Applies smooth, edge-aware predictive-back physical deformation:
 * dynamic corner radius morphing, subtle scale-down, elevation lift, and edge-respecting shift.
 */
fun Modifier.piPredictiveBackTransform(
    state: PiPredictiveBackState,
    vertical: Boolean = false,
): Modifier = graphicsLayer {
    val raw = state.progress
    if (raw <= 0.001f) return@graphicsLayer
    // Ease-out quadratic curve: ultra-responsive initial pull, silky resistance near end.
    val p = 1f - (1f - raw) * (1f - raw)
    val scale = 1f - 0.075f * p
    scaleX = scale
    scaleY = scale
    val fromLeft = state.swipeEdge == BackEventCompat.EDGE_LEFT
    transformOrigin = if (vertical) {
        TransformOrigin(0.5f, 0.5f)
    } else {
        TransformOrigin(if (fromLeft) 0.72f else 0.28f, 0.5f)
    }
    if (vertical) {
        translationY = size.height * 0.09f * p
        translationX = (if (fromLeft) 1f else -1f) * size.width * 0.03f * p
    } else {
        translationX = (if (fromLeft) 1f else -1f) * size.width * 0.085f * p
    }
    shape = RoundedCornerShape((24f * p).dp)
    clip = true
    shadowElevation = (18f * p).dp.toPx()
    alpha = (1f - 0.08f * p).coerceIn(0f, 1f)
}
