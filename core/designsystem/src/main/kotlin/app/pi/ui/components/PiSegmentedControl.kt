package app.pi.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme

/**
 * Unified expressive tactile segmented control with a recessed track, spring-sliding
 * ceramic thumb (`PiMotion.snap()`), specular rim, and tactile tick feedback.
 */
@Composable
fun PiSegmentedControl(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    if (options.isEmpty()) return
    val isDark = PiTheme.isDark
    val trackBg = if (isDark) {
        MaterialTheme.colorScheme.surfaceContainerLow
    } else {
        MaterialTheme.colorScheme.surfaceContainer
    }
    val activeBg = if (isDark) {
        MaterialTheme.colorScheme.surfaceContainerHighest
    } else {
        Color.White
    }
    val trackBorder = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.55f else 0.72f)
    val activeBorder = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.75f else 0.90f)

    val selectedIdx = options.indexOfFirst { it.first == selected }
    val trackShape = PiShapes.control
    val thumbShape = PiShapes.controlInner
    val view = LocalView.current

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .background(trackBg, trackShape)
            .piTrackRecess(trackShape, isDark)
            .border(PiSpacing.hairlineThin, trackBorder, trackShape)
            .padding(3.dp),
    ) {
        val count = options.size.coerceAtLeast(1)
        val gap = 3.dp
        val slotWidth = ((maxWidth - gap * (count - 1)) / count).coerceAtLeast(0.dp)
        val density = LocalDensity.current
        val stepPx = with(density) { (slotWidth + gap).toPx() }
        val thumbOffset = remember(count) { Animatable(if (selectedIdx >= 0) selectedIdx * stepPx else 0f) }
        var lastSelectedIdx by remember(count) { mutableIntStateOf(-1) }

        LaunchedEffect(selectedIdx, stepPx) {
            if (selectedIdx < 0) return@LaunchedEffect
            val targetPx = selectedIdx * stepPx
            if (lastSelectedIdx < 0 || lastSelectedIdx == selectedIdx) {
                // First layout or container width resize: snap cleanly without artificial sliding.
                thumbOffset.snapTo(targetPx)
            } else {
                thumbOffset.animateTo(targetPx, PiMotion.snap())
            }
            lastSelectedIdx = selectedIdx
        }

        if (selectedIdx >= 0) {
            Box(modifier = Modifier.matchParentSize()) {
                Box(
                    modifier = Modifier
                        .width(slotWidth)
                        .fillMaxHeight()
                        .graphicsLayer { translationX = thumbOffset.value }
                        .piThumbShadow(thumbShape, isDark)
                        .clip(thumbShape)
                        .background(activeBg)
                        .piSurfaceSpecularRim(thumbShape, isDark)
                        .border(PiSpacing.hairlineThin, activeBorder, thumbShape),
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(gap),
        ) {
            options.forEach { (wire, label) ->
                key(wire) {
                val active = wire == selected
                val interaction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(thumbShape)
                        .clickable(
                            interactionSource = interaction,
                            indication = null,
                            enabled = enabled,
                            role = Role.RadioButton,
                            onClick = {
                                if (!active) {
                                    PiTactile.tick(view)
                                    onSelect(wire)
                                }
                            },
                        )
                        .padding(horizontal = 8.dp, vertical = 8.5.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = PiTheme.text.meta.copy(
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = if (active) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                }
            }
        }
    }
}
