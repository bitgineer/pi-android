package app.pi.ui.components

import android.animation.ValueAnimator
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiTheme

/**
 * The scenes an empty state can draw. One enum, so a screen names *what* is empty
 * and never *how* it is drawn.
 */
enum class PiIllustrationScene {
    /** No conversations yet. */
    Sessions,

    /** No project / no files in the workspace. */
    Project,

    /** A search or filter that matched nothing. */
    Search,

    /** No extensions installed. */
    Extensions,

    /** No model configured or signed in. */
    Models,

    /** The network is unreachable. */
    Network,

    /** A capability the app is not allowed to use yet. */
    Permission,

    /** An empty terminal. */
    Terminal,
}

/** The inks a scene is allowed to use, resolved once per composition. */
private class IllusInk(
    val surface: Color,
    val surfaceLow: Color,
    val line: Color,
    val ink: Color,
    val accent: Color,
    val danger: Color,
    val page: Color,
)

/**
 * An illustration-level empty state anchor.
 *
 * ## What "illustration-level" means here
 *
 * The old empty state was a 48dp icon in a rounded box. That is not an
 * illustration, it is a placeholder — it says "nothing here" and nothing else.
 * These scenes have a **composition**: a soft glow behind, a ground line, two or
 * three layered surfaces with real depth, and exactly one accent element that
 * carries the meaning (the missing slot, the cursor, the keyhole). The accent is
 * the only saturated thing in the frame, so the eye lands on the one thing that
 * is actually about the empty state.
 *
 * ## Why it is drawn in code instead of shipped as art
 *
 *  - **Zero payload.** No PNG/WebP per scene per theme; the app already carries
 *    hundreds of megabytes of runtime and this adds none.
 *  - **It follows the theme.** Every ink comes from [PiTheme.palette] and the M3
 *    surface ladder, so all 20+ official Pi JSON themes, light and dark, get a
 *    correct illustration without a second asset.
 *  - **It can move.** The accent breathes; with system animations off it is
 *    simply static.
 *
 * ## Cost
 *
 * One `Canvas`, one draw pass, no child composables and no layout nodes beyond
 * the canvas itself — cheap enough to sit in a list item.
 */
@Composable
fun PiIllustration(
    scene: PiIllustrationScene,
    modifier: Modifier = Modifier,
    width: androidx.compose.ui.unit.Dp = 168.dp,
) {
    val palette = PiTheme.palette
    val scheme = androidx.compose.material3.MaterialTheme.colorScheme
    val ink = remember(palette, scheme) {
        IllusInk(
            surface = scheme.surfaceContainerHigh,
            surfaceLow = scheme.surfaceContainer,
            line = palette.borderMuted,
            ink = palette.muted,
            accent = palette.accent,
            danger = palette.error,
            page = palette.pageBg,
        )
    }

    val animEnabled = remember { ValueAnimator.areAnimatorsEnabled() }
    var entered by remember { mutableStateOf(!animEnabled) }
    LaunchedEffect(Unit) { entered = true }
    val enter by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = PiMotion.standard(),
        label = "pi-illustration-enter",
    )
    val breathe = if (animEnabled) {
        rememberInfiniteTransition(label = "pi-illustration-idle").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2600, easing = PiMotion.emphasized),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "pi-illustration-breathe",
        ).value
    } else {
        0.5f
    }
    val rise = with(LocalDensity.current) { 10.dp.toPx() }

    Box(
        modifier = modifier.width(width).aspectRatio(4f / 3f),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(4f / 3f)
                .graphicsLayer {
                    alpha = enter
                    translationY = (1f - enter) * rise
                    val s = 0.94f + 0.06f * enter
                    scaleX = s
                    scaleY = s
                },
        ) {
            drawGlow(ink)
            when (scene) {
                PiIllustrationScene.Sessions -> drawSessions(ink, breathe)
                PiIllustrationScene.Project -> drawProject(ink, breathe)
                PiIllustrationScene.Search -> drawSearch(ink, breathe)
                PiIllustrationScene.Extensions -> drawExtensions(ink, breathe)
                PiIllustrationScene.Models -> drawModels(ink, breathe)
                PiIllustrationScene.Network -> drawNetwork(ink, breathe)
                PiIllustrationScene.Permission -> drawPermission(ink, breathe)
                PiIllustrationScene.Terminal -> drawTerminal(ink, breathe)
            }
        }
    }
}

// ------------------------------------------------------------------ primitives --

/** A rounded card in fractional coordinates, so every scene scales with the canvas. */
private fun DrawScope.card(
    x: Float,
    y: Float,
    w: Float,
    h: Float,
    ink: IllusInk,
    color: Color = ink.surface,
    radius: Float = 0.06f,
    dashed: Boolean = false,
) {
    val left = x * size.width
    val top = y * size.height
    val wide = w * size.width
    val tall = h * size.height
    val r = radius * size.height
    if (dashed) {
        drawRoundRect(
            color = color,
            topLeft = Offset(left, top),
            size = Size(wide, tall),
            cornerRadius = CornerRadius(r, r),
            style = Stroke(
                width = 0.012f * size.height,
                pathEffect = PathEffect.dashPathEffect(
                    floatArrayOf(0.05f * size.height, 0.04f * size.height),
                ),
            ),
        )
    } else {
        drawRoundRect(
            color = color,
            topLeft = Offset(left, top),
            size = Size(wide, tall),
            cornerRadius = CornerRadius(r, r),
        )
    }
}

