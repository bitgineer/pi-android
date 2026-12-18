package app.pi.ui.blocks

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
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
import app.pi.ui.chat.LazyMessageActionTarget
import app.pi.ui.chat.MessageRole
import app.pi.ui.chat.activity.ActiveStepKind
import app.pi.ui.chat.activity.ActivitySliceCardMeta
import app.pi.ui.chat.activity.ActivityStatusEmblem
import app.pi.ui.chat.activity.LazyChatItem
import app.pi.ui.chat.activity.SPINE_CONTENT_INDENT
import app.pi.ui.chat.activity.SPINE_RAIL_X
import app.pi.ui.chat.activity.formatActivityHeadline
import app.pi.ui.chat.activity.stepNodeColor
import app.pi.ui.components.PiIcon
import app.pi.ui.components.PiIconSize
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiTactile
import app.pi.ui.render.PiMarkdownVirtualChunk
import app.pi.ui.render.piMarkdownSpacing
import app.pi.ui.render.withStreamingCursor
import app.pi.ui.theme.LocalPiTextStyles
import app.pi.ui.theme.LocalPiTypographyProfile
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.PiThinkingLevel

private val CARD_CORNER_RADIUS = 12.dp

/**
 * Draws one seamless vertical slice of a rounded ceramic card directly onto Canvas (`drawBehind`)
 * without clipping a giant multi-screen `Column`. Middle slices issue 1 `drawRect` + 2 `drawLine`s,
 * keeping GPU frame time constant at 120 FPS even across 200+ virtualized chunks.
 */
private fun Modifier.cardSliceChrome(
    bgColor: Color,
    borderColor: Color,
    borderWidth: Dp,
    roundTop: Boolean,
    roundBottom: Boolean,
): Modifier = drawBehind {
    val w = size.width
    val h = size.height
    if (w <= 0f || h <= 0f) return@drawBehind
    val sw = borderWidth.toPx()
    val half = sw / 2f
    val r = CARD_CORNER_RADIUS.toPx().coerceAtMost(minOf(w, h) / 2f)

    if (!roundTop && !roundBottom) {
        drawRect(color = bgColor, topLeft = Offset.Zero, size = Size(w, h))
        drawLine(color = borderColor, start = Offset(half, 0f), end = Offset(half, h), strokeWidth = sw)
        drawLine(color = borderColor, start = Offset(w - half, 0f), end = Offset(w - half, h), strokeWidth = sw)
        return@drawBehind
    }

    val topR = if (roundTop) CornerRadius(r, r) else CornerRadius.Zero
    val botR = if (roundBottom) CornerRadius(r, r) else CornerRadius.Zero
    val fillPath = Path().apply {
        addRoundRect(
            RoundRect(
                left = 0f,
                top = 0f,
                right = w,
                bottom = h,
                topLeftCornerRadius = topR,
                topRightCornerRadius = topR,
                bottomRightCornerRadius = botR,
                bottomLeftCornerRadius = botR,
            ),
        )
    }
    drawPath(fillPath, color = bgColor)

    val stroke = Stroke(width = sw)
    if (roundTop && roundBottom) {
        val borderPath = Path().apply {
            addRoundRect(
                RoundRect(
                    left = half,
                    top = half,
                    right = w - half,
                    bottom = h - half,
                    topLeftCornerRadius = topR,
                    topRightCornerRadius = topR,
                    bottomRightCornerRadius = botR,
                    bottomLeftCornerRadius = botR,
                ),
            )
        }
        drawPath(borderPath, color = borderColor, style = stroke)
    } else if (roundTop) {
        val arcR = (r - half).coerceAtLeast(0f)
        val borderPath = Path().apply {
            moveTo(half, h)
            lineTo(half, half + arcR)
            if (arcR > 0f) {
                arcTo(
                    rect = Rect(half, half, half + arcR * 2f, half + arcR * 2f),
                    startAngleDegrees = 180f,
                    sweepAngleDegrees = 90f,
                    forceMoveTo = false,
                )
            }
            lineTo(w - half - arcR, half)
            if (arcR > 0f) {
                arcTo(
                    rect = Rect(w - half - arcR * 2f, half, w - half, half + arcR * 2f),
                    startAngleDegrees = 270f,
                    sweepAngleDegrees = 90f,
                    forceMoveTo = false,
                )
            }
            lineTo(w - half, h)
        }
        drawPath(borderPath, color = borderColor, style = stroke)
    } else {
        val arcR = (r - half).coerceAtLeast(0f)
        val borderPath = Path().apply {
            moveTo(half, 0f)
            lineTo(half, h - half - arcR)
            if (arcR > 0f) {
                arcTo(
                    rect = Rect(half, h - half - arcR * 2f, half + arcR * 2f, h - half),
                    startAngleDegrees = 180f,
                    sweepAngleDegrees = -90f,
                    forceMoveTo = false,
                )
            }
            lineTo(w - half - arcR, h - half)
            if (arcR > 0f) {
                arcTo(
                    rect = Rect(w - half - arcR * 2f, h - half - arcR * 2f, w - half, h - half),
                    startAngleDegrees = 90f,
                    sweepAngleDegrees = -90f,
                    forceMoveTo = false,
                )
            }
            lineTo(w - half, 0f)
        }
        drawPath(borderPath, color = borderColor, style = stroke)
    }
}

