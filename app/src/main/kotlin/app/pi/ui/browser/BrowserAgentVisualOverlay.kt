package app.pi.ui.browser

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pi.bridge.BrowserAgentVisualEvent
import app.pi.bridge.BrowserTimelineEntry
import app.pi.bridge.BrowserUiState
import app.pi.i18n.tr
import app.pi.ui.components.PiHairline
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiType
import app.pi.ui.components.piClickable
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiTheme
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * Zero-DOM native Compose AI visual presence layer drawn strictly over the WebView without
 * touching page DOM or intercepting user pointer events:
 *  - Subtle pulsing perimeter aura while AI is actively interacting with the tab.
 *  - Spring-gliding AI cursor pointer + target bounding box highlight + expanding click ripple.
 *  - Compact floating action tag clamped inside the viewport.
 */
@Composable
internal fun BrowserAgentVisualOverlay(
    uiState: BrowserUiState,
    sessionId: String,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val density = LocalDensity.current
    val event = uiState.agentVisualEvent?.takeIf { it.sessionId == sessionId }
    val aiActiveOnTab = !uiState.userTakeover && uiState.pendingUserRequest == null && (
        uiState.activeTab?.id == sessionId &&
            (uiState.activeTab?.agentActionLabel != null || uiState.agentActionLabel != null)
        )

    var visibleEvent by remember(sessionId) { mutableStateOf<BrowserAgentVisualEvent?>(null) }
    val eventFade = remember(sessionId) { Animatable(0f) }
    val rippleProgress = remember(sessionId) { Animatable(1f) }

    LaunchedEffect(event?.seq) {
        if (event == null) return@LaunchedEffect
        visibleEvent = event
        eventFade.snapTo(1f)
        if (event.kind == "click" || event.kind == "select" || event.kind == "drag") {
            rippleProgress.snapTo(0f)
            rippleProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 520, easing = FastOutSlowInEasing),
            )
        } else {
            rippleProgress.snapTo(1f)
        }
        delay(1_150L)
        eventFade.animateTo(
            targetValue = 0f,
            animationSpec = tween(durationMillis = 360),
        )
        if (visibleEvent?.seq == event.seq) {
            visibleEvent = null
        }
    }

    val auraTransition = rememberInfiniteTransition(label = "browser-ai-aura")
    val auraPulse by auraTransition.animateFloat(
        initialValue = 0.22f,
        targetValue = 0.68f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1_100, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "browser-ai-aura-alpha",
    )

    val ev = visibleEvent
    val targetNormX = if (ev != null && ev.viewportWidth > 0f) {
        (ev.vpX / ev.viewportWidth).coerceIn(0.02f, 0.98f)
    } else {
        0.5f
    }
    val targetNormY = if (ev != null && ev.viewportHeight > 0f) {
        (ev.vpY / ev.viewportHeight).coerceIn(0.02f, 0.98f)
    } else {
        0.5f
    }
    val animNormX by animateFloatAsState(
        targetValue = targetNormX,
        animationSpec = PiMotion.standard(),
        label = "browser-cursor-x",
    )
    val animNormY by animateFloatAsState(
        targetValue = targetNormY,
        animationSpec = PiMotion.standard(),
        label = "browser-cursor-y",
    )

    if (!aiActiveOnTab && (ev == null || eventFade.value <= 0.01f)) return

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val boxW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val boxH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val fadeAlpha = eventFade.value.coerceIn(0f, 1f)
        val accent = palette.accent

        Canvas(modifier = Modifier.fillMaxSize()) {
            // 1. Subtle animated perimeter aura while AI is actively working.
            if (aiActiveOnTab) {
                val strokePx = 2.dp.toPx()
                drawRect(
                    color = accent.copy(alpha = auraPulse),
                    topLeft = Offset(strokePx / 2f, strokePx / 2f),
                    size = Size(size.width - strokePx, size.height - strokePx),
                    style = Stroke(width = strokePx),
                )
            }

            if (ev != null && fadeAlpha > 0.01f) {
                val vw = ev.viewportWidth.coerceAtLeast(1f)
                val vh = ev.viewportHeight.coerceAtLeast(1f)

                // 2. Target bounding box highlight (when element rect is known).
                if (ev.rectWidth > 1f && ev.rectHeight > 1f) {
                    val left = (ev.rectLeft / vw) * size.width
                    val top = (ev.rectTop / vh) * size.height
                    val w = ((ev.rectWidth / vw) * size.width).coerceAtLeast(8.dp.toPx())
                    val h = ((ev.rectHeight / vh) * size.height).coerceAtLeast(8.dp.toPx())
                    val radius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
                    drawRoundRect(
                        color = accent.copy(alpha = 0.14f * fadeAlpha),
                        topLeft = Offset(left, top),
                        size = Size(w, h),
                        cornerRadius = radius,
                    )
                    drawRoundRect(
                        color = accent.copy(alpha = 0.85f * fadeAlpha),
                        topLeft = Offset(left, top),
                        size = Size(w, h),
                        cornerRadius = radius,
                        style = Stroke(width = 1.5.dp.toPx()),
                    )
                }

                val cx = animNormX * size.width
                val cy = animNormY * size.height

                // 3. Expanding click/select ripple ring.
                val rp = rippleProgress.value
                if (rp < 0.99f) {
                    val maxR = 26.dp.toPx()
                    val curR = 6.dp.toPx() + maxR * rp
                    val rAlpha = ((1f - rp) * 0.72f * fadeAlpha).coerceIn(0f, 1f)
                    drawCircle(
                        color = accent.copy(alpha = rAlpha),
                        radius = curR,
                        center = Offset(cx, cy),
                        style = Stroke(width = 2.dp.toPx()),
                    )
                    drawCircle(
                        color = accent.copy(alpha = rAlpha * 0.25f),
                        radius = curR * 0.65f,
                        center = Offset(cx, cy),
                    )
                }

                // 4. Crisp native AI pointer chevron + white halo.
                val tipX = cx
                val tipY = cy
                val s = 13.dp.toPx()
                val pointerPath = Path().apply {
                    moveTo(tipX, tipY)
                    lineTo(tipX + s * 0.18f, tipY + s * 1.18f)
                    lineTo(tipX + s * 0.48f, tipY + s * 0.82f)
                    lineTo(tipX + s * 0.95f, tipY + s * 0.76f)
                    close()
                }
                drawPath(
                    path = pointerPath,
                    color = Color.White.copy(alpha = 0.92f * fadeAlpha),
                    style = Stroke(width = 2.6.dp.toPx()),
                )
                drawPath(
                    path = pointerPath,
                    color = accent.copy(alpha = fadeAlpha),
                )
            }
        }

        // 5. Compact floating action chip clamped inside the viewport bounds.
        if (ev != null && ev.label.isNotBlank() && fadeAlpha > 0.04f) {
            val chipMarginPx = with(density) { 8.dp.toPx() }
            val chipEstW = with(density) { 164.dp.toPx() }
            val chipEstH = with(density) { 28.dp.toPx() }
            val rawX = animNormX * boxW + with(density) { 14.dp.toPx() }
            val rawY = animNormY * boxH + with(density) { 16.dp.toPx() }
            val clampedX = rawX.coerceIn(chipMarginPx, (boxW - chipEstW - chipMarginPx).coerceAtLeast(chipMarginPx))
            val clampedY = rawY.coerceIn(chipMarginPx, (boxH - chipEstH - chipMarginPx).coerceAtLeast(chipMarginPx))

            Row(
                modifier = Modifier
                    .offset { IntOffset(clampedX.roundToInt(), clampedY.roundToInt()) }
                    .alpha(fadeAlpha)
                    .widthIn(max = 176.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(palette.accent)
                    .padding(horizontal = 9.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = PiIcons.Sparkles,
                    contentDescription = null,
                    modifier = Modifier.size(11.dp),
                    tint = Color.White,
                )
                Text(
                    text = ev.label,
                    style = PiType.label.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Collapsible live AI action timeline strip shared between Floating and Full-Screen views.
 */
@Composable
internal fun BrowserTimelinePanel(
    visible: Boolean,
    entries: List<BrowserTimelineEntry>,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = expandVertically(PiMotion.gentle()) + fadeIn(PiMotion.tweenQuick()),
        exit = shrinkVertically(PiMotion.quick()) + fadeOut(PiMotion.tweenFast()),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerLow),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = PiIcons.Timeline,
                    contentDescription = null,
                    modifier = Modifier.size(13.dp),
                    tint = palette.accent,
                )
                Text(
                    text = tr("AI 操作时间线", "AI Action Timeline"),
                    style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                    color = palette.text,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = tr("${entries.size} 步", "${entries.size} steps"),
                    style = PiType.label.copy(fontSize = 11.sp),
                    color = palette.muted,
                )
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .piClickable(
                            pressedScale = PiMotion.pressScaleStrong,
                            haptic = PiHaptic.Tick,
                            onClick = onClose,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = PiIcons.Close,
                        contentDescription = tr("收起时间线", "Hide timeline"),
                        modifier = Modifier.size(12.dp),
                        tint = palette.muted,
                    )
                }
            }
            if (entries.isEmpty()) {
                Text(
                    text = tr("AI 开始操作网页后将实时记录每一步与耗时", "Each AI browser step and latency will appear here live"),
                    style = PiType.label,
                    color = palette.muted,
                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 148.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(start = 10.dp, end = 10.dp, bottom = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    for (entry in entries.asReversed().take(24)) {
                        val tone = if (entry.ok) palette.success else palette.error
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(PiShapes.controlInner)
                                .background(MaterialTheme.colorScheme.surfaceContainer)
                                .border(0.5.dp, palette.border.copy(alpha = 0.26f), PiShapes.controlInner)
                                .padding(horizontal = 8.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(tone),
                            )
                            Text(
                                text = entry.action,
                                style = PiType.label.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 11.sp,
                                ),
                                color = palette.accent,
                                maxLines = 1,
                            )
                            Text(
                                text = entry.detail.ifBlank { "—" },
                                style = PiType.label.copy(fontSize = 11.sp),
                                color = palette.text.copy(alpha = 0.88f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(2.dp))
                            Text(
                                text = "${entry.durationMs}ms",
                                style = PiType.label.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                ),
                                color = palette.muted,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            PiHairline()
        }
    }
}
