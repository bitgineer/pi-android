package app.pi.ui.blocks

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pi.i18n.tr
import app.pi.protocol.ThinkingBlock
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiTactile
import app.pi.ui.components.PiType
import app.pi.ui.components.piSurface
import app.pi.ui.extension.LocalMarkdownTransform
import app.pi.ui.render.PiMarkdownText
import app.pi.ui.theme.LocalPiTextStyles
import app.pi.ui.theme.LocalPiTypographyProfile
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.PiThinkingLevel

/** 扩展给折叠思考块定的标题（已去掉颜色码）；null = 用 App 自己的措辞。 */
val LocalThinkingLabel = staticCompositionLocalOf<String?> { null }

/** 是否正渲染在「专注折叠」展开的时间轴内（外层节点已绘制状态圆点，避免思考行出现双圆点）。 */
internal val LocalInActivitySpine = staticCompositionLocalOf { false }

/**
 * 思考卡片 / 思考块：
 * - 独立呈现时是一张完整统一的高级陶瓷卡（12dp 圆角、语义轻描边、状态信标 + 等级徽章 + 平滑旋转箭头）；
 * - 流式思考且折叠态时，固定单行实时预览最新一行思路（高度恒定，不引起滚动跳动）；
 * - 展开正文收纳在同一张卡片的细分割线下方，带思考等级色左侧细轨，视觉整体不散架；
 * - 嵌入「专注折叠」时间轴内时自动切换为无外框紧凑步骤行，与时间轴节点自然对齐。
 */
