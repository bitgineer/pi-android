package app.pi.ui.components

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.draw.innerShadow
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pi.ui.theme.PiContrast
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme

/**
 * How far a surface floats above what is under it.
 *
 * Depth is earned, not decorative: a surface gets a level because something
 * else is underneath it that it must separate from.
 */
enum class PiDepth {
    /** Dense in-content surfaces (a tool card, an icon well): a hairline and nothing else. */
    Flat,
    /** A card resting on the page: the default for grouped content. */
    Card,
    /** A card that must separate from a card: quick tiles, selected tiles, raised chips. */
    Raised,
    /** Something floating over scrolling content: the composer, the top capsules, a menu. */
    Floating,
    /** A window-level surface: a bottom sheet, a dialog. */
    Overlay,
}

/**
 * The resolved material of one [PiDepth] in the active theme.
 *
 * Uses Compose 1.13 GPU-accelerated `Modifier.dropShadow` (soft ambient bloom
 * plus tight contact umbra) and `Modifier.innerShadow` (top inner specular
 * catchlight on opaque surfaces) paired with a complete 360-degree hairline
 * border so light-mode top edges never wash out into white.
 */
@Immutable
data class PiMaterialSpec(
    /** Primary ambient drop-shadow blur radius; 0 means no drop shadow. */
    val elevation: Dp,
    /** Vertical offset of the primary ambient bloom. */
    val shadowOffsetY: Dp,
    /** Primary ambient bloom alpha. */
    val shadowAlpha: Float,
    /** Tight ground-contact umbra blur radius. */
    val contactRadius: Dp,
    /** Tight ground-contact umbra vertical offset. */
    val contactOffsetY: Dp,
    /** Tight ground-contact umbra alpha. */
    val contactAlpha: Float,
    /** How far the surface's top edge is lifted toward white (vertical micro-gradient). */
    val lift: Float,
    /** Top inner specular catchlight alpha (applied only to opaque surfaces). */
    val rimTopAlpha: Float,
    /** Full-perimeter default hairline alpha over `borderMuted`. */
    val rimBottomAlpha: Float,
)

/**
 * The material of [depth] for the active theme.
 *
 * Dark themes lean on subtle top surface lift, delicate inner top specular
 * catchlight, and deep diffused shadows. Light themes pair clean ceramic
 * porcelain fills with soft multi-layer drop shadows and a complete, unbleached
 * hairline perimeter.
 */
@Composable
fun piMaterialSpec(depth: PiDepth): PiMaterialSpec {
    val isDark = PiTheme.isDark
    return if (isDark) {
        when (depth) {
            PiDepth.Flat -> PiMaterialSpec(0.dp, 0.dp, 0f, 0.dp, 0.dp, 0f, 0.010f, 0.060f, 0.50f)
            PiDepth.Card -> PiMaterialSpec(5.dp, 2.dp, 0.22f, 1.dp, 0.5.dp, 0.14f, 0.018f, 0.078f, 0.56f)
            PiDepth.Raised -> PiMaterialSpec(12.dp, 4.dp, 0.34f, 2.dp, 1.dp, 0.19f, 0.028f, 0.100f, 0.54f)
            PiDepth.Floating -> PiMaterialSpec(20.dp, 8.dp, 0.44f, 3.dp, 1.5.dp, 0.24f, 0.042f, 0.125f, 0.48f)
            PiDepth.Overlay -> PiMaterialSpec(28.dp, 12.dp, 0.50f, 4.dp, 2.dp, 0.28f, 0.032f, 0.110f, 0.50f)
        }
    } else {
        when (depth) {
            PiDepth.Flat -> PiMaterialSpec(0.dp, 0.dp, 0f, 0.dp, 0.dp, 0f, 0.012f, 0.32f, 0.58f)
            PiDepth.Card -> PiMaterialSpec(7.dp, 2.dp, 0.048f, 1.5.dp, 0.5.dp, 0.032f, 0.018f, 0.40f, 0.56f)
            PiDepth.Raised -> PiMaterialSpec(14.dp, 4.dp, 0.074f, 2.dp, 1.dp, 0.046f, 0.028f, 0.48f, 0.54f)
            PiDepth.Floating -> PiMaterialSpec(22.dp, 8.dp, 0.105f, 3.dp, 1.5.dp, 0.060f, 0.045f, 0.56f, 0.48f)
            PiDepth.Overlay -> PiMaterialSpec(30.dp, 12.dp, 0.135f, 4.dp, 2.dp, 0.072f, 0.038f, 0.50f, 0.50f)
        }
    }
}

