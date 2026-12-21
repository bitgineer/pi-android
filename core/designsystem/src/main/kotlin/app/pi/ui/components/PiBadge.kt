package app.pi.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.pi.ui.theme.PiFontFeatures
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme

/**
 * Design System 3.0 unified editorial metadata, semantic status badge, hairline divider,
 * and inline callout banner primitives.
 *
 * Replaces fragmented `TagPill` / `PiSettingsBadge` / raw `HorizontalDivider` / ad-hoc
 * error boxes across feature screens.
 */

/**
 * Clean unboxed editorial metadata line separated by middots (`·`) with tabular numerals.
 *
 * Use this for passive metadata (disk sizes, timestamps, context windows, counts, pricing)
 * instead of wrapping static numbers or labels in noisy bordered pill capsules.
 */
@Composable
fun PiMetaLine(
    items: List<String>,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    maxLines: Int = 2,
) {
    val clean = items.map { it.trim() }.filter { it.isNotEmpty() }
    if (clean.isEmpty()) return
    Text(
        text = clean.joinToString(" · "),
        modifier = modifier,
        style = PiTheme.text.meta.copy(fontFeatureSettings = PiFontFeatures.TABULAR),
        color = color,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * Restrained 2027 semantic status indicator (optional live dot + concise label + tabular numerals).
 *
 * Reserve for genuine semantic state (Active, Ready, Connected, Warning, Error). When [tone] is
 * neutral (`PiTheme.palette.muted`), renders with a quiet tonal surface and ultra-fine hairline so
 * it never shouts above primary titles.
 */
@Composable
fun PiStatusBadge(
    label: String,
    tone: Color = PiTheme.palette.muted,
    modifier: Modifier = Modifier,
    dot: Boolean = false,
    glyph: String? = null,
    pill: Boolean = false,
) {
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val isNeutral = tone == palette.muted || tone == palette.dim
    val shape = if (pill) PiShapes.badge else PiShapes.tag
    val bg = if (isNeutral) {
        MaterialTheme.colorScheme.surfaceContainerHigh
    } else {
        tone.copy(alpha = if (isDark) 0.16f else 0.10f)
    }
    val borderColor = if (isNeutral) {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
    } else {
        tone.copy(alpha = if (isDark) 0.34f else 0.24f)
    }
    val fg = if (isNeutral) MaterialTheme.colorScheme.onSurfaceVariant else tone

    Row(
        modifier = modifier
            .clip(shape)
            .background(bg)
            .border(PiSpacing.hairlineThin, borderColor, shape)
            .padding(horizontal = if (dot) 7.dp else 7.dp, vertical = 2.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (dot) {
            Box(
                Modifier
                    .size(5.5.dp)
                    .clip(CircleShape)
                    .background(fg),
            )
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
            text = label,
            style = PiTheme.text.meta.copy(
                fontWeight = FontWeight.Medium,
                fontFeatureSettings = PiFontFeatures.TABULAR,
            ),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Single authoritative 0.5dp ceramic hairline divider (`outlineVariant` at 55% opacity).
 */
@Composable
fun PiHairline(
    modifier: Modifier = Modifier,
    insetStart: Dp = 0.dp,
    insetEnd: Dp = 0.dp,
) {
    HorizontalDivider(
        modifier = modifier.padding(start = insetStart, end = insetEnd),
        thickness = PiSpacing.hairlineThin,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
    )
}

/**
 * Unified 2027 ceramic inline banner for status notices, warnings, and recoverable errors.
 *
 * Uses a calm tinted container (`PiShapes.cardInner`) with a crisp all-around 0.5dp hairline
 * border (never thick left accent stripes), an optional icon, concise copy, and optional action/dismiss.
 */
@Composable
fun PiInlineBanner(
    text: String,
    modifier: Modifier = Modifier,
    title: String? = null,
    tone: Color = PiTheme.palette.accent,
    icon: ImageVector? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
) {
    val isDark = PiTheme.isDark
    val bg = tone.copy(alpha = if (isDark) 0.14f else 0.08f)
    val border = tone.copy(alpha = if (isDark) 0.32f else 0.24f)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .piSurface(
                depth = PiDepth.Flat,
                shape = PiShapes.cardInner,
                containerColor = bg,
                borderColor = border,
            )
            .padding(horizontal = 13.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (icon != null) {
            PiIcon(
                icon = icon,
                size = PiIconSize.Control,
                tint = tone,
                contentDescription = null,
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (!title.isNullOrBlank()) {
                Text(
                    text = title,
                    style = PiType.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = text,
                style = PiTheme.text.meta,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            PiTextAction(
                label = actionLabel,
                onClick = onAction,
                tone = tone,
            )
        }
        if (onDismiss != null) {
            PiIconSquareButton(
                icon = PiIcons.Close,
                contentDescription = null,
                onClick = onDismiss,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                size = 32.dp,
                iconSize = 15.dp,
            )
        }
    }
}
