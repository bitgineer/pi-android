package app.pi.ui.components

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiRadius
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import androidx.compose.animation.animateContentSize

/**
 * Expressive segmented rounded card group (`20.dp` outer corners, `6.dp` inner seams, `2.dp` gap).
 *
 * The canonical grouped container across settings, runtime, sessions, workspace, models,
 * resources, and MCP screens. Each item in a group is its own physical ceramic tile with
 * spring press-scale and inner-corner morphing (`6.dp -> 12.dp`).
 */
enum class PiCardGroupPosition {
    Single,
    Top,
    Middle,
    Bottom;

    companion object {
        fun of(index: Int, count: Int): PiCardGroupPosition = when {
            count <= 1 -> Single
            index <= 0 -> Top
            index >= count - 1 -> Bottom
            else -> Middle
        }
    }
}

@Immutable
object PiCardGroupMetrics {
    val outerRadius: Dp = PiRadius.card
    val innerRadius: Dp = PiRadius.cardGroupInner
    val pressedInnerRadius: Dp = PiRadius.cardGroupPressedInner
    val itemGap: Dp = 2.dp
    val defaultPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 13.dp)
}

/** Static shape for a [PiCardGroupPosition] — ideal for 120Hz LazyColumn rows. */
fun piGroupItemShape(
    position: PiCardGroupPosition,
    outerRadius: Dp = PiCardGroupMetrics.outerRadius,
    innerRadius: Dp = PiCardGroupMetrics.innerRadius,
): RoundedCornerShape = when (position) {
    PiCardGroupPosition.Single -> RoundedCornerShape(outerRadius)
    PiCardGroupPosition.Top -> RoundedCornerShape(
        topStart = outerRadius,
        topEnd = outerRadius,
        bottomStart = innerRadius,
        bottomEnd = innerRadius,
    )
    PiCardGroupPosition.Middle -> RoundedCornerShape(innerRadius)
    PiCardGroupPosition.Bottom -> RoundedCornerShape(
        topStart = innerRadius,
        topEnd = innerRadius,
        bottomStart = outerRadius,
        bottomEnd = outerRadius,
    )
}

/**
 * DSL scope for composing a static [PiCardGroup] without manually tracking indices.
 */
class PiCardGroupScope internal constructor() {
    internal data class Entry(
        val key: Any?,
        val onClick: (() -> Unit)?,
        val enabled: Boolean,
        val depth: PiDepth,
        val containerColor: Color?,
        val borderColor: Color?,
        val contentPadding: PaddingValues,
        val haptic: PiHaptic,
        val content: @Composable ColumnScope.() -> Unit,
    )

    internal val entries = mutableListOf<Entry>()

    fun item(
        key: Any? = null,
        onClick: (() -> Unit)? = null,
        enabled: Boolean = true,
        depth: PiDepth = PiDepth.Card,
        containerColor: Color? = null,
        borderColor: Color? = null,
        contentPadding: PaddingValues = PiCardGroupMetrics.defaultPadding,
        haptic: PiHaptic = PiHaptic.Click,
        content: @Composable ColumnScope.() -> Unit,
    ) {
        entries += Entry(
            key = key,
            onClick = onClick,
            enabled = enabled,
            depth = depth,
            containerColor = containerColor,
            borderColor = borderColor,
            contentPadding = contentPadding,
            haptic = haptic,
            content = content,
        )
    }
}

/**
 * Segmented expressive card group with automatic outer/inner corner radii and 2dp inter-row gaps.
 */