@Composable
private fun activityCardPalette(
    isRunning: Boolean,
    activeStepKind: ActiveStepKind?,
): Triple<Color, Color, Dp> {
    val palette = PiTheme.palette
    val activeTone = if (activeStepKind == ActiveStepKind.Thinking) {
        palette.thinking("medium")
    } else {
        palette.accent
    }
    val containerBg = remember(palette, isRunning, activeTone) {
        if (isRunning) lerp(palette.cardBg, activeTone, 0.055f) else palette.cardBg
    }
    val borderColor = remember(palette, isRunning, activeTone) {
        if (isRunning) activeTone.copy(alpha = 0.44f) else palette.borderMuted.copy(alpha = 0.64f)
    }
    val borderWidth = if (isRunning) 0.85.dp else PiSpacing.hairlineThin
    return Triple(containerBg, borderColor, borderWidth)
}

@Composable
private fun thinkingCardPalette(
    streaming: Boolean,
    pen: Color,
): Triple<Color, Color, Dp> {
    val palette = PiTheme.palette
    val cardBg = remember(palette, streaming, pen) {
        if (streaming) lerp(palette.cardBg, pen, 0.08f) else palette.cardBg
    }
    val borderColor = remember(palette, streaming, pen) {
        if (streaming) pen.copy(alpha = 0.44f) else lerp(palette.borderMuted, pen, 0.20f).copy(alpha = 0.56f)
    }
    val borderWidth = if (streaming) 0.85.dp else PiSpacing.hairlineThin
    return Triple(cardBg, borderColor, borderWidth)
}

// ------------------------------------------------------------------ Standalone & Spine Thinking Slices

