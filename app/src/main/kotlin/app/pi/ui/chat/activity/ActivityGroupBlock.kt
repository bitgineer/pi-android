package app.pi.ui.chat.activity

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import app.pi.i18n.PiLocale
import app.pi.i18n.tr
import app.pi.protocol.BranchSummary
import app.pi.protocol.PiImage
import app.pi.protocol.ThinkingBlock
import app.pi.protocol.ToolCall
import app.pi.protocol.ToolDiff
import app.pi.protocol.ToolStatus
import app.pi.protocol.TranscriptItem
import app.pi.ui.blocks.BlockColumn
import app.pi.ui.blocks.BlockRenderer
import app.pi.ui.blocks.DiffStatsBadges
import app.pi.ui.blocks.LocalInActivitySpine
import app.pi.ui.blocks.ToggleContent
import app.pi.ui.blocks.CompactActivityImageStrip
import app.pi.ui.blocks.formatDuration
import app.pi.ui.blocks.toolBlocked
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcon
import app.pi.ui.components.PiIconSize
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiTactile
import app.pi.ui.components.piInteractiveBackground
import app.pi.ui.components.piSurface
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.PiShapes

internal val ACTIVITY_CARD_SHAPE = PiShapes.card
internal val SPINE_RAIL_X = 7.dp
internal val SPINE_CONTENT_INDENT = 20.dp
private const val MAX_TRAIL_DOTS = 12

