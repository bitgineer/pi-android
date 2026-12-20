package app.pi.ui.components

import android.animation.ValueAnimator
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme

private const val SKELETON_CYCLE_MS = 1280

/**
 * Shared drawing-phase shimmer progress `[0f..1f]`.
 *
 * Returns `null` when system animations are disabled (`ValueAnimator.areAnimatorsEnabled() == false`),
 * falling back to a calm static tonal block with zero animation loop overhead.
 */
@Composable
fun rememberPiShimmerPhase(): State<Float>? {
    val animEnabled = remember { ValueAnimator.areAnimatorsEnabled() }
    if (!animEnabled) return null
    return rememberInfiniteTransition(label = "pi-shimmer").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = SKELETON_CYCLE_MS, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "pi-shimmer-phase",
    )
}

/**
 * Drawing-phase tonal shimmer bone — reads [phase] strictly inside `drawBehind` so
 * animating skeletons trigger **zero recompositions** and **zero layout passes**.
 */
@Composable
fun PiSkeletonBlock(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(6.dp),
    phase: State<Float>? = rememberPiShimmerPhase(),
) {
    val isDark = PiTheme.isDark
    val baseColor = if (isDark) {
        MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.56f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.72f)
    }
    val highlightColor = if (isDark) {
        Color.White.copy(alpha = 0.08f)
    } else {
        Color.White.copy(alpha = 0.62f)
    }
    Box(
        modifier = modifier
            .clip(shape)
            .drawBehind {
                drawRect(color = baseColor)
                val p = phase?.value ?: return@drawBehind
                val w = size.width
                if (w <= 0f) return@drawBehind
                val band = (w * 0.55f).coerceAtLeast(48f)
                val startX = -band + (w + band * 2f) * p
                drawRect(
                    brush = Brush.linearGradient(
                        colors = listOf(Color.Transparent, highlightColor, Color.Transparent),
                        start = Offset(startX, 0f),
                        end = Offset(startX + band, size.height),
                    ),
                )
            },
    )
}

/**
 * Studio list-row skeleton matching canonical file / session / provider row rhythm.
 */
@Composable
fun PiSkeletonListRow(
    modifier: Modifier = Modifier,
    phase: State<Float>? = rememberPiShimmerPhase(),
    showLeading: Boolean = true,
    leadingRound: Boolean = false,
    titleFraction: Float = 0.58f,
    subtitleFraction: Float = 0.36f,
    showTrailing: Boolean = false,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (showLeading) {
            PiSkeletonBlock(
                modifier = Modifier.size(if (leadingRound) 30.dp else 22.dp),
                shape = if (leadingRound) CircleShape else RoundedCornerShape(6.dp),
                phase = phase,
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            PiSkeletonBlock(
                modifier = Modifier
                    .fillMaxWidth(titleFraction.coerceIn(0.25f, 0.92f))
                    .height(13.dp),
                phase = phase,
            )
            PiSkeletonBlock(
                modifier = Modifier
                    .fillMaxWidth(subtitleFraction.coerceIn(0.18f, 0.78f))
                    .height(10.dp),
                phase = phase,
            )
        }
        if (showTrailing) {
            PiSkeletonBlock(
                modifier = Modifier.size(width = 42.dp, height = 18.dp),
                shape = RoundedCornerShape(999.dp),
                phase = phase,
            )
        }
    }
}

/**
 * Hairline Studio skeleton card with N rows sharing a single synchronized shimmer phase.
 */
@Composable
fun PiSkeletonCard(
    rows: Int = 3,
    modifier: Modifier = Modifier,
    phase: State<Float>? = rememberPiShimmerPhase(),
    showLeading: Boolean = true,
    leadingRound: Boolean = false,
    showTrailing: Boolean = false,
    cornerRadius: Dp = 14.dp,
) {
    val palette = PiTheme.palette
    val titleWidths = remember { floatArrayOf(0.56f, 0.72f, 0.48f, 0.64f, 0.52f) }
    val subWidths = remember { floatArrayOf(0.36f, 0.44f, 0.30f, 0.38f, 0.32f) }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .piSurface(
                depth = PiDepth.Card,
                shape = RoundedCornerShape(cornerRadius),
                containerColor = palette.cardBg,
            ),
    ) {
        for (i in 0 until rows) {
            if (i > 0) {
                PiDivider(startInset = if (showLeading) 48.dp else 14.dp)
            }
            PiSkeletonListRow(
                phase = phase,
                showLeading = showLeading,
                leadingRound = leadingRound,
                titleFraction = titleWidths[i % titleWidths.size],
                subtitleFraction = subWidths[i % subWidths.size],
                showTrailing = showTrailing,
            )
        }
    }
}