@Composable
fun ThinkingBlockBlock(
    item: ThinkingBlock,
    modifier: Modifier = Modifier,
    defaultExpanded: Boolean = false,
    onToggleOverride: (() -> Unit)? = null,
) {
    val palette = PiTheme.palette
    val view = LocalView.current
    val inActivitySpine = LocalInActivitySpine.current
    var localExpanded by rememberSaveable(item.key, defaultExpanded) { mutableStateOf(defaultExpanded) }
    val expanded = if (onToggleOverride != null) defaultExpanded else localExpanded
    val pen = palette.thinking(item.level ?: "medium")
    val levelLabel = item.level?.takeIf { it.isNotBlank() }?.let { PiThinkingLevel.fromWire(it).label }
    val custom = LocalThinkingLabel.current
    val duration = if (item.streaming) null else item.elapsedMs?.let { formatDuration(it) }
    val headline = custom ?: when {
        item.streaming -> tr("思考中…", "Thinking…")
        duration != null -> tr("已思考 $duration", "Thought for $duration")
        else -> tr("已思考", "Thought")
    }

    val livePeek = remember(item.text, item.streaming, expanded) {
        if (item.streaming && !expanded && item.text.isNotBlank()) {
            extractLiveThinkingPreview(item.text)
        } else {
            ""
        }
    }

    val pulse: State<Float>? = if (!inActivitySpine && item.streaming && android.animation.ValueAnimator.areAnimatorsEnabled()) {
        rememberInfiniteTransition(label = "think-pulse").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(THINK_PULSE_MS, easing = PiMotion.emphasized),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "think-pulse-phase",
        )
    } else {
        null
    }
    val turn by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = PiMotion.tweenQuick(),
        label = "think-chevron",
    )

    val onToggle: () -> Unit = {
        PiTactile.tick(view)
        if (onToggleOverride != null) {
            onToggleOverride()
        } else {
            localExpanded = !localExpanded
        }
    }

    if (inActivitySpine) {
        ThinkingSpineItem(
            item = item,
            headline = headline,
            levelLabel = levelLabel,
            livePeek = livePeek,
            pen = pen,
            expanded = expanded,
            chevronRotation = turn,
            onToggle = onToggle,
            modifier = modifier,
        )
        return
    }

    val cardBg = remember(palette, item.streaming, expanded, pen) {
        when {
            item.streaming -> lerp(palette.cardBg, pen, 0.08f)
            expanded -> palette.cardBg
            else -> lerp(palette.pageBg, palette.cardBg, 0.72f)
        }
    }
    val borderColor = remember(palette, item.streaming, expanded, pen) {
        when {
            item.streaming -> pen.copy(alpha = 0.44f)
            expanded -> lerp(palette.borderMuted, pen, 0.20f).copy(alpha = 0.56f)
            else -> palette.borderMuted.copy(alpha = 0.50f)
        }
    }
    val dividerColor = remember(palette, pen) {
        lerp(palette.borderMuted, pen, 0.16f).copy(alpha = 0.34f)
    }

    val compactPill = !expanded && livePeek.isEmpty()
    BlockColumn(modifier) {
        Column(
            modifier = (if (compactPill) Modifier else Modifier.fillMaxWidth())
                .piSurface(
                    depth = PiDepth.Flat,
                    shape = if (compactPill) PiShapes.chip else PiShapes.card,
                    containerColor = cardBg,
                    borderColor = borderColor,
                    borderWidth = if (item.streaming) 0.85.dp else PiSpacing.hairlineThin,
                ),
        ) {
            ToggleContent(expanded = expanded, onToggle = onToggle) {
                Column(modifier = if (compactPill) Modifier else Modifier.fillMaxWidth()) {
                    Row(
                        modifier = (if (compactPill) Modifier else Modifier.fillMaxWidth())
                            .padding(
                                horizontal = if (compactPill) 10.dp else 12.dp,
                                vertical = if (compactPill) 6.dp else 9.dp,
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        ThinkingBeacon(
                            streaming = item.streaming,
                            pen = pen,
                            pulse = pulse,
                        )
                        Text(
                            text = headline,
                            style = PiTheme.text.meta.copy(
                                fontWeight = FontWeight.Medium,
                                fontFeatureSettings = "tnum",
                            ),
                            color = if (item.streaming) palette.text else palette.text.copy(alpha = 0.86f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (levelLabel != null) {
                            ThinkingLevelPill(label = levelLabel, pen = pen)
                        }
                    }

                    if (livePeek.isNotEmpty()) {
                        Text(
                            text = livePeek,
                            style = PiTheme.text.meta,
                            color = palette.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 37.dp, end = 12.dp, bottom = 9.dp),
                        )
                    }

                    // LazyColumn 内不做多帧高度缩展动画：避免与 TranscriptRowAnchor / TailFollow 拉扯。
                    if (expanded) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(PiSpacing.hairlineThin)
                                .background(dividerColor),
                        )
                        ThinkingExpandedBody(
                            item = item,
                            railColor = pen.copy(alpha = 0.38f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ThinkingSpineItem(
    item: ThinkingBlock,
    headline: String,
    levelLabel: String?,
    livePeek: String,
    pen: Color,
    expanded: Boolean,
    chevronRotation: Float,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val pillBg = remember(palette, item.streaming, expanded, pen) {
        when {
            item.streaming -> lerp(palette.cardBg, pen, 0.08f)
            expanded -> lerp(palette.cardBg, palette.text, 0.03f)
            else -> Color.Transparent
        }
    }
    ToggleContent(
        expanded = expanded,
        onToggle = onToggle,
        modifier = modifier,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(pillBg)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = headline,
                    style = PiTheme.text.meta.copy(
                        fontWeight = if (item.streaming) FontWeight.Medium else FontWeight.Normal,
                        fontFeatureSettings = "tnum",
                    ),
                    color = if (item.streaming) palette.text else palette.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (levelLabel != null) {
                    ThinkingLevelPill(label = levelLabel, pen = pen)
                }
                Spacer(Modifier.weight(1f))
                Icon(
                    imageVector = PiIcons.ChevronRight,
                    contentDescription = if (expanded) tr("收起思考", "Collapse thinking") else tr("展开思考", "Expand thinking"),
                    modifier = Modifier
                        .size(13.dp)
                        .graphicsLayer { rotationZ = chevronRotation },
                    tint = palette.dim,
                )
            }
            if (livePeek.isNotEmpty()) {
                Text(
                    text = livePeek,
                    style = PiType.caption,
                    color = palette.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 6.dp, end = 6.dp, bottom = 3.dp),
                )
            }
            if (expanded) {
                ThinkingExpandedBody(
                    item = item,
                    railColor = pen.copy(alpha = 0.34f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 6.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                )
            }
        }
    }
}

@Composable
internal fun ThinkingBeacon(
    streaming: Boolean,
    pen: Color,
    pulse: State<Float>?,
) {
    if (streaming) {
        Box(
            modifier = Modifier.size(18.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(16.dp)
                    .graphicsLayer {
                        val phase = pulse?.value ?: 0.5f
                        val s = 0.72f + phase * 0.38f
                        scaleX = s
                        scaleY = s
                        alpha = 0.34f - phase * 0.22f
                    }
                    .clip(CircleShape)
                    .background(pen),
            )
            Box(
                modifier = Modifier
                    .size(6.5.dp)
                    .graphicsLayer {
                        val phase = pulse?.value ?: 0.7f
                        alpha = 0.72f + phase * 0.28f
                    }
                    .clip(CircleShape)
                    .background(pen),
            )
        }
    } else {
        Box(
            modifier = Modifier
                .size(18.dp)
                .clip(CircleShape)
                .background(pen.copy(alpha = 0.13f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = PiIcons.Brain,
                contentDescription = null,
                modifier = Modifier.size(11.dp),
                tint = pen.copy(alpha = 0.90f),
            )
        }
    }
}

@Composable
internal fun ThinkingLevelPill(
    label: String,
    pen: Color,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(pen.copy(alpha = 0.11f))
            .padding(horizontal = 6.dp, vertical = 1.5.dp),
    ) {
        Text(
            text = label,
            style = PiType.monoSmall.copy(fontWeight = FontWeight.Medium),
            color = pen.copy(alpha = 0.88f),
            maxLines = 1,
        )
    }
}

@Composable
private fun ThinkingExpandedBody(
    item: ThinkingBlock,
    railColor: Color,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val transform = LocalMarkdownTransform.current
    val transformed = if (item.streaming || item.text.isEmpty() || transform == null) {
        item.text
    } else {
        val asyncTransformed by produceState(item.text, item.key, item.text, transform) {
            value = transform.transform(item.text, "assistant-thinking", item.key)
        }
        asyncTransformed
    }
    val bodyText = transformed.ifEmpty {
        if (item.streaming) tr("正在思考…", "Thinking…") else tr("（无思考内容）", "(No thinking content)")
    }
    val baseProfile = PiTheme.typography
    val thinkingProfile = remember(baseProfile) { baseProfile.forThinking() }
    val bodyColor = palette.thinkingBodyOnCanvas.copy(alpha = 0.88f)
    val bodyContent: @Composable () -> Unit = {
        CompositionLocalProvider(
            LocalPiTypographyProfile provides thinkingProfile,
            LocalPiTextStyles provides thinkingProfile.styles,
        ) {
            PiMarkdownText(
                markdown = bodyText,
                textColor = bodyColor,
                streaming = item.streaming,
                modifier = modifier
                    .clipToBounds()
                    .drawBehind {
                        val w = THINK_STRIPE_WIDTH.toPx()
                        drawRoundRect(
                            color = railColor,
                            topLeft = Offset(0f, 1.dp.toPx()),
                            size = Size(w, (size.height - 2.dp.toPx()).coerceAtLeast(0f)),
                            cornerRadius = CornerRadius(w / 2f, w / 2f),
                        )
                    }
                    .padding(start = THINK_BODY_INDENT),
            )
        }
    }
    // 流式期间不包裹 SelectionContainer，避免每个思考 token 都触发选择注册表重算与闪烁。
    if (item.streaming) {
        bodyContent()
    } else {
        SelectableContent { bodyContent() }
    }
}

private fun extractLiveThinkingPreview(text: String): String {
    var end = text.length
    while (end > 0) {
        val nl = text.lastIndexOf('\n', end - 1)
        val start = if (nl < 0) 0 else nl + 1
        val line = text.substring(start, end).trim()
        if (line.isNotEmpty()) {
            val cleaned = line
                .trimStart('#', '>', '-', '*', '`', ' ')
                .replace("**", "")
                .trim()
            if (cleaned.isNotEmpty()) return cleaned
        }
        if (nl < 0) break
        end = nl
    }
    return ""
}

internal val THINK_STRIPE_WIDTH = 2.dp

/** 思考圆点的呼吸周期：一次状态动画的时长，不是手势曲线，保留原值。 */
internal const val THINK_PULSE_MS = 900

internal val THINK_BODY_INDENT = 11.dp