/** A text line inside a card: a rounded bar, never a real glyph. */
private fun DrawScope.bar(
    x: Float,
    y: Float,
    w: Float,
    ink: IllusInk,
    color: Color = ink.line,
    thickness: Float = 0.028f,
) {
    val tall = thickness * size.height
    drawRoundRect(
        color = color,
        topLeft = Offset(x * size.width, y * size.height),
        size = Size(w * size.width, tall),
        cornerRadius = CornerRadius(tall / 2f, tall / 2f),
    )
}

private fun DrawScope.dot(
    x: Float,
    y: Float,
    radius: Float,
    color: Color,
) {
    drawCircle(
        color = color,
        radius = radius * size.height,
        center = Offset(x * size.width, y * size.height),
    )
}

private fun DrawScope.stroke(
    x1: Float,
    y1: Float,
    x2: Float,
    y2: Float,
    color: Color,
    thickness: Float = 0.022f,
    dashed: Boolean = false,
) {
    drawLine(
        color = color,
        start = Offset(x1 * size.width, y1 * size.height),
        end = Offset(x2 * size.width, y2 * size.height),
        strokeWidth = thickness * size.height,
        cap = StrokeCap.Round,
        pathEffect = if (dashed) {
            PathEffect.dashPathEffect(floatArrayOf(0.05f * size.height, 0.045f * size.height))
        } else {
            null
        },
    )
}

/** The one soft light behind every scene: it is what makes the frame read as a place. */
private fun DrawScope.drawGlow(ink: IllusInk) {
    val radius = 0.62f * size.height
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(ink.accent.copy(alpha = 0.16f), ink.accent.copy(alpha = 0f)),
            center = Offset(size.width * 0.5f, size.height * 0.46f),
            radius = radius,
        ),
        radius = radius,
        center = Offset(size.width * 0.5f, size.height * 0.46f),
    )
    // The ground: a hairline the composition stands on.
    stroke(0.14f, 0.9f, 0.86f, 0.9f, ink.line.copy(alpha = 0.55f), thickness = 0.012f)
}

// ---------------------------------------------------------------------- scenes --

/** Three stacked bubbles; the newest one is still empty. */
private fun DrawScope.drawSessions(ink: IllusInk, breathe: Float) {
    card(0.14f, 0.18f, 0.46f, 0.2f, ink)
    bar(0.19f, 0.25f, 0.26f, ink)
    bar(0.19f, 0.31f, 0.16f, ink, color = ink.line.copy(alpha = 0.6f))

    card(0.36f, 0.42f, 0.5f, 0.2f, ink, color = ink.surfaceLow)
    bar(0.41f, 0.49f, 0.3f, ink)
    bar(0.41f, 0.55f, 0.18f, ink, color = ink.line.copy(alpha = 0.6f))

    card(0.18f, 0.66f, 0.42f, 0.18f, ink)
    bar(0.23f, 0.73f, 0.2f, ink)

    dot(0.8f, 0.3f, 0.032f, ink.accent.copy(alpha = 0.55f + 0.45f * breathe))
}

/** An open folder with one accent file inside. */
private fun DrawScope.drawProject(ink: IllusInk, breathe: Float) {
    card(0.16f, 0.2f, 0.3f, 0.14f, ink, color = ink.surfaceLow, radius = 0.05f)
    card(0.16f, 0.28f, 0.68f, 0.48f, ink, radius = 0.07f)
    bar(0.23f, 0.4f, 0.42f, ink, color = ink.accent.copy(alpha = 0.55f + 0.45f * breathe))
    bar(0.23f, 0.5f, 0.52f, ink)
    bar(0.23f, 0.6f, 0.34f, ink, color = ink.line.copy(alpha = 0.6f))
    dot(0.76f, 0.2f, 0.026f, ink.accent.copy(alpha = 0.4f + 0.4f * breathe))
}

/** A magnifier over an empty result set. */
private fun DrawScope.drawSearch(ink: IllusInk, breathe: Float) {
    val center = Offset(size.width * 0.42f, size.height * 0.44f)
    val radius = 0.2f * size.height
    drawCircle(
        color = ink.surface,
        radius = radius,
        center = center,
    )
    drawCircle(
        color = ink.ink.copy(alpha = 0.75f),
        radius = radius,
        center = center,
        style = Stroke(width = 0.03f * size.height),
    )
    stroke(0.55f, 0.58f, 0.72f, 0.76f, ink.ink.copy(alpha = 0.75f), thickness = 0.034f)
    bar(0.33f, 0.4f, 0.18f, ink)
    bar(0.33f, 0.48f, 0.1f, ink, color = ink.line.copy(alpha = 0.6f))
    dot(0.72f, 0.26f, 0.026f, ink.accent.copy(alpha = 0.45f + 0.45f * breathe))
}

