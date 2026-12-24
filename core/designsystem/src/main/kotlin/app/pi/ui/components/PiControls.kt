package app.pi.ui.components

import android.animation.ValueAnimator
import android.graphics.Color as AndroidColor
import android.os.Build
import android.view.Gravity
import android.view.Window
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.contrastOn
import kotlin.math.roundToInt

/**
 * Design System 3.0 tactile Studio UI primitives — 12dp nested-curve geometry (`PiShapes.button`),
 * 44dp comfortable thumb targets, 0.5dp ceramic hairlines, contrast-checked ink, and spring haptics.
 */

private val STUDIO_BUTTON_SHAPE = PiShapes.button
private val STUDIO_BUTTON_HEIGHT = 44.dp
private val STUDIO_BUTTON_HEIGHT_COMPACT = 36.dp

/**
 * Tactile spring press scale read strictly inside `graphicsLayer` (zero child recomposition,
 * respects Android system animator-duration scale).
 */
@Composable
fun Modifier.piPressScale(
    interactionSource: InteractionSource,
    pressedScale: Float = 0.96f,
    enabled: Boolean = true,
): Modifier {
    val animEnabled = remember { ValueAnimator.areAnimatorsEnabled() }
    if (!animEnabled || !enabled) return this
    val pressed by interactionSource.collectIsPressedAsState()
    val scaleState = animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        animationSpec = PiMotion.press(),
        label = "pi-press-scale",
    )
    return this.graphicsLayer {
        val s = scaleState.value
        scaleX = s
        scaleY = s
    }
}