/**
 * 专注折叠过程卡（`app.appearance.toolDisplayMode == "compact"`）：
 *
 * 将一次回复前的思考与多步工具执行收纳进**同一张一体化的过程卡片**中：
 * - 运行态：双环呼吸信标 + 当前动作实时播报 + 固定单行步骤圆点进度轨迹（零跳动）；
 * - 定稿折叠态：自然标题 + 语义分类徽章流（思考/读/搜/改/写/命令/+N -M/异常，绝不因省略号截断看不清）；
 * - 异常保护：有失败步骤时在卡内嵌淡红错误摘要条；工具返回的图片在折叠态也直接展示；
 * - 展开态：顶栏与细分割线下方无缝承接同一张卡片内的时间轴脊柱，并附「展开全部步骤 / 收起步骤」一键开关。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ActivityGroupBlock(
    group: ChatRow.ActivityGroup,
    pairedDiffByCallId: StableToolDiffMap,
    modifier: Modifier = Modifier,
    hideThinking: Boolean = false,
    defaultExpanded: Boolean = false,
    showBilledCost: Boolean = false,
    showTimestamps: Boolean = false,
    onBranchClick: ((BranchSummary) -> Unit)? = null,
    onForkFromMessage: ((String) -> Unit)? = null,
    onImageClick: ((List<PiImage>, Int) -> Unit)? = null,
    nowMs: Long? = null,
    onToggleOverride: (() -> Unit)? = null,
) {
    val palette = PiTheme.palette
    val view = LocalView.current
    val summary = group.summary
    var localExpanded by rememberSaveable(group.key, defaultExpanded) { mutableStateOf(defaultExpanded) }
    val expanded = if (onToggleOverride != null) defaultExpanded else localExpanded

    val pulse: State<Float>? = if (summary.isRunning && android.animation.ValueAnimator.areAnimatorsEnabled()) {
        rememberInfiniteTransition(label = "activity-pulse").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(860, easing = PiMotion.emphasized),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "activity-pulse-phase",
        )
    } else {
        null
    }
    val chevronAngle by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = PiMotion.tweenQuick(),
        label = "activity-chevron",
    )

    val hasError = summary.failedCount > 0
    val activeTone = if (summary.activeStepKind == ActiveStepKind.Thinking) {
        palette.thinking("medium")
    } else {
        palette.accent
    }

    val containerBg = remember(palette, summary.isRunning, expanded, activeTone) {
        when {
            summary.isRunning -> lerp(palette.cardBg, activeTone, 0.055f)
            expanded -> palette.cardBg
            else -> lerp(palette.pageBg, palette.cardBg, 0.72f)
        }
    }
    val borderColor = remember(palette, summary.isRunning, expanded, activeTone) {
        when {
            summary.isRunning -> activeTone.copy(alpha = 0.44f)
            expanded -> palette.borderMuted.copy(alpha = 0.64f)
            else -> palette.borderMuted.copy(alpha = 0.52f)
        }
    }
    val dividerColor = remember(palette) {
        palette.borderMuted.copy(alpha = 0.34f)
    }

    val isMultiBreakdown = !summary.isRunning && (
        summary.singleToolName == null ||
            hasError ||
            summary.rejectedCount > 0 ||
            summary.stepCount > 2
        )

    val headline = remember(summary, isMultiBreakdown, PiLocale.isZh) {
        when {
            summary.isRunning -> formatActivityHeadline(summary)
            !isMultiBreakdown -> formatActivityHeadline(summary)
            summary.rejectedCount > 0 -> tr(
                "执行了 ${summary.stepCount} 步 · ${summary.rejectedCount} 项未执行",
                "${summary.stepCount} steps · ${summary.rejectedCount} blocked",
            )
            else -> tr(
                "完成了 ${summary.stepCount} 步操作",
                "Completed ${summary.stepCount} steps",
            )
        }
    }

    val durationText = remember(summary.totalElapsedMs, summary.isRunning) {
        if (summary.isRunning) {
            null
        } else {
            summary.totalElapsedMs?.takeIf { it >= 1_000L }?.let { formatDuration(it) }
        }
    }

    BlockColumn(modifier) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .piSurface(
                        depth = PiDepth.Flat,
                        shape = ACTIVITY_CARD_SHAPE,
                        containerColor = containerBg,
                        borderColor = borderColor,
                        borderWidth = if (summary.isRunning) 0.85.dp else PiSpacing.hairlineThin,
                    ),
            ) {
                // Header zone: wrapped in ToggleContent so expanding/collapsing holds viewport
                // anchor & tail-follow rock-steady with zero jump.
                ToggleContent(
                    expanded = expanded,
                    onToggle = {
                        PiTactile.tick(view)
                        if (onToggleOverride != null) {
                            onToggleOverride()
                        } else {
                            localExpanded = !localExpanded
                        }
                    },
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ActivityStatusEmblem(
                                isRunning = summary.isRunning,
                                activeTone = activeTone,
                                pulse = pulse,
                            )
                            Spacer(Modifier.width(9.dp))
                            Text(
                                text = headline,
                                modifier = Modifier.weight(1f),
                                style = PiTheme.text.meta.copy(
                                    fontWeight = FontWeight.Medium,
                                    fontFeatureSettings = "tnum",
                                ),
                                color = when {
                                    summary.isRunning -> palette.text
                                    hasError -> palette.text
                                    else -> palette.text.copy(alpha = 0.88f)
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (!isMultiBreakdown && (summary.totalAdded > 0 || summary.totalRemoved > 0)) {
                                Spacer(Modifier.width(8.dp))
                                DiffStatsBadges(summary.totalAdded, summary.totalRemoved)
                            }
                            if (durationText != null) {
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = durationText,
                                    style = PiTheme.text.monoSmall.copy(fontFeatureSettings = "tnum"),
                                    color = palette.muted.copy(alpha = 0.86f),
                                    maxLines = 1,
                                )
                            }
                            Spacer(Modifier.width(6.dp))
                            PiIcon(
                                icon = PiIcons.ChevronRight,
                                modifier = Modifier.graphicsLayer { rotationZ = chevronAngle },
                                size = PiIconSize.Inline,
                                tint = if (summary.isRunning) activeTone.copy(alpha = 0.85f) else palette.muted,
                                contentDescription = if (expanded) tr("收起执行过程", "Collapse activity") else tr("展开执行过程", "Expand activity"),
                            )
                        }

                        // Running live progress dot trail: constant 1-line height, zero layout jump.
                        if (summary.isRunning && !expanded && group.items.size > 1) {
                            Spacer(Modifier.height(7.dp))
                            RunningStepTrail(
                                items = group.items,
                                pulse = pulse,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 29.dp),
                            )
                        }

                        // Settled semantic breakdown chips: scannable at a glance without ellipsis.
                        if (isMultiBreakdown && !expanded) {
                            Spacer(Modifier.height(7.dp))
                            ActivityBreakdownStrip(
                                summary = summary,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 29.dp),
                            )
                        }


                    }
                }

                // Unified expanded timeline inside the exact same card shell.
                if (expanded) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(PiSpacing.hairlineThin)
                            .background(dividerColor),
                    )


                    val railColor = palette.borderMuted.copy(alpha = 0.58f)
                    val lastIdx = group.items.lastIndex
                    CompositionLocalProvider(LocalInActivitySpine provides true) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clipToBounds()
                                .padding(horizontal = 10.dp, vertical = 9.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            group.items.forEachIndexed { idx, child ->
                                val isLiveNode = (child is ThinkingBlock && child.streaming) ||
                                    (child is ToolCall && child.status == ToolStatus.Pending)
                                key(child.key) {
                                    ActivitySpineStep(
                                        child = child,
                                        hasAbove = idx > 0,
                                        hasBelow = idx < lastIdx,
                                        railColor = railColor,
                                        pulse = if (isLiveNode) pulse else null,
                                        hideThinking = hideThinking,
                                        showBilledCost = showBilledCost,
                                        showTimestamps = showTimestamps,
                                        onBranchClick = onBranchClick,
                                        onForkFromMessage = onForkFromMessage,
                                        onImageClick = onImageClick,
                                        nowMs = if (child is ToolCall && child.status == ToolStatus.Pending) nowMs else null,
                                        pairedDiff = (child as? ToolCall)?.let { pairedDiffByCallId[it.toolCallId] },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Surface screenshots / returned tool images even while the process trace is collapsed.
            if (!expanded && summary.images.isNotEmpty()) {
                val screenWidthDp = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp
                val stripMaxWidthDp = (screenWidthDp.dp - PiSpacing.pageHorizontal * 2).coerceAtLeast(160.dp)
                Spacer(Modifier.height(6.dp))
                CompactActivityImageStrip(
                    images = summary.images,
                    maxWidthDp = stripMaxWidthDp,
                    onImageClick = onImageClick,
                )
            }
        }
    }
}

@Composable
private fun ActivitySpineStep(
    child: TranscriptItem,
    hasAbove: Boolean,
    hasBelow: Boolean,
    railColor: Color,
    pulse: State<Float>?,
    hideThinking: Boolean,
    showBilledCost: Boolean,
    showTimestamps: Boolean,
    onBranchClick: ((BranchSummary) -> Unit)?,
    onForkFromMessage: ((String) -> Unit)?,
    onImageClick: ((List<PiImage>, Int) -> Unit)?,
    nowMs: Long?,
    pairedDiff: ToolDiff?,
) {
    val nodeColor = stepNodeColor(child)
    val isLiveNode = (child is ThinkingBlock && child.streaming) ||
        (child is ToolCall && child.status == ToolStatus.Pending)
    val isErrorNode = child is ToolCall && child.status == ToolStatus.Error && !toolBlocked(child.output)
    val dotTopDp = if (child is ThinkingBlock) 9.dp else 13.dp
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                if (!hasAbove && !hasBelow) return@drawBehind
                val x = SPINE_RAIL_X.toPx()
                val stroke = 1.dp.toPx()
                val dotTop = dotTopDp.toPx()
                val dotBottom = (dotTopDp + 6.dp).toPx()
                val halo = 2.5.dp.toPx()
                if (hasAbove) {
                    drawLine(
                        color = railColor,
                        start = Offset(x, -5.dp.toPx()),
                        end = Offset(x, (dotTop - halo).coerceAtLeast(0f)),
                        strokeWidth = stroke,
                    )
                }
                if (hasBelow) {
                    val startY = dotBottom + halo
                    if (size.height > startY) {
                        drawLine(
                            color = railColor,
                            start = Offset(x, startY),
                            end = Offset(x, size.height),
                            strokeWidth = stroke,
                        )
                    }
                }
            },
    ) {
        Box(
            modifier = Modifier
                .padding(start = 1.dp, top = dotTopDp - 3.dp)
                .size(12.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (isLiveNode || isErrorNode) {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .graphicsLayer {
                            alpha = if (isLiveNode) {
                                0.16f + (pulse?.value ?: 0.5f) * 0.22f
                            } else {
                                0.18f
                            }
                        }
                        .clip(CircleShape)
                        .background(nodeColor),
                )
            }
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(nodeColor),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = SPINE_CONTENT_INDENT),
        ) {
            BlockRenderer(
                item = child,
                hideThinking = hideThinking,
                thinkingDefaultExpanded = false,
                toolsDefaultExpanded = false,
                showBilledCost = showBilledCost,
                showTimestamps = showTimestamps,
                onBranchClick = onBranchClick,
                onForkFromMessage = onForkFromMessage,
                onImageClick = onImageClick,
                nowMs = nowMs,
                pairedDiff = pairedDiff,
            )
        }
    }
}

@Composable
internal fun ActivityStatusEmblem(
    isRunning: Boolean,
    activeTone: Color,
    pulse: State<Float>?,
) {
    val palette = PiTheme.palette
    if (isRunning) {
        Box(
            modifier = Modifier.size(20.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(18.dp)
                    .graphicsLayer {
                        val phase = pulse?.value ?: 0.5f
                        val s = 0.72f + phase * 0.36f
                        scaleX = s
                        scaleY = s
                        alpha = 0.32f - phase * 0.20f
                    }
                    .clip(CircleShape)
                    .background(activeTone),
            )
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .graphicsLayer {
                        val phase = pulse?.value ?: 0.7f
                        alpha = 0.72f + phase * 0.28f
                    }
                    .clip(CircleShape)
                    .background(activeTone),
            )
        }
    } else {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(palette.success.copy(alpha = 0.13f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = PiIcons.Check,
                contentDescription = null,
                modifier = Modifier.size(11.dp),
                tint = palette.success,
            )
        }
    }
}

@Composable
private fun RunningStepTrail(
    items: List<TranscriptItem>,
    pulse: State<Float>?,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val overflow = (items.size - MAX_TRAIL_DOTS).coerceAtLeast(0)
    val visible = if (overflow > 0) items.takeLast(MAX_TRAIL_DOTS) else items
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (overflow > 0) {
            Text(
                text = "+$overflow",
                style = PiTheme.text.monoSmall.copy(fontFeatureSettings = "tnum"),
                color = palette.dim,
                maxLines = 1,
            )
        }
        visible.forEach { step ->
            val color = stepNodeColor(step)
            val live = (step is ThinkingBlock && step.streaming) ||
                (step is ToolCall && step.status == ToolStatus.Pending)
            Box(
                modifier = Modifier
                    .size(if (live) 6.5.dp else 5.dp)
                    .graphicsLayer {
                        alpha = if (live) 0.55f + (pulse?.value ?: 0.5f) * 0.45f else 0.85f
                    }
                    .clip(CircleShape)
                    .background(color),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActivityBreakdownStrip(
    summary: ActivitySummary,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val neutralBg = remember(palette) { lerp(palette.cardBg, palette.text, 0.052f) }
    val thinkColor = palette.thinking("medium")
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (summary.thinkingCount > 0) {
            BreakdownChip(
                icon = PiIcons.Brain,
                label = if (summary.thinkingCount == 1) tr("思考", "Thought") else tr("思考 ${summary.thinkingCount}", "Thought ${summary.thinkingCount}"),
                tint = thinkColor,
                containerColor = thinkColor.copy(alpha = 0.11f),
            )
        }
        if (summary.readCount > 0) {
            BreakdownChip(
                icon = PiIcons.FileText,
                label = tr("读 ${summary.readCount}", "Read ${summary.readCount}"),
                tint = palette.muted,
                containerColor = neutralBg,
            )
        }
        if (summary.searchCount > 0) {
            BreakdownChip(
                icon = PiIcons.Search,
                label = tr("搜 ${summary.searchCount}", "Search ${summary.searchCount}"),
                tint = palette.muted,
                containerColor = neutralBg,
            )
        }
        if (summary.editCount > 0) {
            BreakdownChip(
                icon = PiIcons.Edit,
                label = tr("改 ${summary.editCount}", "Edit ${summary.editCount}"),
                tint = palette.muted,
                containerColor = neutralBg,
            )
        }
        if (summary.writeCount > 0) {
            BreakdownChip(
                icon = PiIcons.File,
                label = tr("写 ${summary.writeCount}", "Write ${summary.writeCount}"),
                tint = palette.muted,
                containerColor = neutralBg,
            )
        }
        if (summary.shellCount > 0) {
            BreakdownChip(
                icon = PiIcons.Terminal,
                label = tr("命令 ${summary.shellCount}", "Shell ${summary.shellCount}"),
                tint = palette.muted,
                containerColor = neutralBg,
            )
        }
        if (summary.otherToolCount > 0) {
            BreakdownChip(
                icon = PiIcons.Build,
                label = tr("工具 ${summary.otherToolCount}", "Tools ${summary.otherToolCount}"),
                tint = palette.muted,
                containerColor = neutralBg,
            )
        }
        if (summary.totalAdded > 0 || summary.totalRemoved > 0) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(neutralBg)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                DiffStatsBadges(summary.totalAdded, summary.totalRemoved)
            }
        }
        if (summary.failedCount > 0) {
            BreakdownChip(
                icon = PiIcons.Info,
                label = tr("${summary.failedCount} 异常", "${summary.failedCount} non-zero"),
                tint = palette.muted,
                containerColor = neutralBg,
            )
        } else if (summary.rejectedCount > 0) {
            BreakdownChip(
                icon = PiIcons.Warning,
                label = tr("${summary.rejectedCount} 未执行", "${summary.rejectedCount} blocked"),
                tint = palette.warning,
                containerColor = palette.warning.copy(alpha = 0.11f),
            )
        }
    }
}

@Composable
private fun BreakdownChip(
    icon: ImageVector,
    label: String,
    tint: Color,
    containerColor: Color,
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(containerColor)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.5.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(10.5.dp),
            tint = tint.copy(alpha = 0.88f),
        )
        Text(
            text = label,
            style = PiTheme.text.monoSmall.copy(
                fontWeight = FontWeight.Medium,
                fontFeatureSettings = "tnum",
            ),
            color = tint,
            maxLines = 1,
        )
    }
}

@Composable
internal fun stepNodeColor(item: TranscriptItem) = when (item) {
    is ThinkingBlock -> PiTheme.palette.thinking(item.level ?: "medium").copy(
        alpha = if (item.streaming) 0.96f else 0.72f,
    )
    is ToolCall -> when (item.status) {
        ToolStatus.Pending -> PiTheme.palette.accent
        ToolStatus.Error -> if (toolBlocked(item.output)) PiTheme.palette.warning else PiTheme.palette.error
        ToolStatus.Success -> PiTheme.palette.success.copy(alpha = 0.80f)
    }
    is ToolDiff -> PiTheme.palette.toolDiffAdded.copy(alpha = 0.84f)
    else -> PiTheme.palette.muted.copy(alpha = 0.65f)
}

internal fun formatActivityHeadline(s: ActivitySummary): String {
    if (s.isRunning) {
        val action = when (s.activeStepKind) {
            ActiveStepKind.Thinking -> tr("正在思考…", "Thinking…")
            ActiveStepKind.Read -> s.activeTarget?.let { tr("正在读取 $it", "Reading $it") }
                ?: tr("正在读取文件", "Reading file")
            ActiveStepKind.Edit -> s.activeTarget?.let { tr("正在修改 $it", "Editing $it") }
                ?: tr("正在修改文件", "Editing file")
            ActiveStepKind.Write -> s.activeTarget?.let { tr("正在写入 $it", "Writing $it") }
                ?: tr("正在写入文件", "Writing file")
            ActiveStepKind.Search -> s.activeTarget?.let { tr("正在搜索 $it", "Searching $it") }
                ?: tr("正在搜索代码", "Searching")
            ActiveStepKind.Browse -> s.activeTarget?.let { tr("正在查看 $it", "Listing $it") }
                ?: tr("正在查看目录", "Listing directory")
            ActiveStepKind.Shell -> s.activeTarget?.let { tr("正在运行 $it", "Running $it") }
                ?: tr("正在运行命令", "Running command")
            ActiveStepKind.Other, null -> s.activeToolName?.takeIf { it.isNotBlank() }?.let {
                tr("正在执行 $it", "Running $it")
            } ?: tr("正在处理…", "Working…")
        }
        return if (s.stepCount > 1) {
            "$action · ${tr("第 ${s.stepCount} 步", "step ${s.stepCount}")}"
        } else {
            action
        }
    }

    // Crisp single-tool natural phrasing when only one tool ran in this group.
    if (s.singleToolName != null && s.failedCount == 0 && s.rejectedCount == 0) {
        val t = s.singleToolTarget
        val singlePhrase = when (s.singleToolName) {
            "read" -> t?.let { tr("读取了 $it", "Read $it") } ?: tr("读取了 1 个文件", "Read 1 file")
            "edit" -> t?.let { tr("修改了 $it", "Edited $it") } ?: tr("修改了 1 个文件", "Edited 1 file")
            "write" -> t?.let { tr("写入了 $it", "Wrote $it") } ?: tr("写入了 1 个文件", "Wrote 1 file")
            "grep" -> t?.let { tr("搜索了 $it", "Searched $it") } ?: tr("搜索了代码", "Searched code")
            "find" -> t?.let { tr("查找了 $it", "Found $it") } ?: tr("查找了文件", "Found files")
            "ls" -> t?.let { tr("查看了 $it", "Listed $it") } ?: tr("查看了目录", "Listed directory")
            "bash", "powershell" -> t?.let { tr("运行了 $it", "Ran $it") } ?: tr("运行了命令", "Ran command")
            else -> tr("执行了 ${s.singleToolName}", "Ran ${s.singleToolName}")
        }
        return if (s.thinkingCount > 0) {
            "${tr("思考", "Thought")} · $singlePhrase"
        } else {
            singlePhrase
        }
    }

    val categories = buildList {
        if (s.readCount > 0) add("read" to s.readCount)
        if (s.searchCount > 0) add("search" to s.searchCount)
        if (s.editCount > 0) add("edit" to s.editCount)
        if (s.writeCount > 0) add("write" to s.writeCount)
        if (s.shellCount > 0) add("shell" to s.shellCount)
        if (s.otherToolCount > 0) add("other" to s.otherToolCount)
    }
    val compactLabels = categories.size >= 3
    val parts = ArrayList<String>()
    if (s.thinkingCount > 0) {
        parts += if (s.thinkingCount == 1) tr("思考", "Thought") else tr("思考 ${s.thinkingCount}", "Thought ${s.thinkingCount}")
    }
    for ((kind, n) in categories) {
        parts += when (kind) {
            "read" -> if (compactLabels) tr("读 $n", "Read $n") else tr("读取 $n 个文件", if (n == 1) "Read 1 file" else "Read $n files")
            "search" -> if (compactLabels) tr("搜 $n", "Search $n") else tr("搜索 $n 次", if (n == 1) "Searched 1×" else "Searched ${n}×")
            "edit" -> if (compactLabels) tr("改 $n", "Edit $n") else tr("修改 $n 处", if (n == 1) "Edited 1" else "Edited $n")
            "write" -> if (compactLabels) tr("写 $n", "Write $n") else tr("写入 $n 个文件", if (n == 1) "Wrote 1 file" else "Wrote $n files")
            "shell" -> if (compactLabels) tr("命令 $n", "Shell $n") else tr("运行 $n 条命令", if (n == 1) "Ran 1 cmd" else "Ran $n cmds")
            else -> if (compactLabels) tr("工具 $n", "Tools $n") else tr("调用 $n 次工具", if (n == 1) "1 tool" else "$n tools")
        }
    }
    if (s.failedCount > 0) {
        parts += tr("${s.failedCount} 项失败", "${s.failedCount} failed")
    } else if (s.rejectedCount > 0) {
        parts += tr("${s.rejectedCount} 项未执行", "${s.rejectedCount} blocked")
    }
    return if (parts.isEmpty()) {
        tr("已完成 ${s.stepCount} 步", "${s.stepCount} steps")
    } else {
        parts.joinToString(" · ")
    }
}