@Composable
internal fun ThinkingVirtualHeaderSlice(
    slice: LazyChatItem.ThinkingHeader,
    onToggle: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val view = LocalView.current
    val pen = palette.thinking(slice.level ?: "medium")
    val levelLabel = slice.level?.takeIf { it.isNotBlank() }?.let { PiThinkingLevel.fromWire(it).label }
    val custom = LocalThinkingLabel.current
    val duration = if (slice.streaming) null else slice.elapsedMs?.let { formatDuration(it) }
    val headline = custom ?: when {
        slice.streaming -> tr("思考中…", "Thinking…")
        duration != null -> tr("已思考 $duration", "Thought for $duration")
        else -> tr("已思考", "Thought")
    }
    val pulse: State<Float>? = if (slice.streaming && android.animation.ValueAnimator.areAnimatorsEnabled()) {
        rememberInfiniteTransition(label = "think-vhdr-pulse").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(THINK_PULSE_MS, easing = PiMotion.emphasized),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "think-vhdr-pulse-phase",
        )
    } else {
        null
    }

    val meta = slice.inActivityGroup
    if (meta != null) {
        val (cardBg, borderColor, borderWidth) = activityCardPalette(meta.groupRunning, meta.activeStepKind)
        val railColor = palette.borderMuted.copy(alpha = 0.58f)
        val nodeColor = pen.copy(alpha = if (slice.streaming) 0.96f else 0.72f)
        val pillBg = remember(palette, slice.streaming, pen) {
            if (slice.streaming) lerp(palette.cardBg, pen, 0.08f) else lerp(palette.cardBg, palette.text, 0.03f)
        }
        val topPad = if (meta.hasAbove) 5.dp else 9.dp
        val bottomPad = if (!slice.hasBodyChunks && meta.isLastInCard) 9.dp else 0.dp
        BlockColumn(modifier) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .cardSliceChrome(
                        bgColor = cardBg,
                        borderColor = borderColor,
                        borderWidth = borderWidth,
                        roundTop = false,
                        roundBottom = !slice.hasBodyChunks && meta.isLastInCard,
                    )
                    .padding(start = 10.dp, end = 10.dp, top = topPad, bottom = bottomPad)
                    .drawBehind {
                        val x = SPINE_RAIL_X.toPx()
                        val stroke = 1.dp.toPx()
                        val dotTop = 9.dp.toPx()
                        val dotBottom = 15.dp.toPx()
                        val halo = 2.5.dp.toPx()
                        if (meta.hasAbove) {
                            drawLine(
                                color = railColor,
                                start = Offset(x, -topPad.toPx()),
                                end = Offset(x, (dotTop - halo).coerceAtLeast(0f)),
                                strokeWidth = stroke,
                            )
                        }
                        if (meta.hasBelow || slice.hasBodyChunks) {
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
                        .padding(start = 1.dp, top = 6.dp)
                        .size(12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (slice.streaming) {
                        Box(
                            modifier = Modifier
                                .size(12.dp)
                                .graphicsLayer { alpha = 0.16f + (pulse?.value ?: 0.5f) * 0.22f }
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
                    ToggleContent(
                        expanded = true,
                        onToggle = {
                            PiTactile.tick(view)
                            onToggle(slice.itemKey)
                        },
                    ) {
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
                                    fontWeight = if (slice.streaming) FontWeight.Medium else FontWeight.Normal,
                                    fontFeatureSettings = "tnum",
                                ),
                                color = if (slice.streaming) palette.text else palette.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (levelLabel != null) {
                                ThinkingLevelPill(label = levelLabel, pen = pen)
                            }
                            Spacer(Modifier.weight(1f))
                            Icon(
                                imageVector = PiIcons.ChevronRight,
                                contentDescription = tr("收起思考", "Collapse thinking"),
                                modifier = Modifier
                                    .size(13.dp)
                                    .graphicsLayer { rotationZ = 90f },
                                tint = palette.dim,
                            )
                        }
                    }
                }
            }
        }
        return
    }

    val (cardBg, borderColor, borderWidth) = thinkingCardPalette(slice.streaming, pen)
    val dividerColor = remember(palette, pen) {
        lerp(palette.borderMuted, pen, 0.16f).copy(alpha = 0.34f)
    }
    BlockColumn(modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .cardSliceChrome(
                    bgColor = cardBg,
                    borderColor = borderColor,
                    borderWidth = borderWidth,
                    roundTop = true,
                    roundBottom = !slice.hasBodyChunks,
                ),
        ) {
            ToggleContent(
                expanded = true,
                onToggle = {
                    PiTactile.tick(view)
                    onToggle(slice.itemKey)
                },
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    ThinkingBeacon(
                        streaming = slice.streaming,
                        pen = pen,
                        pulse = pulse,
                    )
                    Text(
                        text = headline,
                        style = PiTheme.text.meta.copy(
                            fontWeight = FontWeight.Medium,
                            fontFeatureSettings = "tnum",
                        ),
                        color = if (slice.streaming) palette.text else palette.text.copy(alpha = 0.86f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (levelLabel != null) {
                        ThinkingLevelPill(label = levelLabel, pen = pen)
                    }
                    Spacer(Modifier.weight(1f))
                    Icon(
                        imageVector = PiIcons.ChevronRight,
                        contentDescription = tr("收起思考", "Collapse thinking"),
                        modifier = Modifier
                            .size(14.dp)
                            .graphicsLayer { rotationZ = 90f },
                        tint = palette.dim,
                    )
                }
            }
            if (slice.hasBodyChunks) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = borderWidth)
                        .height(PiSpacing.hairlineThin)
                        .background(dividerColor),
                )
            }
        }
    }
}