@Composable
fun PiCardGroup(
    modifier: Modifier = Modifier,
    itemGap: Dp = PiCardGroupMetrics.itemGap,
    outerRadius: Dp = PiCardGroupMetrics.outerRadius,
    innerRadius: Dp = PiCardGroupMetrics.innerRadius,
    animateSize: Boolean = false,
    content: PiCardGroupScope.() -> Unit,
) {
    val scope = PiCardGroupScope().apply(content)
    val items = scope.entries
    if (items.isEmpty()) return

    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (animateSize) Modifier.animateContentSize(animationSpec = PiMotion.gentle()) else Modifier,
            ),
        verticalArrangement = Arrangement.spacedBy(itemGap),
    ) {
        items.forEachIndexed { index, entry ->
            val position = PiCardGroupPosition.of(index, items.size)
            key(entry.key ?: index) {
                PiCardGroupRow(
                    position = position,
                    onClick = entry.onClick,
                    enabled = entry.enabled,
                    depth = entry.depth,
                    containerColor = entry.containerColor ?: MaterialTheme.colorScheme.surfaceContainerLow,
                    borderColor = entry.borderColor,
                    contentPadding = entry.contentPadding,
                    outerRadius = outerRadius,
                    innerRadius = innerRadius,
                    haptic = entry.haptic,
                    content = entry.content,
                )
            }
        }
    }
}

/**
 * Single tile inside a [PiCardGroup] or a `LazyColumn` segmented list.
 *
 * When [onClick] is provided and [lightweight] is false, the tile responds to press with tactile
 * micro-scale and subtle inner-corner morphing (`5dp -> 12dp`) powered by [PiMotion.press].
 * When [lightweight] is true, zero animation states are allocated for 120Hz scrolling.
 */
@Composable
fun PiCardGroupRow(
    position: PiCardGroupPosition,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    depth: PiDepth = PiDepth.Card,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    borderColor: Color? = null,
    borderWidth: Dp = PiSpacing.hairlineThin,
    contentPadding: PaddingValues = PiCardGroupMetrics.defaultPadding,
    outerRadius: Dp = PiCardGroupMetrics.outerRadius,
    innerRadius: Dp = PiCardGroupMetrics.innerRadius,
    haptic: PiHaptic = PiHaptic.Click,
    lightweight: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val view = LocalView.current
    val resolvedDepth = if (lightweight) PiDepth.Flat else depth

    if (onClick != null) {
        val interaction = remember { MutableInteractionSource() }
        val shape = if (lightweight || position == PiCardGroupPosition.Single) {
            piGroupItemShape(position = position, outerRadius = outerRadius, innerRadius = innerRadius)
        } else {
            val pressed by interaction.collectIsPressedAsState()
            val targetInner = if (pressed && enabled) {
                PiCardGroupMetrics.pressedInnerRadius
            } else {
                innerRadius
            }
            val animatedInner by animateDpAsState(
                targetValue = targetInner,
                animationSpec = PiMotion.press(),
                label = "pi-group-corner",
            )
            piGroupItemShape(position = position, outerRadius = outerRadius, innerRadius = animatedInner)
        }
        Column(
            modifier = modifier
                .fillMaxWidth()
                .piPressScale(interaction, pressedScale = PiMotion.pressScaleSubtle, enabled = enabled)
                .piSurface(
                    depth = resolvedDepth,
                    shape = shape,
                    containerColor = containerColor,
                    borderColor = borderColor,
                    borderWidth = borderWidth,
                )
                .clickable(
                    interactionSource = interaction,
                    indication = LocalIndication.current,
                    enabled = enabled,
                    role = Role.Button,
                ) {
                    when (haptic) {
                        PiHaptic.Tick -> PiTactile.tick(view)
                        PiHaptic.Click -> PiTactile.click(view)
                        PiHaptic.Confirm -> PiTactile.confirm(view)
                        PiHaptic.Reject -> PiTactile.reject(view)
                        PiHaptic.None -> Unit
                    }
                    onClick()
                }
                .padding(contentPadding),
            content = content,
        )
    } else {
        val shape = piGroupItemShape(
            position = position,
            outerRadius = outerRadius,
            innerRadius = innerRadius,
        )
        Column(
            modifier = modifier
                .fillMaxWidth()
                .piSurface(
                    depth = resolvedDepth,
                    shape = shape,
                    containerColor = containerColor,
                    borderColor = borderColor,
                    borderWidth = borderWidth,
                )
                .padding(contentPadding),
            content = content,
        )
    }
}

