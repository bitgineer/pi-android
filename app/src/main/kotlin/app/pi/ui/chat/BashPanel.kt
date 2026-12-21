package app.pi.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pi.i18n.tr
import app.pi.ui.BashRun
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiHairline
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcon
import app.pi.ui.components.PiIconSize
import app.pi.ui.components.PiIconTile
import app.pi.ui.components.PiIcons
import app.pi.ui.components.piClickable
import app.pi.ui.components.piSurface
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiPalette
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiTheme

/**
 * `!` / `!!` 终端命令执行浮卡：清晰区分「进入上下文（bashMode 绿）」与「仅本地（dim）」，
 * 支持实时滚动输出、一键中断与结果收起。
 */
@Composable
fun BashPanel(
    run: BashRun,
    onAbort: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val accent = if (run.excludeFromContext) palette.muted else palette.bashMode
    val scopeLabel = if (run.excludeFromContext) tr("仅本地", "Local only") else tr("进上下文", "In context")
    val status = statusText(run)
    val recessedBg = androidx.compose.ui.graphics.lerp(palette.pageBg, palette.cardBg, 0.35f)
    val cardBorder = if (run.running) accent.copy(alpha = 0.45f) else palette.borderMuted.copy(alpha = 0.60f)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .piSurface(
                depth = if (run.running) PiDepth.Floating else PiDepth.Raised,
                shape = PiShapes.card,
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                borderColor = cardBorder,
                borderWidth = 0.5.dp,
            ),
    ) {
            // 顶部命令头：干净底色 + 语义色 `$` 前缀 + 运行转环 + 细框操作钮
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 11.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (run.running) {
                    app.pi.ui.components.PiSpinner(
                        size = 14.dp,
                        strokeWidth = 1.6.dp,
                        color = accent,
                    )
                } else {
                    PiIcon(
                        icon = PiIcons.Terminal,
                        size = PiIconSize.Inline,
                        tint = accent,
                        contentDescription = null,
                    )
                }
                Text(
                    text = "$ ${run.command}",
                    modifier = Modifier.weight(1f),
                    style = PiTheme.text.monoSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = palette.text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = scopeLabel,
                    modifier = Modifier
                        .piSurface(
                            depth = PiDepth.Flat,
                            shape = RoundedCornerShape(6.dp),
                            containerColor = recessedBg,
                            borderColor = palette.borderMuted.copy(alpha = 0.50f),
                        )
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    style = PiTheme.text.monoSmall,
                    color = if (run.excludeFromContext) palette.muted else accent,
                    maxLines = 1,
                )
                if (run.output.isNotEmpty()) {
                    val context = androidx.compose.ui.platform.LocalContext.current
                    val copyLabel = tr("复制输出", "Copy output")
                    PiIconTile(
                        icon = PiIcons.Copy,
                        modifier = Modifier.piClickable(
                            role = Role.Button,
                            onClickLabel = copyLabel,
                            pressedScale = PiMotion.pressScaleStrong,
                            haptic = PiHaptic.Tick,
                            onClick = {
                                val cm = context.getSystemService(android.content.ClipboardManager::class.java)
                                cm?.setPrimaryClip(android.content.ClipData.newPlainText("bash", run.output))
                            },
                        ),
                        size = 28.dp,
                        iconSize = 13.dp,
                        tone = palette.muted,
                        containerColor = recessedBg,
                        shape = CircleShape,
                        contentDescription = copyLabel,
                    )
                }
                if (run.running) {
                    val stopLabel = tr("停止命令", "Stop command")
                    PiIconTile(
                        icon = PiIcons.Stop,
                        modifier = Modifier.piClickable(
                            role = Role.Button,
                            onClickLabel = stopLabel,
                            pressedScale = PiMotion.pressScaleStrong,
                            haptic = PiHaptic.Reject,
                            onClick = onAbort,
                        ),
                        size = 28.dp,
                        iconSize = 15.dp,
                        tone = palette.error,
                        containerColor = recessedBg,
                        shape = CircleShape,
                        contentDescription = stopLabel,
                    )
                } else {
                    val closeLabel = tr("关闭输出", "Close output")
                    PiIconTile(
                        icon = PiIcons.Close,
                        modifier = Modifier.piClickable(
                            role = Role.Button,
                            onClickLabel = closeLabel,
                            pressedScale = PiMotion.pressScaleStrong,
                            haptic = PiHaptic.Tick,
                            onClick = onDismiss,
                        ),
                        size = 28.dp,
                        iconSize = 14.dp,
                        tone = palette.muted,
                        containerColor = recessedBg,
                        shape = CircleShape,
                        contentDescription = closeLabel,
                    )
                }
            }

            // 输出区（流式增长时自动滚底）
            if (run.output.isNotEmpty()) {
                val outputScroll = rememberScrollState()
                androidx.compose.runtime.LaunchedEffect(run.output.length) {
                    outputScroll.scrollTo(outputScroll.maxValue)
                }
                PiHairline()
                Text(
                    text = run.output,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .verticalScroll(outputScroll)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    style = PiTheme.text.monoSmall,
                    color = palette.muted,
                )
            }

            // 状态尾注（运行中 / 取消 / 报错 / 截断时展示）
            if (status != null) {
                val tone = statusTone(run, palette)
                PiHairline()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(5.5.dp)
                            .clip(CircleShape)
                            .background(tone),
                    )
                    Text(
                        text = status,
                        style = PiTheme.text.meta,
                        color = palette.muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
    }
}

private fun statusText(run: BashRun): String? {
    val scope = if (run.excludeFromContext) {
        tr("不进上下文", "Excluded from context")
    } else {
        tr("将随下条消息进入上下文", "Included in next message context")
    }
    if (run.running) return tr("命令执行中 · $scope", "Running · $scope")
    val parts = buildList {
        if (run.cancelled) {
            add(tr("已取消", "Cancelled"))
        } else {
            run.exitCode?.takeIf { it != 0 }?.let { add(tr("退出码 $it", "Exit code $it")) }
        }
        if (run.truncated) {
            add(
                run.fullOutputPath?.let { tr("输出被截断，完整输出：$it", "Output truncated, full output: $it") }
                    ?: run.fullOutputError?.let { tr("输出被截断，未能保存完整输出：$it", "Output truncated, could not save full output: $it") }
                    ?: tr("输出被截断", "Output truncated"),
            )
        }
    }
    if (parts.isEmpty()) return null
    return (parts + scope).joinToString(" · ")
}

private fun statusTone(run: BashRun, palette: PiPalette): Color = when {
    run.running -> palette.accent
    run.cancelled -> palette.warning
    run.exitCode != null && run.exitCode != 0 -> palette.error
    else -> palette.warning
}