@Composable
internal fun ThinkingVirtualChunkSlice(
    slice: LazyChatItem.ThinkingChunk,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val pen = palette.thinking(slice.level ?: "medium")
    val baseProfile = PiTheme.typography
    val thinkingProfile = remember(baseProfile) { baseProfile.forThinking() }
    val mdSpacing = remember(thinkingProfile) { piMarkdownSpacing(thinkingProfile) }
    val bodyColor = palette.thinkingBodyOnCanvas.copy(alpha = 0.88f)
    val chunkText = slice.text.ifEmpty {
        if (slice.streaming) tr("正在思考…", "Thinking…") else tr("（无思考内容）", "(No thinking content)")
    }

    val meta = slice.inActivityGroup
    val topInnerPad = when {
        slice.isFirstChunk -> if (meta != null) 4.dp else 10.dp
        slice.tightGapBefore -> 0.dp
        else -> mdSpacing.block
    }
    val bottomInnerPad = when {
        !slice.isLastChunk -> 0.dp
        meta != null -> if (meta.isLastInCard) 9.dp else 4.dp
        else -> 10.dp
    }

    val bodyContent: @Composable () -> Unit = {
        CompositionLocalProvider(
            LocalPiTypographyProfile provides thinkingProfile,
            LocalPiTextStyles provides thinkingProfile.styles,
        ) {
            PiMarkdownVirtualChunk(
                markdown = chunkText,
                isLiveTail = slice.isLiveTail,
                streaming = slice.streaming,
                textColor = bodyColor,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    if (meta != null) {
        val (cardBg, borderColor, borderWidth) = activityCardPalette(meta.groupRunning, meta.activeStepKind)
        val spineRailColor = palette.borderMuted.copy(alpha = 0.58f)
        val thinkRailColor = pen.copy(alpha = 0.34f)
        val isCardBottom = slice.isLastChunk && meta.isLastInCard
        BlockColumn(modifier) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .cardSliceChrome(
                        bgColor = cardBg,
                        borderColor = borderColor,
                        borderWidth = borderWidth,
                        roundTop = false,
                        roundBottom = isCardBottom,
                    )
                    .padding(start = 10.dp, end = 10.dp)
                    .drawBehind {
                        if (meta.hasBelow) {
                            val sx = SPINE_RAIL_X.toPx()
                            drawLine(
                                color = spineRailColor,
                                start = Offset(sx, 0f),
                                end = Offset(sx, size.height),
                                strokeWidth = 1.dp.toPx(),
                            )
                        }
                        val railX = (SPINE_CONTENT_INDENT + 6.dp).toPx()
                        val w = THINK_STRIPE_WIDTH.toPx()
                        val railTop = if (slice.isFirstChunk) topInnerPad.toPx() else 0f
                        val railBottom = if (slice.isLastChunk) (size.height - bottomInnerPad.toPx()).coerceAtLeast(railTop) else size.height
                        if (railBottom > railTop) {
                            drawRoundRect(
                                color = thinkRailColor,
                                topLeft = Offset(railX, railTop),
                                size = Size(w, railBottom - railTop),
                                cornerRadius = CornerRadius(w / 2f, w / 2f),
                            )
                        }
                    }
                    .padding(
                        start = SPINE_CONTENT_INDENT + 6.dp + THINK_BODY_INDENT,
                        end = 4.dp,
                        top = topInnerPad,
                        bottom = bottomInnerPad,
                    ),
            ) {
                if (slice.streaming) bodyContent() else SelectableContent { bodyContent() }
            }
        }
        return
    }

    val (cardBg, borderColor, borderWidth) = thinkingCardPalette(slice.streaming, pen)
    val thinkRailColor = pen.copy(alpha = 0.38f)
    BlockColumn(modifier) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .cardSliceChrome(
                    bgColor = cardBg,
                    borderColor = borderColor,
                    borderWidth = borderWidth,
                    roundTop = false,
                    roundBottom = slice.isLastChunk,
                )
                .drawBehind {
                    val railX = 12.dp.toPx()
                    val w = THINK_STRIPE_WIDTH.toPx()
                    val railTop = if (slice.isFirstChunk) topInnerPad.toPx() else 0f
                    val railBottom = if (slice.isLastChunk) (size.height - bottomInnerPad.toPx()).coerceAtLeast(railTop) else size.height
                    if (railBottom > railTop) {
                        drawRoundRect(
                            color = thinkRailColor,
                            topLeft = Offset(railX, railTop),
                            size = Size(w, railBottom - railTop),
                            cornerRadius = CornerRadius(w / 2f, w / 2f),
                        )
                    }
                }
                .padding(
                    start = 12.dp + THINK_BODY_INDENT,
                    end = 12.dp,
                    top = topInnerPad,
                    bottom = bottomInnerPad,
                ),
        ) {
            if (slice.streaming) bodyContent() else SelectableContent { bodyContent() }
        }
    }
}

