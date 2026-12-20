package app.pi.ui.blocks

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pi.i18n.tr
import app.pi.protocol.ErrorText
import app.pi.ui.chat.LocalMessageActions
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiTactile
import app.pi.ui.components.piInteractiveBackground
import app.pi.ui.components.piInteractiveSurface
import app.pi.ui.components.piSurface
import app.pi.ui.components.rememberPiClipboard
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import kotlinx.coroutines.delay

/**
 * 分级状态/错误块：
 * - [ErrorText.Kind.Aborted]（用户主动点停止）：平静单行微条 + 可选轻重试；
 * - [ErrorText.Kind.Truncated]（达到输出上限）：温和琥珀 12dp 陶瓷卡片 + 内嵌圆角语义竖轨；
 * - [ErrorText.Kind.Error]（真实请求/扩展/重试失败）：克制编辑感报错卡（12dp 陶瓷面 + 内嵌圆角红轨 + 一键复制错误/堆栈 + 细节折叠区 + 触感重试芯片）。
 */
@Composable
fun ErrorBlock(
    item: ErrorText,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val view = LocalView.current
    val actions = LocalMessageActions.current
    val canRetry = actions != null && actions.retryKey == item.key

    when (item.kind) {
        ErrorText.Kind.Aborted -> {
            val pillBg = remember(palette) { lerp(palette.pageBg, palette.cardBg, 0.55f) }
            BlockColumn(modifier) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 2.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(palette.muted.copy(alpha = 0.12f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = PiIcons.Stop,
                            contentDescription = null,
                            modifier = Modifier.size(9.dp),
                            tint = palette.muted.copy(alpha = 0.84f),
                        )
                    }
                    Text(
                        text = item.message.ifBlank { tr("已停止生成", "Generation stopped") },
                        modifier = Modifier.weight(1f),
                        style = PiTheme.text.meta,
                        color = palette.muted,
                    )
                    if (canRetry) {
                        Row(
                            modifier = Modifier
                                .piInteractiveBackground(
                                    color = pillBg,
                                    shape = RoundedCornerShape(8.dp),
                                    borderWidth = PiSpacing.hairlineThin,
                                    borderColor = palette.borderMuted.copy(alpha = 0.55f),
                                    role = Role.Button,
                                    onClickLabel = tr("重新生成", "Regenerate"),
                                    pressedScale = PiMotion.pressScale,
                                    haptic = PiHaptic.Click,
                                    onClick = { actions?.retry?.invoke() },
                                )
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = PiIcons.Replay,
                                contentDescription = null,
                                modifier = Modifier.size(11.5.dp),
                                tint = palette.muted,
                            )
                            Text(
                                text = tr("重新生成", "Regenerate"),
                                style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                                color = palette.muted,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            return
        }

        ErrorText.Kind.Truncated -> {
            val tone = palette.warning
            val cardBg = remember(palette, tone) { lerp(palette.cardBg, tone, 0.048f) }
            val shape = PiShapes.card
            BlockColumn(modifier) {
                Surface(
                    color = Color.Transparent,
                    contentColor = contentColorFor(cardBg),
                    shape = shape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .piSurface(
                            depth = PiDepth.Flat,
                            shape = shape,
                            containerColor = cardBg,
                            borderColor = tone.copy(alpha = 0.30f),
                            borderWidth = PiSpacing.hairlineThin,
                        ),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .drawBehind {
                                val barW = 2.5.dp.toPx()
                                val insetV = 8.dp.toPx()
                                val barH = (size.height - insetV * 2f).coerceAtLeast(10.dp.toPx())
                                drawRoundRect(
                                    color = tone.copy(alpha = 0.85f),
                                    topLeft = Offset(4.dp.toPx(), (size.height - barH) / 2f),
                                    size = Size(barW, barH),
                                    cornerRadius = CornerRadius(barW / 2f, barW / 2f),
                                )
                            }
                            .padding(start = 13.dp, end = 10.dp, top = 9.dp, bottom = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .clip(CircleShape)
                                .background(tone.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = PiIcons.Warning,
                                contentDescription = null,
                                modifier = Modifier.size(11.5.dp),
                                tint = tone,
                            )
                        }
                        Text(
                            text = item.message.ifBlank { tr("回复已达输出上限", "Response truncated at token limit") },
                            modifier = Modifier.weight(1f),
                            style = PiTheme.text.meta,
                            color = palette.text,
                        )
                        if (canRetry) {
                            RestrainedRetryChip(
                                label = tr("重试", "Retry"),
                                onClick = { actions?.retry?.invoke() },
                            )
                        }
                    }
                }
            }
            return
        }

        ErrorText.Kind.Error -> Unit
    }

    var expanded by rememberSaveable(item.key) { mutableStateOf(false) }
    val detail = item.detail
    val expandable = !detail.isNullOrBlank() || item.message.length > ERROR_PREVIEW_CHARS ||
        item.message.count { it == '\n' } >= ERROR_PREVIEW_LINES

    val copyText = remember(item.message, detail) {
        if (detail.isNullOrBlank()) item.message else "${item.message}\n\n$detail"
    }
    val clipboard = rememberPiClipboard()
    var copied by remember(item.key) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1_200L)
            copied = false
        }
    }

    val tone = palette.error
    val cardBg = remember(palette, tone) { lerp(palette.cardBg, tone, 0.048f) }
    val shape = PiShapes.card

    ToolActionMenu(command = null, output = copyText, fullOutputPath = null) {
        BlockColumn(modifier) {
            Surface(
                color = Color.Transparent,
                contentColor = contentColorFor(cardBg),
                shape = shape,
                modifier = Modifier
                    .fillMaxWidth()
                    .piSurface(
                        depth = PiDepth.Flat,
                        shape = shape,
                        containerColor = cardBg,
                        borderColor = tone.copy(alpha = 0.28f),
                        borderWidth = PiSpacing.hairlineThin,
                    ),
            ) {
                SelectableContent {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .drawBehind {
                                val barW = 2.5.dp.toPx()
                                val insetV = 10.dp.toPx()
                                val barH = (size.height - insetV * 2f).coerceAtLeast(14.dp.toPx())
                                drawRoundRect(
                                    color = tone.copy(alpha = 0.85f),
                                    topLeft = Offset(4.dp.toPx(), insetV.coerceAtMost((size.height - barH) / 2f)),
                                    size = Size(barW, barH),
                                    cornerRadius = CornerRadius(barW / 2f, barW / 2f),
                                )
                            }
                            .padding(start = 14.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        ToggleContent(
                            expanded = expanded,
                            onToggle = {
                                PiTactile.tick(view)
                                expanded = !expanded
                            },
                            enabled = expandable,
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(20.dp)
                                            .clip(CircleShape)
                                            .background(tone.copy(alpha = 0.14f)),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = PiIcons.Error,
                                            contentDescription = null,
                                            modifier = Modifier.size(12.dp),
                                            tint = tone,
                                        )
                                    }
                                    Text(
                                        text = tr("请求未完成", "Request failed"),
                                        style = PiTheme.text.meta.copy(fontWeight = FontWeight.SemiBold),
                                        color = tone,
                                        maxLines = 1,
                                    )
                                    Spacer(Modifier.weight(1f))
                                    if (copyText.isNotBlank()) {
                                        Box(
                                            modifier = Modifier
                                                .size(24.dp)
                                                .piInteractiveBackground(
                                                    color = if (copied) palette.success.copy(alpha = 0.14f) else Color.Transparent,
                                                    shape = RoundedCornerShape(6.dp),
                                                    role = Role.Button,
                                                    onClickLabel = tr("复制错误信息", "Copy error"),
                                                    pressedScale = PiMotion.pressScaleStrong,
                                                    haptic = PiHaptic.Confirm,
                                                    onClick = {
                                                        clipboard.copy(copyText)
                                                        copied = true
                                                    },
                                                ),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(
                                                imageVector = if (copied) PiIcons.Check else PiIcons.Copy,
                                                contentDescription = tr("复制", "Copy"),
                                                tint = if (copied) palette.success else palette.muted.copy(alpha = 0.72f),
                                                modifier = Modifier.size(13.dp),
                                            )
                                        }
                                    }
                                    if (expandable) {
                                        ExpandLabel(expanded, color = palette.muted)
                                    }
                                }

                                if (item.message.isNotBlank()) {
                                    ProseText(
                                        text = item.message,
                                        color = palette.text,
                                        maxLines = if (expanded) Int.MAX_VALUE else ERROR_PREVIEW_LINES,
                                    )
                                }

                                if (expanded && !detail.isNullOrBlank()) {
                                    val detailShape = RoundedCornerShape(8.dp)
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .piSurface(
                                                depth = PiDepth.Flat,
                                                shape = detailShape,
                                                containerColor = lerp(palette.pageBg, palette.cardBg, 0.35f),
                                                borderColor = palette.borderMuted.copy(alpha = 0.50f),
                                                borderWidth = PiSpacing.hairlineThin,
                                            )
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                    ) {
                                        MonoText(
                                            text = detail,
                                            color = palette.muted,
                                        )
                                    }
                                }
                            }
                        }

                        if (canRetry) {
                            Row(
                                modifier = Modifier.padding(top = 1.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RestrainedRetryChip(
                                    label = tr("重试上一条消息", "Retry last message"),
                                    onClick = { actions?.retry?.invoke() },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RestrainedRetryChip(
    label: String,
    onClick: () -> Unit,
) {
    val palette = PiTheme.palette
    val shape = RoundedCornerShape(8.dp)
    val bg = remember(palette) { lerp(palette.pageBg, palette.cardBg, 0.42f) }
    Row(
        modifier = Modifier
            .piInteractiveSurface(
                depth = PiDepth.Flat,
                shape = shape,
                containerColor = bg,
                borderColor = palette.borderMuted.copy(alpha = 0.65f),
                borderWidth = PiSpacing.hairlineThin,
                role = Role.Button,
                onClickLabel = label,
                pressedScale = PiMotion.pressScale,
                haptic = PiHaptic.Click,
                onClick = onClick,
            )
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(
            imageVector = PiIcons.Replay,
            contentDescription = null,
            modifier = Modifier.size(12.dp),
            tint = palette.text,
        )
        Text(
            text = label,
            style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
            color = palette.text,
            maxLines = 1,
        )
    }
}

private const val ERROR_PREVIEW_LINES = 3
private const val ERROR_PREVIEW_CHARS = 140