/** Two installed blocks and one empty slot. */
private fun DrawScope.drawExtensions(ink: IllusInk, breathe: Float) {
    card(0.12f, 0.36f, 0.22f, 0.24f, ink)
    card(0.39f, 0.36f, 0.22f, 0.24f, ink, color = ink.surfaceLow)
    card(0.66f, 0.36f, 0.22f, 0.24f, ink, color = ink.accent.copy(alpha = 0.6f), dashed = true)
    stroke(0.34f, 0.48f, 0.39f, 0.48f, ink.line, thickness = 0.018f)
    stroke(0.61f, 0.48f, 0.66f, 0.48f, ink.line, thickness = 0.018f, dashed = true)
    bar(0.16f, 0.44f, 0.12f, ink)
    bar(0.43f, 0.44f, 0.12f, ink)
    dot(0.77f, 0.26f, 0.028f, ink.accent.copy(alpha = 0.5f + 0.5f * breathe))
}

/** A model rail with one node that is not connected yet. */
private fun DrawScope.drawModels(ink: IllusInk, breathe: Float) {
    stroke(0.2f, 0.5f, 0.8f, 0.5f, ink.line, thickness = 0.018f)
    dot(0.22f, 0.5f, 0.07f, ink.surface)
    dot(0.22f, 0.5f, 0.045f, ink.ink.copy(alpha = 0.5f))
    dot(0.5f, 0.5f, 0.09f, ink.accent.copy(alpha = 0.55f + 0.45f * breathe))
    drawCircle(
        color = ink.accent.copy(alpha = 0.35f),
        radius = 0.13f * size.height,
        center = Offset(size.width * 0.5f, size.height * 0.5f),
        style = Stroke(
            width = 0.012f * size.height,
            pathEffect = PathEffect.dashPathEffect(
                floatArrayOf(0.04f * size.height, 0.035f * size.height),
            ),
        ),
    )
    dot(0.78f, 0.5f, 0.07f, ink.surface)
    dot(0.78f, 0.5f, 0.045f, ink.line)
    bar(0.3f, 0.72f, 0.4f, ink, color = ink.line.copy(alpha = 0.7f))
}

/** A cloud with the link cut. */
private fun DrawScope.drawNetwork(ink: IllusInk, breathe: Float) {
    card(0.2f, 0.36f, 0.6f, 0.3f, ink, radius = 0.14f)
    dot(0.34f, 0.4f, 0.12f, ink.surface)
    dot(0.52f, 0.34f, 0.15f, ink.surface)
    dot(0.68f, 0.42f, 0.11f, ink.surface)
    stroke(0.3f, 0.26f, 0.7f, 0.78f, ink.danger.copy(alpha = 0.75f + 0.25f * breathe), thickness = 0.03f)
    dot(0.76f, 0.24f, 0.024f, ink.accent.copy(alpha = 0.4f + 0.4f * breathe))
}

/** A closed lock: the capability exists, the app just cannot use it yet. */
private fun DrawScope.drawPermission(ink: IllusInk, breathe: Float) {
    drawArc(
        color = ink.ink.copy(alpha = 0.7f),
        startAngle = 180f,
        sweepAngle = 180f,
        useCenter = false,
        topLeft = Offset(size.width * 0.36f, size.height * 0.22f),
        size = Size(size.width * 0.28f, size.height * 0.34f),
        style = Stroke(width = 0.034f * size.height, cap = StrokeCap.Round),
    )
    card(0.28f, 0.42f, 0.44f, 0.34f, ink, radius = 0.07f)
    dot(0.5f, 0.56f, 0.036f, ink.accent.copy(alpha = 0.55f + 0.45f * breathe))
    bar(0.47f, 0.6f, 0.06f, ink, color = ink.accent.copy(alpha = 0.5f))
}

/** A terminal window with a prompt and a cursor that is still waiting. */
private fun DrawScope.drawTerminal(ink: IllusInk, breathe: Float) {
    card(0.12f, 0.2f, 0.76f, 0.58f, ink, radius = 0.07f)
    stroke(0.12f, 0.32f, 0.88f, 0.32f, ink.line.copy(alpha = 0.7f), thickness = 0.012f)
    dot(0.2f, 0.26f, 0.016f, ink.line)
    dot(0.26f, 0.26f, 0.016f, ink.line)
    dot(0.32f, 0.26f, 0.016f, ink.line)
    stroke(0.2f, 0.44f, 0.26f, 0.5f, ink.ink.copy(alpha = 0.8f), thickness = 0.022f)
    stroke(0.26f, 0.5f, 0.2f, 0.56f, ink.ink.copy(alpha = 0.8f), thickness = 0.022f)
    card(
        0.32f,
        0.43f,
        0.035f,
        0.15f,
        ink,
        color = ink.accent.copy(alpha = 0.45f + 0.55f * breathe),
        radius = 0.012f,
    )
    bar(0.2f, 0.64f, 0.3f, ink, color = ink.line.copy(alpha = 0.7f))
}
