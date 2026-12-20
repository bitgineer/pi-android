package app.pi.ui.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Immutable

/**
 * The app's one motion vocabulary.
 *
 * ## Why a token object and not inline specs
 *
 * Before this file, the same gesture was spelled three ways in three files: a
 * press was `spring(NoBouncy, StiffnessHigh)` in `PiControls`, `spring(0.86f,
 * StiffnessMedium)` in `PiDialog` and a raw `tween(150)` in a chip. Three
 * spellings of "press" is three different feels, and the user feels the
 * difference even when they cannot name it. Motion is a *material* like colour
 * and type: one value per role, referenced everywhere.
 *
 * ## The shape of the vocabulary
 *
 * Springs, not curves, for everything the finger causes (press, toggle, sheet,
 * dialog, thumb): a spring is interruptible and velocity-preserving, so a
 * second tap during the first animation continues from where the surface is
 * instead of restarting — that is the whole difference between "smooth" and
 * "animated". Curves (tween + easing) are kept for what the finger does *not*
 * cause: a colour cross-fade, a shimmer, a scrim fade.
 *
 * The stiffness ladder is the feel ladder: [press] is the stiffest (a 60 ms
 * acknowledgement that must never lag the finger), [snap] is what a menu or a
 * segmented thumb uses, [quick] is a state change the eye should follow, and
 * [emphasized] / [gentle] are for large surfaces that travel a long way.
 */
@Immutable
object PiMotion {

    // ------------------------------------------------------------------ springs

    /** Press acknowledgement: stiff, critically damped, zero overshoot. */
    fun <T> press(): SpringSpec<T> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessHigh,
    )

    /** Small surfaces that appear in place (menu, segmented thumb, chip). */
    fun <T> snap(): SpringSpec<T> = spring(dampingRatio = 0.86f, stiffness = 900f)

    /** A state change the eye should be able to follow (toggle, selection). */
    fun <T> quick(): SpringSpec<T> = spring(dampingRatio = 0.88f, stiffness = 620f)

    /** Default for anything that travels: sheets, dialogs, card expansion. */
    fun <T> standard(): SpringSpec<T> = spring(dampingRatio = 0.9f, stiffness = 420f)

    /** Large, expressive travel (a full-height sheet, a hero number). */
    fun <T> emphasized(): SpringSpec<T> = spring(dampingRatio = 0.78f, stiffness = 320f)

    /** Slow settle that must not bounce (a cancelled drag returning to rest). */
    fun <T> gentle(): SpringSpec<T> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow,
    )

    // ----------------------------------------------------------------- durations

    /** A colour or alpha cross-fade that must read as instant. */
    const val durationFast: Int = 110

    /** The default cross-fade (selection, highlight, hairline). */
    const val durationQuick: Int = 170

    /** Content that appears or is replaced (a panel, a card body). */
    const val durationStandard: Int = 240

    /** Scrims and other full-screen washes. */
    const val durationSlow: Int = 360

    // ------------------------------------------------------------------- easings

    /** M3 "emphasized": the default curve for a tween that should feel physical. */
    val emphasized: Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

    /** Entering content: fast out of the gate, long soft landing. */
    val decelerate: Easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)

    /** Leaving content: slow start, quick exit — it must be gone before it is missed. */
    val accelerate: Easing = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

    fun <T> tweenFast(): FiniteAnimationSpec<T> = tween(durationFast, easing = emphasized)
    fun <T> tweenQuick(): FiniteAnimationSpec<T> = tween(durationQuick, easing = emphasized)
    fun <T> tweenStandard(): FiniteAnimationSpec<T> = tween(durationStandard, easing = emphasized)
    fun <T> tweenSlow(): FiniteAnimationSpec<T> = tween(durationSlow, easing = emphasized)

    // -------------------------------------------------------------- press scales

    /** Buttons and chips: clearly felt, never wobbly. */
    const val pressScale: Float = 0.965f

    /** Rows and cards: a breath, not a bounce — the content must not shift under the finger. */
    const val pressScaleSubtle: Float = 0.985f

    /** Icon buttons and toggles: the glyph is small, so the scale has to be larger to read. */
    const val pressScaleStrong: Float = 0.92f
}