/**
 * Give a surface the app's physical material: dual-layer GPU drop shadow,
 * vertical OKLab micro-gradient, canvas-harmonized inner top catchlight on
 * opaque surfaces, and a complete hairline border.
 */
@Composable
fun Modifier.piSurface(
    depth: PiDepth = PiDepth.Card,
    shape: Shape = PiShapes.card,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    borderColor: Color? = null,
    borderWidth: Dp = PiSpacing.hairlineThin,
    shadowColor: Color? = null,
    elevation: Dp? = null,
    shadowAlpha: Float? = null,
    rimTopAlpha: Float? = null,
    surfaceAlpha: Float = 1f,
): Modifier {
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val spec = piMaterialSpec(depth)
    val resolvedRadius = elevation ?: spec.elevation
    val resolvedOffsetY = if (elevation != null) (elevation * 0.42f) else spec.shadowOffsetY
    val resolvedShadowAlpha = shadowAlpha ?: spec.shadowAlpha
    val resolvedInnerHighlight = rimTopAlpha ?: spec.rimTopAlpha
    val resolvedAlpha = (containerColor.alpha * surfaceAlpha).coerceIn(0f, 1f)

    // Harmonize specular catchlight and contact shadow to the active theme's ink/paper temperature
    // so warm parchment themes never bleach cold white and dark colored canvases keep optical depth.
    val catchlightTint = remember(isDark, palette.text, palette.pageBg) {
        if (isDark) {
            PiContrast.mixOklab(Color.White, palette.text, 0.22f)
        } else {
            PiContrast.mixOklab(Color.White, palette.pageBg, 0.30f)
        }
    }
    val shadowBase = remember(isDark, palette.text) {
        if (isDark) {
            Color.Black
        } else {
            PiContrast.mixOklab(Color.Black, palette.text, 0.35f)
        }
    }
    val bloomTint = (shadowColor ?: shadowBase).copy(alpha = resolvedShadowAlpha)

    val useFlatSolid = depth == PiDepth.Flat && elevation == null && shadowAlpha == null
    val flatFillColor = remember(containerColor, resolvedAlpha) {
        containerColor.copy(alpha = resolvedAlpha)
    }
    val surfaceBrush = remember(useFlatSolid, containerColor, catchlightTint, spec.lift, resolvedAlpha) {
        if (useFlatSolid) {
            null
        } else {
            val base = containerColor.copy(alpha = 1f)
            val top = PiContrast.mixOklab(base, catchlightTint, spec.lift)
            Brush.verticalGradient(
                colors = listOf(
                    top.copy(alpha = resolvedAlpha),
                    base.copy(alpha = resolvedAlpha),
                ),
            )
        }
    }

    val solidBorderColor: Color? = remember(palette.borderMuted, borderColor, isDark, spec.rimBottomAlpha, useFlatSolid) {
        when {
            borderColor != null -> borderColor
            !isDark || useFlatSolid -> palette.borderMuted.copy(alpha = spec.rimBottomAlpha)
            else -> null
        }
    }
    val rimBrush = remember(palette.borderMuted, solidBorderColor, catchlightTint, isDark, spec.rimBottomAlpha) {
        if (solidBorderColor != null) {
            null
        } else {
            val baseBorder = palette.borderMuted.copy(alpha = spec.rimBottomAlpha)
            val topEdge = PiContrast.mixOklab(baseBorder, catchlightTint, 0.16f)
            Brush.verticalGradient(colors = listOf(topEdge, baseBorder))
        }
    }

    return this
        .then(
            if (resolvedRadius > 0.dp && resolvedShadowAlpha > 0f) {
                val ambient = Modifier.dropShadow(
                    shape = shape,
                    shadow = Shadow(
                        radius = resolvedRadius,
                        color = bloomTint,
                        spread = 0.dp,
                        offset = DpOffset(0.dp, resolvedOffsetY),
                    ),
                )
                // Keep Card surfaces single-pass to avoid doubling GPU blur allocations;
                // only Raised/Floating/Overlay add a tight contact umbra.
                if (depth != PiDepth.Card && spec.contactAlpha > 0f && shadowColor == null) {
                    ambient.dropShadow(
                        shape = shape,
                        shadow = Shadow(
                            radius = spec.contactRadius,
                            color = shadowBase.copy(alpha = spec.contactAlpha),
                            spread = 0.dp,
                            offset = DpOffset(0.dp, spec.contactOffsetY),
                        ),
                    )
                } else {
                    ambient
                }
            } else {
                Modifier
            },
        )
        .clip(shape)
        .then(
            if (surfaceBrush != null) Modifier.background(surfaceBrush) else Modifier.background(flatFillColor),
        )
        .then(
            // Skip per-size-change drawWithCache specular rim on Flat in-list cards (Thinking/ActivityGroup/Tool)
            // so rapid streaming height growth never reallocates Brush shaders on every line wrap.
            if (!useFlatSolid && resolvedAlpha >= 0.82f && resolvedInnerHighlight > 0f) {
                val highlightColor = catchlightTint.copy(alpha = resolvedInnerHighlight)
                Modifier.drawWithCache {
                    val bandPx = (if (isDark) 2.dp else 2.5.dp).toPx().coerceAtMost(size.height)
                    val topBrush = Brush.verticalGradient(
                        0.0f to highlightColor,
                        1.0f to Color.Transparent,
                        startY = 0f,
                        endY = bandPx.coerceAtLeast(1f),
                    )
                    onDrawBehind {
                        drawRect(brush = topBrush, size = Size(size.width, bandPx))
                    }
                }
            } else {
                Modifier
            },
        )
        .then(
            when {
                borderWidth <= 0.dp -> Modifier
                solidBorderColor != null -> Modifier.border(borderWidth, solidBorderColor, shape)
                rimBrush != null -> Modifier.border(borderWidth, rimBrush, shape)
                else -> Modifier
            },
        )
}