@Composable
fun PiPrimaryButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tone: Color? = null,
    compact: Boolean = false,
    leadingIcon: ImageVector? = null,
    destructive: Boolean = false,
) {
    val palette = PiTheme.palette
    val view = LocalView.current
    val interactionSource = remember { MutableInteractionSource() }
    val fill = tone ?: palette.accent
    val fg = palette.contrastOn(fill)
    Row(
        modifier = modifier
            .piPressScale(interactionSource, pressedScale = PiMotion.pressScale, enabled = enabled)
            .height(if (compact) STUDIO_BUTTON_HEIGHT_COMPACT else STUDIO_BUTTON_HEIGHT)
            .graphicsLayer { alpha = if (enabled) 1f else 0.42f }
            .piSurface(
                depth = if (enabled) PiDepth.Raised else PiDepth.Flat,
                shape = STUDIO_BUTTON_SHAPE,
                containerColor = fill,
                // A filled button is the one surface whose shadow is *its own*
                // colour: a grey shadow under an accent fill reads as dirt, an
                // accent glow reads as the button emitting light.
                shadowColor = fill,
                borderColor = androidx.compose.ui.graphics.lerp(fill, Color.Black, 0.16f).copy(alpha = 0.28f),
            )
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.Button,
            ) {
                if (destructive) PiTactile.reject(view) else PiTactile.confirm(view)
                onClick()
            }
            .padding(horizontal = if (compact) 12.dp else 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        if (leadingIcon != null) {
            PiIcon(leadingIcon, size = PiIconSize.Control, tint = fg, contentDescription = null)
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun PiSecondaryButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tone: Color? = null,
    compact: Boolean = false,
    leadingIcon: ImageVector? = null,
    containerColor: Color = PiSheetChromeMetrics.sheetControlBg,
) {
    val palette = PiTheme.palette
    val view = LocalView.current
    val interactionSource = remember { MutableInteractionSource() }
    val fg = tone ?: MaterialTheme.colorScheme.onSurface
    Row(
        modifier = modifier
            .piPressScale(interactionSource, pressedScale = PiMotion.pressScale, enabled = enabled)
            .height(if (compact) STUDIO_BUTTON_HEIGHT_COMPACT else STUDIO_BUTTON_HEIGHT)
            .graphicsLayer { alpha = if (enabled) 1f else 0.42f }
            .piSurface(
                depth = PiDepth.Flat,
                shape = STUDIO_BUTTON_SHAPE,
                containerColor = containerColor,
                borderColor = tone?.copy(alpha = 0.38f),
            )
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.Button,
            ) {
                PiTactile.click(view)
                onClick()
            }
            .padding(horizontal = if (compact) 12.dp else 15.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        if (leadingIcon != null) {
            PiIcon(leadingIcon, size = PiIconSize.Control, tint = fg, contentDescription = null)
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun PiTextAction(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tone: Color? = null,
    leadingIcon: ImageVector? = null,
) {
    val view = LocalView.current
    val interactionSource = remember { MutableInteractionSource() }
    val fg = tone ?: PiTheme.palette.accent
    Row(
        modifier = modifier
            .piPressScale(interactionSource, pressedScale = PiMotion.pressScale, enabled = enabled)
            .height(38.dp)
            .graphicsLayer { alpha = if (enabled) 1f else 0.42f }
            .clip(PiShapes.chip)
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.Button,
            ) {
                PiTactile.click(view)
                onClick()
            }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
    ) {
        if (leadingIcon != null) {
            PiIcon(leadingIcon, size = PiIconSize.Inline, tint = fg, contentDescription = null)
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun PiIconSquareButton(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    containerColor: Color = Color.Transparent,
    borderColor: Color? = null,
    size: Dp = 38.dp,
    iconSize: Dp = 18.dp,
) {
    val view = LocalView.current
    val shape = PiShapes.control
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .piPressScale(interactionSource, pressedScale = PiMotion.pressScaleStrong, enabled = enabled)
            .size(size)
            .graphicsLayer { alpha = if (enabled) 1f else 0.42f }
            .clip(shape)
            .background(containerColor)
            .then(
                if (borderColor != null) Modifier.border(PiSpacing.hairlineThin, borderColor, shape)
                else Modifier,
            )
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.Button,
                onClickLabel = contentDescription,
            ) {
                PiTactile.tick(view)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(iconSize),
            tint = tint,
        )
    }
}

@Composable
fun PiSheetActionBar(
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/**
 * Single canonical Studio switch (`38x22dp`, drawing-phase GPU knob slide + subtle press stretch,
 * semantic API 34+ TOGGLE_ON/TOGGLE_OFF tactile feedback).
 */
@Composable
fun PiSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val view = LocalView.current
    val density = LocalDensity.current
    val accent = PiTheme.palette.accent
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val track by animateColorAsState(
        targetValue = if (checked) accent else MaterialTheme.colorScheme.surfaceContainerHighest,
        animationSpec = PiMotion.tweenQuick(),
        label = "piSwitchTrack",
    )
    val border by animateColorAsState(
        targetValue = if (checked) accent else PiTheme.palette.borderMuted.copy(alpha = 0.72f),
        animationSpec = PiMotion.tweenQuick(),
        label = "piSwitchBorder",
    )
    val knobProgress = animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = PiMotion.quick(),
        label = "piSwitchKnob",
    )
    val pressStretch = animateFloatAsState(
        targetValue = if (pressed && enabled && onCheckedChange != null) 1.12f else 1f,
        animationSpec = PiMotion.press(),
        label = "piSwitchStretch",
    )
    val knobTravelPx = with(density) { 18.dp.toPx() }
    val isDark = PiTheme.isDark
    val knobColor = if (checked) PiTheme.palette.contrastOn(accent) else if (isDark) MaterialTheme.colorScheme.onSurface else Color.White
    val interactive = if (onCheckedChange != null) {
        Modifier.toggleable(
            value = checked,
            interactionSource = interactionSource,
            indication = null,
            enabled = enabled,
            role = Role.Switch,
            onValueChange = { next ->
                PiTactile.toggle(view, next)
                onCheckedChange(next)
            },
        )
    } else {
        Modifier
    }
    Box(
        modifier = modifier
            .graphicsLayer { alpha = if (enabled) 1f else 0.45f }
            .size(width = 38.dp, height = 22.dp)
            .background(track, CircleShape)
            .then(if (!checked) Modifier.piTrackRecess(CircleShape, isDark) else Modifier)
            .border(PiSpacing.hairlineThin, border, CircleShape)
            .then(interactive)
            .padding(2.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .size(16.dp)
                .graphicsLayer {
                    translationX = knobTravelPx * knobProgress.value
                    scaleX = pressStretch.value
                    transformOrigin = TransformOrigin(if (checked) 1f else 0f, 0.5f)
                }
                .piThumbShadow(CircleShape, isDark)
                .clip(CircleShape)
                .background(knobColor)
                .piSurfaceSpecularRim(CircleShape, isDark),
        )
    }
}

/**
 * Bespoke Studio slim-track slider (zero Material 3 `Slider`).
 * Supports both linear value tracks (`trackBrush == null`) and full-spectrum gradient tracks
 * (`trackBrush != null`).
 */
@Composable
fun PiSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    enabled: Boolean = true,
    trackHeight: Dp = 4.dp,
    thumbRadius: Dp = 9.dp,
    trackBrush: Brush? = null,
    activeColor: Color = PiTheme.palette.accent,
    thumbFillColor: Color? = null,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val density = LocalDensity.current
    val thumbPx = with(density) { thumbRadius.toPx() }
    val trackHeightPx = with(density) { trackHeight.toPx() }
    val start = valueRange.start
    val end = valueRange.endInclusive
    val span = (end - start).coerceAtLeast(1e-6f)
    val fraction = ((value - start) / span).coerceIn(0f, 1f)
    var widthPx by remember { mutableFloatStateOf(0f) }

    val view = LocalView.current
    val latestOnChange by rememberUpdatedState(onValueChange)
    val latestOnFinished by rememberUpdatedState(onValueChangeFinished)
    val latestEnabled by rememberUpdatedState(enabled)
    var dragging by remember { mutableStateOf(false) }
    var lastDetentBucket by remember(steps) { mutableIntStateOf(Int.MIN_VALUE) }
    val thumbScale = animateFloatAsState(
        targetValue = if (dragging) 1.14f else 1f,
        animationSpec = PiMotion.press(),
        label = "piSliderThumbScale",
    )

    fun mapOffsetToValue(x: Float, fireDetent: Boolean): Float {
        val usable = (widthPx - thumbPx * 2f).coerceAtLeast(1f)
        val rawFrac = ((x - thumbPx) / usable).coerceIn(0f, 1f)
        val snappedFrac = if (steps > 0) {
            val segments = steps + 1
            val bucket = (rawFrac * segments).roundToInt()
            if (fireDetent && bucket != lastDetentBucket) {
                lastDetentBucket = bucket
                PiTactile.tick(view)
            }
            bucket.toFloat() / segments.toFloat()
        } else {
            val edgeBucket = when {
                rawFrac <= 0.001f -> 0
                rawFrac >= 0.999f -> 2
                else -> 1
            }
            if (fireDetent && edgeBucket != 1 && edgeBucket != lastDetentBucket) {
                PiTactile.tick(view)
            }
            lastDetentBucket = edgeBucket
            rawFrac
        }
        return (start + snappedFrac * span).coerceIn(start, end)
    }

    val inactiveTrackColor = MaterialTheme.colorScheme.outline.copy(alpha = if (isDark) 0.55f else 0.45f)
    val resolvedThumbFill = thumbFillColor ?: if (trackBrush != null) Color.White else MaterialTheme.colorScheme.onSurface
    val thumbRingColor = if (trackBrush != null) {
        if (isDark) Color.Black.copy(alpha = 0.65f) else Color.Black.copy(alpha = 0.35f)
    } else {
        palette.pageBg
    }

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(36.dp)
            .graphicsLayer { alpha = if (enabled) 1f else 0.42f }
            .onSizeChanged { widthPx = it.width.toFloat() }
            .pointerInput(start, end, steps) {
                detectTapGestures { offset ->
                    if (latestEnabled) {
                        PiTactile.tick(view)
                        latestOnChange(mapOffsetToValue(offset.x, fireDetent = false))
                        latestOnFinished?.invoke()
                    }
                }
            }
            .pointerInput(start, end, steps) {
                detectHorizontalDragGestures(
                    onDragStart = {
                        if (latestEnabled) {
                            dragging = true
                            lastDetentBucket = Int.MIN_VALUE
                        }
                    },
                    onDragEnd = {
                        dragging = false
                        if (latestEnabled) latestOnFinished?.invoke()
                    },
                    onDragCancel = {
                        dragging = false
                        if (latestEnabled) latestOnFinished?.invoke()
                    },
                ) { change, _ ->
                    if (!latestEnabled) return@detectHorizontalDragGestures
                    change.consume()
                    latestOnChange(mapOffsetToValue(change.position.x, fireDetent = true))
                }
            },
    ) {
        val cy = size.height / 2f
        val left = thumbPx
        val right = (size.width - thumbPx).coerceAtLeast(left)
        val trackW = (right - left).coerceAtLeast(1f)
        val corner = CornerRadius(trackHeightPx / 2f, trackHeightPx / 2f)
        val top = cy - trackHeightPx / 2f

        if (trackBrush != null) {
            drawRoundRect(
                brush = trackBrush,
                topLeft = Offset(left, top),
                size = Size(trackW, trackHeightPx),
                cornerRadius = corner,
            )
            drawRoundRect(
                color = palette.borderMuted.copy(alpha = 0.45f),
                topLeft = Offset(left, top),
                size = Size(trackW, trackHeightPx),
                cornerRadius = corner,
                style = Stroke(width = 0.5.dp.toPx()),
            )
        } else {
            drawRoundRect(
                color = inactiveTrackColor,
                topLeft = Offset(left, top),
                size = Size(trackW, trackHeightPx),
                cornerRadius = corner,
            )
            val activeW = (trackW * fraction).coerceAtLeast(0f)
            if (activeW > 0f) {
                drawRoundRect(
                    color = activeColor,
                    topLeft = Offset(left, top),
                    size = Size(activeW, trackHeightPx),
                    cornerRadius = corner,
                )
            }
        }

        val cx = left + trackW * fraction
        val drawnThumbPx = thumbPx * thumbScale.value
        drawCircle(
            color = resolvedThumbFill,
            radius = drawnThumbPx,
            center = Offset(cx, cy),
        )
        drawCircle(
            color = thumbRingColor,
            radius = drawnThumbPx,
            center = Offset(cx, cy),
            style = Stroke(width = 1.5.dp.toPx()),
        )
    }
}

/** Canonical 0.5dp tonal hairline divider. */
@Composable
fun PiDivider(
    modifier: Modifier = Modifier,
    startInset: Dp = 0.dp,
) {
    HorizontalDivider(
        modifier = modifier.padding(start = startInset),
        thickness = PiSpacing.hairlineThin,
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}

/**
 * Configures a fullscreen edge-to-edge Compose `Dialog` window synchronously before frame 0:
 *  - Forces `MATCH_PARENT` + `Gravity.FILL` so custom scrims and sheets never clip or shift;
 *  - Clears platform `FLAG_DIM_BEHIND` so custom scrims never double-stack or flash;
 *  - Keeps system status/navigation bars truly transparent with matching icon polarity and
 *    disables Android 10+ navigation-bar contrast enforcement (no white bottom strip on HyperOS);
 *  - Ensures `SOFT_INPUT_ADJUST_RESIZE` so `WindowInsets.ime` reports reliably across API 26–36.
 */
private const val DIALOG_BLUR_BEHIND_RADIUS_PX = 20

@Composable
fun ConfigurePiDialogWindow(isDark: Boolean, blurBehind: Boolean = false) {
    val view = LocalView.current
    fun apply(w: Window, initEdgeToEdge: Boolean) {
        if (initEdgeToEdge) {
            WindowCompat.setDecorFitsSystemWindows(w, false)
        }
        if (w.attributes.width != WindowManager.LayoutParams.MATCH_PARENT ||
            w.attributes.height != WindowManager.LayoutParams.MATCH_PARENT
        ) {
            w.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
            )
            w.setGravity(Gravity.FILL)
        }
        if ((w.attributes.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND) != 0 ||
            w.attributes.dimAmount != 0f
        ) {
            w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            w.setDimAmount(0f)
        }
        if ((w.attributes.flags and WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS) == 0) {
            w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        }
        val adjustMode = w.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST
        if (adjustMode != WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE) {
            val stateMode = w.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_STATE
            @Suppress("DEPRECATION")
            w.setSoftInputMode(stateMode or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            @Suppress("DEPRECATION")
            if (w.statusBarColor != AndroidColor.TRANSPARENT) {
                w.statusBarColor = AndroidColor.TRANSPARENT
            }
            @Suppress("DEPRECATION")
            if (w.navigationBarColor != AndroidColor.TRANSPARENT) {
                w.navigationBarColor = AndroidColor.TRANSPARENT
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val lp = w.attributes
            if (lp.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS) {
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                w.attributes = lp
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val lp = w.attributes
            if (lp.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES) {
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                w.attributes = lp
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            w.isNavigationBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                val wm = w.windowManager
                if (blurBehind && wm != null && wm.isCrossWindowBlurEnabled) {
                    @Suppress("DEPRECATION")
                    if ((w.attributes.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND) == 0) {
                        w.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                    }
                    val lp = w.attributes
                    if (lp.blurBehindRadius != DIALOG_BLUR_BEHIND_RADIUS_PX) {
                        lp.blurBehindRadius = DIALOG_BLUR_BEHIND_RADIUS_PX
                        w.attributes = lp
                    }
                } else {
                    @Suppress("DEPRECATION")
                    if ((w.attributes.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND) != 0) {
                        w.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                    }
                }
            }
        }
        val controller = WindowCompat.getInsetsController(w, view)
        if (controller.isAppearanceLightStatusBars != !isDark) {
            controller.isAppearanceLightStatusBars = !isDark
        }
        if (controller.isAppearanceLightNavigationBars != !isDark) {
            controller.isAppearanceLightNavigationBars = !isDark
        }
    }
    remember(view, isDark, blurBehind) {
        (view.parent as? DialogWindowProvider)?.window?.let { apply(it, initEdgeToEdge = true) }
        true
    }
    SideEffect {
        (view.parent as? DialogWindowProvider)?.window?.let { apply(it, initEdgeToEdge = false) }
    }
}

/**
 * Custom Canvas-drawn studio spinner: hairline tonal track ring + smooth round-capped arc.
 * Reads animation phase strictly inside draw scope for zero recomposition overhead and respects
 * Android system animator-duration scale.
 *
 * Phase is driven by [rememberThrottledPulseState] (quantised 33 ms buckets, ~30 fps)
 * instead of a vsync-rate `rememberInfiniteTransition`: the previous 860 ms sweep was
 * written every vsync (120 Hz here), redrawing this leaf at full panel rate for the whole
 * time any spinner was on screen while a turn/tool was active. The read below stays in
 * the Canvas draw lambda (sole reader), so parents/transcript never recompose per frame;
 * with the 33 ms throttle they no longer redraw per vsync either. Gating is unchanged:
 * present only where callers compose it (streaming/running/loading states), static arc
 * when system animators are disabled, loop cancelled on dispose; with no vsync
 * (background/screen-off) the frame-bound ticker suspends, preserving 0-CPU idle.
 */
@Composable
fun PiSpinner(
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
    strokeWidth: Dp = 1.8.dp,
    color: Color = PiTheme.palette.accent,
) {
    val animEnabled = remember { ValueAnimator.areAnimatorsEnabled() }
    val angleState = rememberThrottledPulseState(
        active = animEnabled,
        initialValue = 0f,
        targetValue = 360f,
        durationMillis = 860,
        easing = LinearEasing,
        reverse = false,
    )
    val trackColor = color.copy(alpha = 0.16f)
    Canvas(
        modifier = modifier
            .size(size)
            .semantics {
                role = Role.ProgressBar
                progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
            },
    ) {
        val strokePx = strokeWidth.toPx()
        val inset = strokePx / 2f
        val arcSize = Size(
            (this.size.width - strokePx).coerceAtLeast(1f),
            (this.size.height - strokePx).coerceAtLeast(1f),
        )
        val topLeft = Offset(inset, inset)
        drawArc(
            color = trackColor,
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokePx),
        )
        drawArc(
            color = color,
            startAngle = (angleState?.value ?: -90f) - 90f,
            sweepAngle = 115f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokePx, cap = androidx.compose.ui.graphics.StrokeCap.Round),
        )
    }
}
