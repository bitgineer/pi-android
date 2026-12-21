package app.pi.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme

private val CHIP_SHAPE = PiShapes.chip

/**
 * Unified tactile filter / selection chip backed by [piSurface].
 *
 * Selected chips lift slightly (`PiDepth.Card`) with a tinted accent border and crisp specular
 * catchlight; unselected chips sit cleanly at `PiDepth.Flat` with press micro-scale and tick haptic.
 */
@Composable
fun PiChip(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    glyph: String? = null,
    leadingIcon: ImageVector? = null,
    enabled: Boolean = true,
    accentColor: Color? = null,
) {
    val palette = PiTheme.palette
    val view = LocalView.current
    val interaction = remember { MutableInteractionSource() }
    val tone = accentColor ?: palette.accent

    val bg by animateColorAsState(
        targetValue = if (selected) {
            tone.copy(alpha = if (PiTheme.isDark) 0.18f else 0.13f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        animationSpec = PiMotion.tweenQuick(),
        label = "pi-chip-bg",
    )
    val border by animateColorAsState(
        targetValue = if (selected) {
            tone.copy(alpha = 0.56f)
        } else {
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.72f)
        },
        animationSpec = PiMotion.tweenQuick(),
        label = "pi-chip-border",
    )
    val fg = if (selected) tone else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.84f)

    Row(
        modifier = modifier
            .graphicsLayer { alpha = if (enabled) 1f else 0.45f }
            .piPressScale(interaction, pressedScale = PiMotion.pressScale, enabled = enabled)
            .height(34.dp)
            .piSurface(
                depth = if (selected && enabled) PiDepth.Card else PiDepth.Flat,
                shape = CHIP_SHAPE,
                containerColor = bg,
                borderColor = border,
                borderWidth = if (selected) 1.dp else PiSpacing.hairlineThin,
            )
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.Button,
            ) {
                PiTactile.tick(view)
                onClick()
            }
            .padding(horizontal = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (leadingIcon != null) {
            PiIcon(leadingIcon, size = PiIconSize.Inline, tint = fg, contentDescription = null)
        }
        if (!glyph.isNullOrEmpty()) {
            Text(
                text = glyph,
                style = PiTheme.text.monoSmall,
                color = fg,
                maxLines = 1,
            )
        }
        Text(
            text = text,
            style = PiTheme.text.meta.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