// ------------------------------------------------------------------ Assistant Text Chunk Slice

@Composable
internal fun AssistantVirtualChunkSlice(
    slice: LazyChatItem.AssistantChunk,
    resolveAssistantTarget: (String) -> Pair<TranscriptItem, String>?,
    onImageClick: ((PiImage) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val profile = PiTheme.typography
    val mdSpacing = remember(profile) { piMarkdownSpacing(profile) }
    val intraTopPad = when {
        slice.isFirstChunk -> 0.dp
        slice.tightGapBefore -> 0.dp
        else -> mdSpacing.block
    }
    val shown = if (slice.isLiveTail && slice.parentStreaming) {
        withStreamingCursor(slice.text)
    } else {
        slice.text
    }
    BlockColumn(modifier) {
        LazyMessageActionTarget(
            parentKey = slice.parentKey,
            role = MessageRole.Assistant,
            resolveTarget = resolveAssistantTarget,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = intraTopPad),
        ) {
            if (shown.isNotEmpty()) {
                PiMarkdownVirtualChunk(
                    markdown = shown,
                    isLiveTail = slice.isLiveTail,
                    streaming = slice.parentStreaming,
                    onImageClick = onImageClick,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

// ------------------------------------------------------------------ Expanded Activity Group Slices

@Composable
internal fun ActivityGroupVirtualHeaderSlice(
    slice: LazyChatItem.ActivityHeader,
    onToggle: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val view = LocalView.current
    val summary = slice.summary
    val activeTone = if (summary.activeStepKind == ActiveStepKind.Thinking) {
        palette.thinking("medium")
    } else {
        palette.accent
    }
    val (containerBg, borderColor, borderWidth) = activityCardPalette(summary.isRunning, summary.activeStepKind)
    val dividerColor = remember(palette) { palette.borderMuted.copy(alpha = 0.34f) }

    val pulse: State<Float>? = if (summary.isRunning && android.animation.ValueAnimator.areAnimatorsEnabled()) {
        rememberInfiniteTransition(label = "activity-vhdr-pulse").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(860, easing = PiMotion.emphasized),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "activity-vhdr-pulse-phase",
        )
    } else {
        null
    }

    val hasError = summary.failedCount > 0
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
        if (summary.isRunning) null
        else summary.totalElapsedMs?.takeIf { it >= 1_000L }?.let { formatDuration(it) }
    }

    BlockColumn(modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .cardSliceChrome(
                    bgColor = containerBg,
                    borderColor = borderColor,
                    borderWidth = borderWidth,
                    roundTop = true,
                    roundBottom = !slice.hasSteps,
                ),
        ) {
            ToggleContent(
                expanded = true,
                onToggle = {
                    PiTactile.tick(view)
                    onToggle(slice.groupKey)
                },
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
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
                        color = if (summary.isRunning || hasError) palette.text else palette.text.copy(alpha = 0.88f),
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
                        modifier = Modifier.graphicsLayer { rotationZ = 90f },
                        size = PiIconSize.Inline,
                        tint = if (summary.isRunning) activeTone.copy(alpha = 0.85f) else palette.muted,
                        contentDescription = tr("收起执行过程", "Collapse activity"),
                    )
                }
            }
            if (slice.hasSteps) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = borderWidth)
                        .height(PiSpacing.hairlineThin)
                        .background(dividerColor),
                )
            }
        }
    }
}