/**
 * Multi-layer floating shadow for capsules, composer shells, and floating action pills.
 * Supports an optional ambient [glowColor] (for focus, thinking, or bash mode).
 */
fun Modifier.piFloatingCapsuleShadow(
    shape: Shape,
    isDark: Boolean,
    glowColor: Color? = null,
    intensity: Float = 1f,
): Modifier {
    val k = intensity.coerceIn(0f, 1.5f)
    if (k <= 0f) return this
    val ambientColor = (glowColor ?: Color.Black).copy(
        alpha = (if (glowColor != null) (if (isDark) 0.30f else 0.14f) else (if (isDark) 0.42f else 0.11f)) * k,
    )
    return this.dropShadow(
        shape = shape,
        shadow = Shadow(
            radius = 12.dp * k,
            color = ambientColor,
            spread = 0.dp,
            offset = DpOffset(0.dp, 5.dp * k),
        ),
    )
}

/** Subtle recessed well shadow for segmented-control tracks and switch troughs. */
fun Modifier.piTrackRecess(
    shape: Shape,
    isDark: Boolean,
): Modifier = this.innerShadow(
    shape = shape,
    shadow = Shadow(
        radius = 3.dp,
        color = Color.Black.copy(alpha = if (isDark) 0.34f else 0.08f),
        spread = 0.dp,
        offset = DpOffset(0.dp, 1.dp),
    ),
)

