package app.pi.ui.blocks

import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pi.i18n.tr
import app.pi.protocol.CompactionMarker
import app.pi.ui.components.PiBilledCostLine
import app.pi.ui.components.PiDepth
import app.pi.ui.components.rememberThrottledPulseState
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiTactile
import app.pi.ui.components.piSurface
import app.pi.ui.render.PiMarkdownText
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme

/**
 * `compaction` 上下文压缩摘要卡：
 * 一体化 12dp 陶瓷卡片（语义状态顶栏 + 释放 token 数值徽章 + 细分割线 + 折叠预览/展开 Markdown 正文）。
 */
@Composable
fun CompactionBlock(
    item: CompactionMarker,
    modifier: Modifier = Modifier,
    showBilledCost: Boolean = false,
) {
    val palette = PiTheme.palette
    val view = LocalView.current
    var expanded by rememberSaveable(item.key) { mutableStateOf(false) }
    val isRunning = item.status == CompactionMarker.Status.Running
    val accentColor = when (item.status) {
        CompactionMarker.Status.Failed -> palette.error
        CompactionMarker.Status.Aborted -> palette.warning
        else -> palette.customMessageLabel
    }
    val label = when (item.status) {
        CompactionMarker.Status.Running -> tr("正在压缩上下文…", "Compacting context…")
        CompactionMarker.Status.Done -> tr("上下文已压缩", "Context compacted")
        CompactionMarker.Status.Aborted -> tr("压缩已中止", "Compaction aborted")
        CompactionMarker.Status.Failed -> tr("压缩失败", "Compaction failed")
    }
    val tokensFreed = item.tokensFreed
    val caption = when {
        item.status == CompactionMarker.Status.Failed && !item.errorMessage.isNullOrBlank() ->
            item.errorMessage.orEmpty()
        isRunning ->
            tr("pi 正在总结更早的对话", "pi is summarizing earlier conversation") + (item.reason?.let { " · $it" } ?: "")
        else -> item.reason?.let { tr("原因：$it", "Reason: $it") } ?: ""
    }

    // 30 Hz-quantised pulse (was vsync-rate infiniteTransition): same gate/range/duration,
    // still read only in graphicsLayer below, redraws ~30x/s not ~120x/s.
    val pulse: State<Float>? = rememberThrottledPulseState(
        active = isRunning && android.animation.ValueAnimator.areAnimatorsEnabled(),
        initialValue = 0.35f,
        targetValue = 1f,
        durationMillis = 850,
        easing = PiMotion.emphasized,
        reverse = true,
    )

    val bodyBg = remember(palette, accentColor, item.status) {
        when (item.status) {
            CompactionMarker.Status.Failed -> lerp(palette.cardBg, palette.error, 0.045f)
            CompactionMarker.Status.Aborted -> lerp(palette.cardBg, palette.warning, 0.045f)
            else -> lerp(palette.cardBg, palette.customMessageBg, 0.28f)
        }
    }
    val headerBg = remember(palette, accentColor, item.status) {
        when (item.status) {
            CompactionMarker.Status.Failed -> lerp(palette.cardBg, palette.error, 0.085f)
            CompactionMarker.Status.Aborted -> lerp(palette.cardBg, palette.warning, 0.085f)
            else -> lerp(palette.cardBg, palette.customMessageBg, 0.52f)
        }
    }
    val borderColor = remember(palette, accentColor) {
        lerp(palette.borderMuted, accentColor, 0.24f).copy(alpha = 0.54f)
    }
    val dividerColor = remember(palette, accentColor) {
        lerp(palette.borderMuted, accentColor, 0.16f).copy(alpha = 0.34f)
    }
    val hasBody = caption.isNotEmpty() || item.summary.isNotEmpty() || showBilledCost

    BlockColumn(modifier) {
        SelectableContent {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .piSurface(
                        depth = PiDepth.Flat,
                        shape = PiShapes.card,
                        containerColor = bodyBg,
                        borderColor = borderColor,
                        borderWidth = PiSpacing.hairlineThin,
                    ),
            ) {
                ToggleContent(
                    expanded = expanded,
                    onToggle = {
                        PiTactile.tick(view)
                        expanded = !expanded
                    },
                    enabled = item.summary.isNotEmpty(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(headerBg)
                            .padding(horizontal = 12.dp, vertical = 8.5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .graphicsLayer { alpha = pulse?.value ?: 1f }
                                .clip(CircleShape)
                                .background(accentColor.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = when (item.status) {
                                    CompactionMarker.Status.Failed -> PiIcons.Error
                                    CompactionMarker.Status.Aborted -> PiIcons.Warning
                                    else -> PiIcons.Compress
                                },
                                contentDescription = null,
                                modifier = Modifier.size(11.dp),
                                tint = accentColor,
                            )
                        }
                        CardChip(text = label, color = accentColor)
                        if (tokensFreed != null) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(palette.success.copy(alpha = 0.11f))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = tr("释放 ${formatTokens(tokensFreed)}", "-${formatTokens(tokensFreed)}"),
                                    style = PiTheme.text.monoSmall.copy(
                                        fontWeight = FontWeight.Medium,
                                        fontFeatureSettings = "tnum",
                                    ),
                                    color = palette.success,
                                    maxLines = 1,
                                )
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        if (item.summary.isNotEmpty()) ExpandLabel(expanded)
                    }

                    if (hasBody) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(PiSpacing.hairlineThin)
                                .background(dividerColor),
                        )
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (caption.isNotEmpty()) {
                                Text(
                                    text = caption,
                                    modifier = Modifier.fillMaxWidth(),
                                    style = PiTheme.text.meta,
                                    color = palette.muted,
                                )
                            }
                            if (item.summary.isNotEmpty()) {
                                if (expanded) {
                                    val transform = app.pi.ui.extension.LocalMarkdownTransform.current
                                    val transformedSummary by produceState(item.summary, item.key, item.summary, transform) {
                                        value = if (item.summary.isEmpty() || transform == null) {
                                            item.summary
                                        } else {
                                            transform.transform(item.summary, "summary", item.key)
                                        }
                                    }
                                    PiMarkdownText(
                                        markdown = transformedSummary,
                                        modifier = Modifier.fillMaxWidth(),
                                        textColor = palette.customMessageText,
                                        immediate = true,
                                    )
                                } else {
                                    ProseText(
                                        text = item.summary,
                                        modifier = Modifier.fillMaxWidth(),
                                        color = palette.customMessageText,
                                        maxLines = COLLAPSED_SUMMARY_LINES,
                                    )
                                }
                            }
                            if (showBilledCost) {
                                PiBilledCostLine(
                                    label = "Compaction",
                                    usage = item.usage,
                                    modifier = Modifier.fillMaxWidth().padding(top = PiSpacing.tiny),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private const val COLLAPSED_SUMMARY_LINES = 2