@Composable
internal fun ActivityGroupVirtualStepSlice(
    slice: LazyChatItem.ActivityStep,
    hideThinking: Boolean,
    showBilledCost: Boolean,
    showTimestamps: Boolean,
    onBranchClick: ((BranchSummary) -> Unit)?,
    onForkFromMessage: ((String) -> Unit)?,
    onImageClick: ((List<PiImage>, Int) -> Unit)?,
    onToggleThinking: (String) -> Unit,
    nowMs: Long?,
    pairedDiff: ToolDiff?,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val meta = slice.meta
    val child = slice.child
    val (containerBg, borderColor, borderWidth) = activityCardPalette(meta.groupRunning, meta.activeStepKind)
    val railColor = palette.borderMuted.copy(alpha = 0.58f)
    val nodeColor = stepNodeColor(child)
    val isLiveNode = (child is ThinkingBlock && child.streaming) ||
        (child is ToolCall && child.status == ToolStatus.Pending)
    val isErrorNode = child is ToolCall && child.status == ToolStatus.Error && !toolBlocked(child.output)
    val dotTopDp = if (child is ThinkingBlock) 9.dp else 13.dp
    val topPad = if (meta.hasAbove) 5.dp else 9.dp
    val bottomPad = if (meta.isLastInCard) 9.dp else 0.dp

    val pulse: State<Float>? = if (isLiveNode && android.animation.ValueAnimator.areAnimatorsEnabled()) {
        rememberInfiniteTransition(label = "activity-vstep-pulse").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(860, easing = PiMotion.emphasized),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "activity-vstep-pulse-phase",
        )
    } else {
        null
    }

    BlockColumn(modifier) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .cardSliceChrome(
                    bgColor = containerBg,
                    borderColor = borderColor,
                    borderWidth = borderWidth,
                    roundTop = false,
                    roundBottom = meta.isLastInCard,
                )
                .padding(start = 10.dp, end = 10.dp, top = topPad, bottom = bottomPad)
                .drawBehind {
                    if (!meta.hasAbove && !meta.hasBelow) return@drawBehind
                    val x = SPINE_RAIL_X.toPx()
                    val stroke = 1.dp.toPx()
                    val dotTop = dotTopDp.toPx()
                    val dotBottom = (dotTopDp + 6.dp).toPx()
                    val halo = 2.5.dp.toPx()
                    if (meta.hasAbove) {
                        drawLine(
                            color = railColor,
                            start = Offset(x, -topPad.toPx()),
                            end = Offset(x, (dotTop - halo).coerceAtLeast(0f)),
                            strokeWidth = stroke,
                        )
                    }
                    if (meta.hasBelow) {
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
                CompositionLocalProvider(LocalInActivitySpine provides true) {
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
                        nowMs = if (child is ToolCall && child.status == ToolStatus.Pending) nowMs else null,
                        pairedDiff = pairedDiff,
                        onToggleThinking = onToggleThinking,
                    )
                }
            }
        }
    }
}