/** Crisp tactile drop shadow for segmented-control sliding thumbs and switch knobs. */
fun Modifier.piThumbShadow(
    shape: Shape,
    isDark: Boolean,
): Modifier = this
    .dropShadow(
        shape = shape,
        shadow = Shadow(
            radius = if (isDark) 6.dp else 5.dp,
            color = Color.Black.copy(alpha = if (isDark) 0.44f else 0.12f),
            spread = 0.dp,
            offset = DpOffset(0.dp, 2.dp),
        ),
    )
    .dropShadow(
        shape = shape,
        shadow = Shadow(
            radius = 1.5.dp,
            color = Color.Black.copy(alpha = if (isDark) 0.24f else 0.07f),
            spread = 0.dp,
            offset = DpOffset(0.dp, 0.5.dp),
        ),
    )

/** Subtle top inner specular catchlight for opaque elevated pills and knobs (zero offscreen blur). */
fun Modifier.piSurfaceSpecularRim(
    shape: Shape,
    isDark: Boolean,
): Modifier = this
    .clip(shape)
    .drawWithCache {
        val bandPx = (if (isDark) 2.dp else 2.5.dp).toPx().coerceAtMost(size.height)
        val topBrush = Brush.verticalGradient(
            0.0f to Color.White.copy(alpha = if (isDark) 0.14f else 0.62f),
            1.0f to Color.Transparent,
            startY = 0f,
            endY = bandPx.coerceAtLeast(1f),
        )
        onDrawBehind {
            drawRect(brush = topBrush, size = Size(size.width, bandPx))
        }
    }

/**
 * The app's card: one material, one radius, one border — for every grouped
 * surface in every screen.
 */
@Composable
fun PiCard(
    modifier: Modifier = Modifier,
    depth: PiDepth = PiDepth.Card,
    shape: Shape = PiShapes.card,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    borderColor: Color? = null,
    borderWidth: Dp = PiSpacing.hairlineThin,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .piSurface(
                depth = depth,
                shape = shape,
                containerColor = containerColor,
                borderColor = borderColor,
                borderWidth = borderWidth,
            )
            .padding(contentPadding),
        content = content,
    )
}

/**
 * The icon well that aligns the icon column of a list: one size, one radius, one
 * material, so a row of rows reads as a single grid.
 *
 * A [tone] turns the well into a semantic chip (an error or warning row), which
 * is the only reason the well is ever coloured — everything else stays neutral.
 */
@Composable
fun PiIconTile(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    size: Dp = 34.dp,
    iconSize: Dp = 17.dp,
    tone: Color? = null,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    shape: Shape = RoundedCornerShape(10.dp),
    depth: PiDepth = PiDepth.Flat,
    contentDescription: String? = null,
) {
    val semantic = tone != null
    Box(
        modifier = modifier
            .size(size)
            .piSurface(
                depth = depth,
                shape = shape,
                containerColor = if (semantic) tone!!.copy(alpha = 0.12f) else containerColor,
                borderColor = if (semantic) tone!!.copy(alpha = 0.28f) else null,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(iconSize),
            tint = tone ?: MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** Tracking of a section label: wide enough to read as a label, not as a sentence. */
private val PiSectionTracking = 0.24.sp

/**
 * The one section label: a quiet tracked caption with an optional count and an
 * optional trailing affordance.
 */
@Composable
fun PiSectionHeader(
    label: String,
    modifier: Modifier = Modifier,
    count: String? = null,
    aside: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Text(
            text = label,
            style = PiTheme.text.meta.copy(
                fontWeight = FontWeight.Medium,
                letterSpacing = PiSectionTracking,
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (count != null) {
            Text(
                text = count,
                style = PiTheme.text.monoSmall,
                color = PiTheme.palette.dim,
                maxLines = 1,
            )
        }
        Spacer(Modifier.weight(1f))
        aside?.invoke()
    }
}

/** Which physical sensation a tap should produce — see [PiTactile]. */
enum class PiHaptic { Tick, Click, Confirm, Reject, None }

private fun dispatchPiHaptic(view: android.view.View, haptic: PiHaptic) {
    when (haptic) {
        PiHaptic.Tick -> PiTactile.tick(view)
        PiHaptic.Click -> PiTactile.click(view)
        PiHaptic.Confirm -> PiTactile.confirm(view)
        PiHaptic.Reject -> PiTactile.reject(view)
        PiHaptic.None -> Unit
    }
}

/**
 * A tappable physical surface that scales **as one rigid object** (shadow,
 * background, border, and inner content together) while keeping its Material
 * ripple clipped strictly inside [shape].
 *
 * Always prefer this over chaining `.piSurface(...).piClickable(...)`, which
 * places press scaling *inside* the surface and shrinks inner text while leaving
 * the card border and shadow frozen.
 */
@Composable
fun Modifier.piInteractiveSurface(
    depth: PiDepth = PiDepth.Card,
    shape: Shape = PiShapes.card,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    borderColor: Color? = null,
    borderWidth: Dp = PiSpacing.hairlineThin,
    shadowColor: Color? = null,
    elevation: Dp? = null,
    shadowAlpha: Float? = null,
    rimTopAlpha: Float? = null,
    surfaceAlpha: Float = 1f,
    enabled: Boolean = true,
    role: Role? = null,
    onClickLabel: String? = null,
    pressedScale: Float = PiMotion.pressScaleSubtle,
    haptic: PiHaptic = PiHaptic.Click,
    indication: androidx.compose.foundation.Indication? = LocalIndication.current,
    onClick: () -> Unit,
): Modifier {
    val interaction = remember { MutableInteractionSource() }
    val view = LocalView.current
    return this
        .piPressScale(interaction, pressedScale = pressedScale, enabled = enabled)
        .piSurface(
            depth = depth,
            shape = shape,
            containerColor = containerColor,
            borderColor = borderColor,
            borderWidth = borderWidth,
            shadowColor = shadowColor,
            elevation = elevation,
            shadowAlpha = shadowAlpha,
            rimTopAlpha = rimTopAlpha,
            surfaceAlpha = surfaceAlpha,
        )
        .clickable(
            interactionSource = interaction,
            indication = indication,
            enabled = enabled,
            onClickLabel = onClickLabel,
            role = role,
        ) {
            dispatchPiHaptic(view, haptic)
            onClick()
        }
}

/**
 * A lightweight tappable filled chip or pill whose background, optional border,
 * and content scale together on press with a shape-clipped ripple.
 */
@Composable
fun Modifier.piInteractiveBackground(
    color: Color,
    shape: Shape,
    borderWidth: Dp = 0.dp,
    borderColor: Color = Color.Transparent,
    enabled: Boolean = true,
    role: Role? = null,
    onClickLabel: String? = null,
    pressedScale: Float = PiMotion.pressScaleSubtle,
    haptic: PiHaptic = PiHaptic.Click,
    indication: androidx.compose.foundation.Indication? = LocalIndication.current,
    onClick: () -> Unit,
): Modifier {
    val interaction = remember { MutableInteractionSource() }
    val view = LocalView.current
    return this
        .piPressScale(interaction, pressedScale = pressedScale, enabled = enabled)
        .clip(shape)
        .background(color)
        .then(
            if (borderWidth > 0.dp && borderColor != Color.Transparent) {
                Modifier.border(borderWidth, borderColor, shape)
            } else {
                Modifier
            },
        )
        .clickable(
            interactionSource = interaction,
            indication = indication,
            enabled = enabled,
            onClickLabel = onClickLabel,
            role = role,
        ) {
            dispatchPiHaptic(view, haptic)
            onClick()
        }
}

/**
 * The app's one tappable modifier: press scale + semantic haptic + ripple.
 *
 * For surfaces that own a background or border, use [piInteractiveSurface] or
 * [piInteractiveBackground] instead so the entire surface scales with its content.
 */
@Composable
fun Modifier.piClickable(
    enabled: Boolean = true,
    role: Role? = null,
    onClickLabel: String? = null,
    pressedScale: Float = PiMotion.pressScaleSubtle,
    haptic: PiHaptic = PiHaptic.Click,
    indication: androidx.compose.foundation.Indication? = LocalIndication.current,
    onClick: () -> Unit,
): Modifier {
    val interaction = remember { MutableInteractionSource() }
    val view = LocalView.current
    return this
        .piPressScale(interaction, pressedScale = pressedScale, enabled = enabled)
        .clickable(
            interactionSource = interaction,
            indication = indication,
            enabled = enabled,
            onClickLabel = onClickLabel,
            role = role,
        ) {
            dispatchPiHaptic(view, haptic)
            onClick()
        }
}


/**
 * Zero-blur, zero-offscreen 120Hz edge fade scrim for top and bottom chat chrome.
 *
 * Uses a single hardware-accelerated vertical gradient quad with a 9-stop Hermite
 * smoothstep opacity curve in [color] (typically `pageBg`). Eliminates every
 * `GraphicsLayer.record`, `Modifier.blur`, and `CompositingStrategy.Offscreen` pass
 * while dissolving scrolling transcript text cleanly behind floating capsules and
 * the floating composer dock.
 */
@Composable
fun PiEdgeScrim(
    isTop: Boolean,
    color: Color,
    modifier: Modifier = Modifier,
    /**
     * For bottom scrims, fraction from the top of the scrim where the gradient becomes 100% solid
     * [color]. Setting this to `feather / totalScrimHeight` keeps the smooth fade strictly inside
     * the breathing gap above the floating composer dock and makes the entire dock area 100% solid
     * so streaming text can never visually bleed past the resting bottom line or behind the dock.
     */
    solidAtFraction: Float = 0.76f,
) {
    val clampedSolid = solidAtFraction.coerceIn(0.05f, 0.95f)
    val brush = remember(isTop, color, clampedSolid) {
        if (isTop) {
            Brush.verticalGradient(
                0.00f to color,
                0.24f to color.copy(alpha = 0.985f),
                0.42f to color.copy(alpha = 0.93f),
                0.56f to color.copy(alpha = 0.82f),
                0.68f to color.copy(alpha = 0.65f),
                0.79f to color.copy(alpha = 0.43f),
                0.89f to color.copy(alpha = 0.21f),
                0.96f to color.copy(alpha = 0.06f),
                1.00f to color.copy(alpha = 0.00f),
            )
        } else {
            val s = clampedSolid
            Brush.verticalGradient(
                0.00f to color.copy(alpha = 0.00f),
                (s * 0.14f) to color.copy(alpha = 0.08f),
                (s * 0.30f) to color.copy(alpha = 0.28f),
                (s * 0.48f) to color.copy(alpha = 0.56f),
                (s * 0.66f) to color.copy(alpha = 0.82f),
                (s * 0.84f) to color.copy(alpha = 0.96f),
                s to color,
                1.00f to color,
            )
        }
    }
    Box(
        modifier = modifier.drawBehind {
            drawRect(brush = brush)
        },
    )
}

/**
 * Zero-blur 120Hz Sculpted Ceramic surface for floating chrome (top bar capsules,
 * floating composer dock, floating sheets/menus).
 *
 * Combines:
 *  - an opaque 3-stop vertical ceramic curvature sheen (lifted top crown -> body ->
 *    grounded lower lip) so scrolling text underneath never creates murky noise;
 *  - a crisp 1px inner top specular catchlight (`Modifier.innerShadow`);
 *  - an optional 3D directional machined bevel perimeter (bright top catchlight
 *    tapering cleanly to a grounded lower rim).
 */
@Composable
fun Modifier.piCeramicSurface(
    shape: Shape,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    drawBorder: Boolean = true,
    borderColor: Color? = null,
    borderWidth: Dp = 0.85.dp,
    topHighlightAlpha: Float? = null,
    surfaceAlpha: Float = 0.985f,
): Modifier {
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val pageBg = palette.pageBg
    val catchlightTint = remember(isDark, palette.text, pageBg) {
        if (isDark) {
            PiContrast.mixOklab(Color.White, palette.text, 0.22f)
        } else {
            PiContrast.mixOklab(Color.White, pageBg, 0.30f)
        }
    }
    val bodyBrush = remember(containerColor, catchlightTint, pageBg, isDark, surfaceAlpha) {
        val base = containerColor.copy(alpha = 1f)
        val a = surfaceAlpha.coerceIn(0f, 1f)
        if (isDark) {
            Brush.verticalGradient(
                0.00f to PiContrast.mixOklab(base, catchlightTint, 0.052f).copy(alpha = a),
                0.44f to base.copy(alpha = a),
                1.00f to PiContrast.shiftOklabLightness(base, deltaL = -0.022, chromaScale = 0.96).copy(alpha = a),
            )
        } else {
            Brush.verticalGradient(
                0.00f to PiContrast.mixOklab(base, catchlightTint, 0.22f).copy(alpha = a),
                0.46f to base.copy(alpha = a),
                1.00f to PiContrast.mixOklab(base, pageBg, 0.08f).copy(alpha = a),
            )
        }
    }
    val innerCrownAlpha = topHighlightAlpha ?: if (isDark) 0.16f else 0.56f
    val rimBrush = remember(borderColor, palette.borderMuted, catchlightTint, isDark, drawBorder) {
        if (!drawBorder) {
            null
        } else if (borderColor != null) {
            val topEdge = PiContrast.mixOklab(borderColor, catchlightTint, if (isDark) 0.20f else 0.30f)
            val bottomEdge = PiContrast.shiftOklabLightness(
                borderColor,
                deltaL = if (isDark) -0.05 else -0.04,
                chromaScale = 0.96,
            )
            Brush.verticalGradient(
                0.00f to topEdge,
                0.45f to borderColor,
                1.00f to bottomEdge,
            )
        } else if (isDark) {
            val mid = palette.borderMuted.copy(alpha = 0.50f)
            Brush.verticalGradient(
                0.00f to catchlightTint.copy(alpha = 0.19f),
                0.36f to mid,
                1.00f to PiContrast.shiftOklabLightness(mid, deltaL = -0.05, chromaScale = 0.92),
            )
        } else {
            val mid = palette.borderMuted.copy(alpha = 0.58f)
            Brush.verticalGradient(
                0.00f to catchlightTint.copy(alpha = 0.72f),
                0.34f to mid,
                1.00f to PiContrast.shiftOklabLightness(mid, deltaL = -0.04, chromaScale = 1.04),
            )
        }
    }
    val crownHighlightColor = catchlightTint.copy(alpha = innerCrownAlpha)
    return this
        .clip(shape)
        .background(bodyBrush)
        .drawWithCache {
            val bandPx = (if (isDark) 2.dp else 2.5.dp).toPx().coerceAtMost(size.height)
            val topBrush = Brush.verticalGradient(
                0.0f to crownHighlightColor,
                1.0f to Color.Transparent,
                startY = 0f,
                endY = bandPx.coerceAtLeast(1f),
            )
            onDrawBehind {
                drawRect(brush = topBrush, size = Size(size.width, bandPx))
            }
        }
        .then(
            if (rimBrush != null && borderWidth > 0.dp) {
                Modifier.border(borderWidth, rimBrush, shape)
            } else {
                Modifier
            },
        )
}
