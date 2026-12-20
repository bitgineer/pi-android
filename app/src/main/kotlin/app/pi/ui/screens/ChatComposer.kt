package app.pi.ui.screens

import android.animation.ValueAnimator
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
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
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pi.i18n.tr
import app.pi.protocol.PiResponses
import app.pi.ui.chat.thinkingLabelOf
import app.pi.ui.components.PiContextRing
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcon
import app.pi.ui.components.PiIconSize
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiType
import app.pi.ui.components.piClickable
import app.pi.ui.components.piPressScale
import app.pi.ui.components.piSurface
import app.pi.ui.components.piInteractiveSurface
import app.pi.ui.components.piFloatingCapsuleShadow
import app.pi.ui.components.piCeramicSurface
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.contrastOn
import java.util.Locale
import androidx.compose.ui.platform.LocalView
import app.pi.ui.components.PiTactile

private const val COMPOSER_BORDER_MS = 160
private const val COMPOSER_FADE_MS = 160
private const val COMPOSER_PULSE_MS = 1500
private const val COMPOSER_PULSE_MIN = 0.42f
private const val COMPOSER_MAX_LINES = 7

/**
 * 两层克制输入工作台：
 *  - 顶部精工控制条：左侧「模型 ▾ │ ● 思考深度」一体胶囊（非推理模型自动折叠右半）+ 可选扩展快捷胶囊，
 *    右侧固定无边框极简上下文仪表（○ 19%，常规占用保持冷静中性色，仅 >70%/90% 亮警报色）；
 *  - Bash 模式横幅：输入 `!` / `!!` 时平滑滑出，支持一键在「进上下文 / 仅本地」间切换；
 *  - 中间输入区：1–7 行平滑伸缩，草稿非空时右侧给一键清空；
 *  - 底部操作行：左侧 `/` 命令 · `@` 文件 · `!` 终端（长按 `!!`）· 📎 附件 · 历史召回，
 *    右侧：空闲时高对比墨色发送圆钮（Bash 模式切终端绿）；流式时「引导」「后续」克制胶囊 + 红色停止钮。
 */
internal data class ComposerExtensionChipState(
    val label: String,
    val count: Int,
    val hasInteractive: Boolean,
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Composer(
    draft: String,
    onDraftChange: (String) -> Unit,
    thinkingLevel: String,
    streaming: Boolean,
    canFollowUp: Boolean,
    canSteer: Boolean,
    modelLabel: String?,
    onOpenModel: () -> Unit,
    onCycleModel: () -> Unit,
    onCycleThinking: () -> Unit,
    onPickThinking: () -> Unit,
    onOpenPalette: () -> Unit,
    onOpenBash: () -> Unit,
    onOpenBashExcluded: () -> Unit,
    onOpenMention: () -> Unit,
    onPickAttachment: () -> Unit,
    contextUsage: PiResponses.ContextUsage?,
    onOpenContext: () -> Unit,
    canClear: Boolean,
    onClear: () -> Unit,
    onSteer: () -> Unit,
    onFollowUp: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    thinkingSupported: Boolean = true,
    extensionChip: ComposerExtensionChipState? = null,
    onOpenExtensions: (() -> Unit)? = null,
    onQuickInteractExtension: (() -> Unit)? = null,
    selection: TextRange = TextRange(draft.length),
    selectionRevision: Int = 0,
    onSelectionChange: (TextRange) -> Unit = {},
    onTerminalInputKey: ((String) -> Unit)? = null,
    onTerminalInputText: ((data: String, onResult: (consumed: Boolean, rewritten: String) -> Unit) -> Unit)? = null,
    hasPromptHistory: Boolean = false,
    historyActive: Boolean = false,
    onRecallLastPrompt: (() -> Unit)? = null,
    onOpenPromptHistory: (() -> Unit)? = null,
    onHistoryUp: (() -> Unit)? = null,
    onHistoryDown: (() -> Unit)? = null,
) {
    val palette = PiTheme.palette
    val haptic = LocalHapticFeedback.current
    val view = LocalView.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val isBash = bashModeOf(draft)
    val isBashExcluded = bashExcludedOf(draft)

    val composerCornerRadius = 26.dp
    val inputShape = RoundedCornerShape(composerCornerRadius)
    val composerProse = PiTheme.text.prose
    val composerLineHeight = (composerProse.fontSize.value * 1.52f).sp
    val composerTextStyle = composerProse.copy(
        fontWeight = FontWeight.Normal,
        lineHeight = composerLineHeight,
    )
    val lineHeightDp = with(LocalDensity.current) { composerLineHeight.toDp() }
    val fieldMaxHeight = lineHeightDp * COMPOSER_MAX_LINES

    var focused by remember { mutableStateOf(false) }
    // 对齐官方 Pi 的 7 档思考色边框，并通过与 borderMuted 柔化混色保持克制不刺眼：
    // Bash 语义绿 > 流式柔和思考色呼吸 > 聚焦柔和思考色 > 静止淡色温提示；off 或不支持思考时回归中性灰边。
    val hasThinkingTint = thinkingSupported && !thinkingLevel.equals("off", ignoreCase = true)
    val thinkingColor = palette.thinking(thinkingLevel)
    val targetBorderColor = when {
        isBash -> palette.bashMode
        streaming && hasThinkingTint -> lerp(palette.borderMuted, thinkingColor, 0.82f)
        streaming -> palette.border
        focused && hasThinkingTint -> lerp(palette.borderMuted, thinkingColor, 0.72f)
        focused -> palette.border
        hasThinkingTint -> lerp(palette.borderMuted, thinkingColor, 0.42f)
        else -> palette.borderMuted
    }
    val borderColor by animateColorAsState(
        targetValue = targetBorderColor,
        animationSpec = PiMotion.quick(),
        label = "composerBorderColor",
    )
    val borderWidth by animateDpAsState(
        targetValue = when {
            isBash -> 1.25.dp
            focused || streaming -> 1.dp
            hasThinkingTint -> 0.75.dp
            else -> 0.5.dp
        },
        animationSpec = PiMotion.quick(),
        label = "composerBorderWidth",
    )

    val animationsEnabled = ValueAnimator.areAnimatorsEnabled()
    // 仅在流式输出且未聚焦时启动呼吸动画，且只传 State 到绘制阶段读取：空闲零开销、流式零重组。
    val pulseState: androidx.compose.runtime.State<Float>? = if (streaming && !focused && animationsEnabled) {
        rememberInfiniteTransition(label = "composerPulse").animateFloat(
            initialValue = 1f,
            targetValue = COMPOSER_PULSE_MIN,
            animationSpec = infiniteRepeatable(
                animation = tween(COMPOSER_PULSE_MS, easing = PiMotion.emphasized),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "composerPulseAlpha",
        )
    } else {
        null
    }
    val idleAlpha = when {
        isBash -> 0.85f
        streaming -> if (hasThinkingTint) 0.84f else 0.78f
        focused -> if (hasThinkingTint) 0.88f else 0.85f
        hasThinkingTint -> 0.72f
        else -> 0.62f
    }

    val isDark = PiTheme.isDark
    val elevatedBase = MaterialTheme.colorScheme.surfaceContainerHigh
    val activeGlowTint: Color? = when {
        isBash -> palette.bashMode
        focused && hasThinkingTint -> thinkingColor
        focused -> palette.accent
        streaming && hasThinkingTint -> thinkingColor
        else -> null
    }
    val dockShadowIntensity = when {
        focused || isBash -> if (isDark) 1.05f else 0.96f
        streaming -> if (isDark) 0.95f else 0.88f
        else -> if (isDark) 0.86f else 0.78f
    }
    val textFocusRequester = remember { FocusRequester() }
    val monoblockBase = remember(elevatedBase, palette.cardBg, isDark) {
        if (isDark) {
            lerp(elevatedBase, Color.White, 0.025f)
        } else {
            lerp(elevatedBase, Color.White, 0.32f)
        }
    }

    val crownTint = when {
        isBash -> palette.bashMode.copy(alpha = if (isDark) 0.09f else 0.06f)
        focused && hasThinkingTint -> thinkingColor.copy(alpha = if (isDark) 0.08f else 0.05f)
        focused -> palette.accent.copy(alpha = if (isDark) 0.07f else 0.045f)
        isDark -> Color.White.copy(alpha = 0.045f)
        else -> Color.White.copy(alpha = 0.55f)
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .piFloatingCapsuleShadow(
                shape = inputShape,
                isDark = isDark,
                glowColor = activeGlowTint,
                intensity = dockShadowIntensity,
            )
            .piCeramicSurface(
                shape = inputShape,
                containerColor = monoblockBase,
                drawBorder = false,
                topHighlightAlpha = if (isDark) (if (focused) 0.30f else 0.24f) else 0.98f,
                surfaceAlpha = if (isDark) 0.99f else 0.995f,
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .drawWithCache {
                    // 柔和顶部釉面天光反射：缓存在 drawWithCache 中，零逐帧对象分配
                    val crownBrush = Brush.verticalGradient(
                        0.00f to crownTint,
                        0.36f to Color.Transparent,
                        startY = 0f,
                        endY = size.height.coerceAtLeast(1f),
                    )
                    onDrawBehind {
                        drawRect(brush = crownBrush)
                    }
                },
        ) {
        // 1) Bash 模式横幅（仅在 `!` / `!!` 开头时平滑滑出）
        AnimatedVisibility(
            visible = isBash,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.bashMode.copy(alpha = 0.13f))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = if (isBashExcluded) "!!" else "!",
                    style = PiTheme.text.monoSmall.copy(fontWeight = FontWeight.Bold),
                    color = palette.bashMode,
                )
                Text(
                    text = if (isBashExcluded) {
                        tr("终端命令 · 仅本地执行（不进上下文）", "Bash · local only (excluded from context)")
                    } else {
                        tr("终端命令 · 输出将加入上下文", "Bash · output added to context")
                    },
                    modifier = Modifier.weight(1f),
                    style = PiType.caption,
                    color = palette.bashMode,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (isBashExcluded) tr("改进上下文", "Add to context") else tr("改仅本地", "Local only"),
                    modifier = Modifier
                        .clip(PiShapes.chip)
                        .background(palette.bashMode.copy(alpha = 0.18f))
                        .clickable {
                            val trimmed = draft.trimStart()
                            val rest = trimmed.removePrefix("!!").removePrefix("!")
                            onDraftChange((if (isBashExcluded) "!" else "!!") + rest)
                        }
                        .padding(horizontal = 9.dp, vertical = 2.dp),
                    style = PiType.chipLabel,
                    color = palette.bashMode,
                )
            }
        }

        // 2) 顶部内嵌控制条：左侧模型/思考一体胶囊 + 可选扩展快捷，右侧固定无边框上下文仪表
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 10.dp, top = 10.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                UnifiedModelThinkingCapsule(
                    modelLabel = modelLabel,
                    thinkingLevel = thinkingLevel,
                    thinkingSupported = thinkingSupported,
                    onOpenModel = onOpenModel,
                    onCycleModel = onCycleModel,
                    onCycleThinking = onCycleThinking,
                    onPickThinking = onPickThinking,
                )
                if (extensionChip != null && onOpenExtensions != null) {
                    ComposerExtensionChip(
                        chip = extensionChip,
                        onClick = onOpenExtensions,
                        onLongClick = onQuickInteractExtension,
                    )
                }
            }
            ContextUsageMeter(
                usage = contextUsage,
                onClick = onOpenContext,
            )
        }

        // 3) 文本输入区 + 右侧快捷清空（Compose 1.13 TextFieldState：零拷贝 IME 组合态 + 原生 Undo/Redo 历史栈）
        // 仅在外部程序修改 draft 或显式推进 selectionRevision（如 pasteToEditor / @ 提及 / 自动补全 / 历史召回）时同步光标。
        val clampedExternalSel = TextRange(
            selection.start.coerceIn(0, draft.length),
            selection.end.coerceIn(0, draft.length),
        )
        val textFieldState = rememberTextFieldState(
            initialText = draft,
            initialSelection = clampedExternalSel,
        )
        var syncedRevision by remember { mutableIntStateOf(selectionRevision) }
        val latestDraft by rememberUpdatedState(draft)
        val latestOnDraftChange by rememberUpdatedState(onDraftChange)
        val latestOnSelectionChange by rememberUpdatedState(onSelectionChange)
        val latestOnTerminalInputText by rememberUpdatedState(onTerminalInputText)
        LaunchedEffect(draft, selectionRevision) {
            if (textFieldState.text.toString() != draft || syncedRevision != selectionRevision) {
                syncedRevision = selectionRevision
                val targetSel = TextRange(
                    selection.start.coerceIn(0, draft.length),
                    selection.end.coerceIn(0, draft.length),
                )
                textFieldState.edit {
                    replace(0, length, draft)
                    this.selection = targetSel
                }
            }
        }
        LaunchedEffect(textFieldState) {
            var prevText = textFieldState.text.toString()
            var prevSel = textFieldState.selection
            var prevComposing = textFieldState.composition != null
            snapshotFlow {
                Triple(
                    textFieldState.text.toString(),
                    textFieldState.selection,
                    textFieldState.composition != null,
                )
            }.collect { (curText, curSel, curComposing) ->
                val textChanged = curText != prevText
                val selectionChanged = curSel != prevSel
                if (selectionChanged) latestOnSelectionChange(curSel)
                if (textChanged && curText != latestDraft) latestOnDraftChange(curText)
                // 软键盘输入法桥接扩展 `ctx.ui.onTerminalInput`：仅在非 IME 拼音组合态且发生单步文本变更时派发，
                // 若扩展拦截（consume）或重写（data），在草稿未被后续输入覆盖的前提下回滚或原地替换。
                val terminalBridge = latestOnTerminalInputText
                if (textChanged && terminalBridge != null && !prevComposing && !curComposing) {
                    val edit = detectSingleTextEdit(prevText, curText)
                    if (edit != null) {
                        val expectedText = curText
                        val savedPrevText = prevText
                        val savedPrevSel = prevSel
                        terminalBridge(edit.sequence) { consumed, rewritten ->
                            if (textFieldState.text.toString() != expectedText) return@terminalBridge
                            if (consumed) {
                                val restoredSel = TextRange(
                                    savedPrevSel.start.coerceIn(0, savedPrevText.length),
                                    savedPrevSel.end.coerceIn(0, savedPrevText.length),
                                )
                                textFieldState.edit {
                                    replace(0, length, savedPrevText)
                                    this.selection = restoredSel
                                }
                                latestOnSelectionChange(restoredSel)
                                latestOnDraftChange(savedPrevText)
                            } else if (rewritten != edit.sequence) {
                                val safeRewritten = rewritten.filter { ch ->
                                    ch == '\n' || ch == '\t' || (!ch.isISOControl() && ch != '\u007f')
                                }
                                val prefix = expectedText.substring(0, edit.prefixLen)
                                val suffix = expectedText.substring(expectedText.length - edit.suffixLen)
                                val nextText = prefix + safeRewritten + suffix
                                val nextCursor = (edit.prefixLen + safeRewritten.length).coerceIn(0, nextText.length)
                                val nextSel = TextRange(nextCursor, nextCursor)
                                textFieldState.edit {
                                    replace(0, length, nextText)
                                    this.selection = nextSel
                                }
                                latestOnSelectionChange(nextSel)
                                latestOnDraftChange(nextText)
                            }
                        }
                    }
                }
                prevText = curText
                prevSel = curSel
                prevComposing = curComposing
            }
        }
        val inputTapInteraction = remember { MutableInteractionSource() }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    interactionSource = inputTapInteraction,
                    indication = null,
                ) {
                    textFocusRequester.requestFocus()
                    keyboardController?.show()
                }
                .padding(start = 16.dp, end = 12.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.Top,
        ) {
            BasicTextField(
                state = textFieldState,
                modifier = Modifier
                    .weight(1f)
                    .semantics { testTag = "chat_composer_input" }
                    .focusRequester(textFocusRequester)
                    .heightIn(min = (lineHeightDp + 22.dp).coerceAtLeast(46.dp), max = fieldMaxHeight + 20.dp)
                    .onFocusChanged { focused = it.isFocused }
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown) {
                            when {
                                // 官方 Pi 快捷键：流式输出时 Esc 立即中止
                                event.key == Key.Escape && streaming -> {
                                    onStop()
                                    return@onPreviewKeyEvent true
                                }
                                // 官方 Pi 快捷键：Shift+Tab 轮换思考等级
                                event.key == Key.Tab && event.isShiftPressed && !event.isCtrlPressed && !event.isAltPressed -> {
                                    onCycleThinking()
                                    return@onPreviewKeyEvent true
                                }
                                // 外接键盘 Ctrl+Enter 直接发送（流式时优先引导）
                                event.key == Key.Enter && event.isCtrlPressed && !event.isAltPressed -> {
                                    if (streaming && canSteer) {
                                        onSteer()
                                        return@onPreviewKeyEvent true
                                    } else if (!streaming) {
                                        onSend()
                                        return@onPreviewKeyEvent true
                                    }
                                }
                                // Compose 1.13 原生 Undo / Redo（外接键盘 Ctrl+Z / Ctrl+Shift+Z / Ctrl+Y）
                                event.key == Key.Z && event.isCtrlPressed && !event.isAltPressed && !event.isShiftPressed -> {
                                    if (textFieldState.undoState.canUndo) {
                                        textFieldState.undoState.undo()
                                        return@onPreviewKeyEvent true
                                    }
                                }
                                ((event.key == Key.Z && event.isShiftPressed) || (event.key == Key.Y && !event.isShiftPressed)) &&
                                    event.isCtrlPressed && !event.isAltPressed -> {
                                    if (textFieldState.undoState.canRedo) {
                                        textFieldState.undoState.redo()
                                        return@onPreviewKeyEvent true
                                    }
                                }
                                // 官方 Pi 输入历史：空草稿或浏览历史时 ↑ / ↓ 翻阅上一条/下一条消息
                                event.key == Key.DirectionUp && !event.isCtrlPressed && !event.isAltPressed && !event.isShiftPressed &&
                                    onHistoryUp != null && (draft.isEmpty() || historyActive) -> {
                                    onHistoryUp()
                                    return@onPreviewKeyEvent true
                                }
                                event.key == Key.DirectionDown && !event.isCtrlPressed && !event.isAltPressed && !event.isShiftPressed &&
                                    onHistoryDown != null && historyActive -> {
                                    onHistoryDown()
                                    return@onPreviewKeyEvent true
                                }
                            }
                            if (onTerminalInputKey != null) {
                                val seq = terminalSequenceOf(event)
                                if (seq != null) onTerminalInputKey(seq)
                            }
                        }
                        false
                    },
                textStyle = composerTextStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = COMPOSER_MAX_LINES),
                cursorBrush = SolidColor(if (isBash) palette.bashMode else palette.accent),
                decorator = TextFieldDecorator { inner ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 46.dp)
                            .padding(top = 11.dp, bottom = 10.dp),
                        contentAlignment = Alignment.TopStart,
                    ) {
                        if (textFieldState.text.isEmpty()) {
                            Text(
                                text = tr("发消息给 pi，/ 命令 · @ 文件 · ! 终端", "Message pi · / commands · @ files · ! bash"),
                                style = composerTextStyle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.64f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        inner()
                    }
                },
            )
            if (canClear) {
                Box(
                    modifier = Modifier
                        .padding(start = PiSpacing.small, top = 9.dp)
                        .size(28.dp)
                        .piSurface(
                            depth = PiDepth.Flat,
                            shape = CircleShape,
                            containerColor = lerp(palette.pageBg, palette.cardBg, 0.35f),
                            borderColor = palette.borderMuted.copy(alpha = 0.5f),
                            borderWidth = PiSpacing.hairlineThin,
                        )
                        .clickable(onClickLabel = tr("清空草稿", "Clear draft"), onClick = onClear),
                    contentAlignment = Alignment.Center,
                ) {
                    PiIcon(
                        icon = PiIcons.Close,
                        size = PiIconSize.Inline,
                        tint = palette.muted,
                        contentDescription = tr("清空", "Clear"),
                    )
                }
            }
        }

        // 4) 一体化底部操作行：融入同一块陶瓷机身，去掉割裂分色与冗余圆框，左侧轻盈直达键 + 右侧立体发光发送钮
        val showDeliveryPills = streaming && (canSteer || canFollowUp)
        val activeCaret = textFieldState.selection.end.coerceIn(0, draft.length)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, end = 10.dp, top = 2.dp, bottom = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            // 流式输入草稿时保留 @ 与附件键（支持引导/后续消息直接带图和文件），仅折叠 / 与 ! 防止 360dp 窄屏裁切。
            if (!showDeliveryPills) {
                ComposerQuickKey(
                    label = "/",
                    contentDescription = tr("命令面板", "Command palette"),
                    active = draft.trimStart().startsWith("/"),
                    activeColor = palette.accent,
                    onClick = onOpenPalette,
                )
            }
            ComposerQuickKey(
                label = "@",
                contentDescription = tr("提及工作区文件", "Mention workspace file"),
                active = app.pi.ui.chat.PiFileMentions.prefixOf(draft.substring(0, activeCaret)) != null,
                activeColor = palette.accent,
                onClick = onOpenMention,
            )
            if (!showDeliveryPills) {
                ComposerQuickKey(
                    label = "!",
                    contentDescription = tr("终端命令（长按不进上下文）", "Bash command (long-press for local only)"),
                    active = isBash,
                    activeColor = palette.bashMode,
                    onClick = onOpenBash,
                    onLongClick = onOpenBashExcluded,
                )
            }
            Box(
                modifier = Modifier
                    .padding(horizontal = 4.dp)
                    .width(PiSpacing.hairlineThin)
                    .height(14.dp)
                    .background(palette.borderMuted.copy(alpha = if (isDark) 0.34f else 0.45f)),
            )
            val attachInteraction = remember { MutableInteractionSource() }
            Box(
                modifier = Modifier
                    .piPressScale(attachInteraction, pressedScale = PiMotion.pressScaleStrong)
                    .size(PiSpacing.composerToolSize)
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = attachInteraction,
                        indication = LocalIndication.current,
                        onClickLabel = tr("添加图片或文件", "Attach image or file"),
                        onClick = onPickAttachment,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                PiIcon(
                    icon = PiIcons.Attach,
                    size = PiIconSize.Control,
                    tint = palette.muted.copy(alpha = 0.88f),
                    contentDescription = tr("附件", "Attach"),
                )
            }
            if (!showDeliveryPills) {
                if (draft.isEmpty() && !streaming && hasPromptHistory && onRecallLastPrompt != null) {
                    val historyInteraction = remember { MutableInteractionSource() }
                    Box(
                        modifier = Modifier
                            .piPressScale(historyInteraction, pressedScale = PiMotion.pressScaleStrong)
                            .size(PiSpacing.composerToolSize)
                            .clip(CircleShape)
                            .combinedClickable(
                                interactionSource = historyInteraction,
                                indication = LocalIndication.current,
                                onClickLabel = tr("召回上一条消息（长按查看历史）", "Recall last prompt (long-press for history)"),
                                onClick = {
                                    PiTactile.tick(view)
                                    onRecallLastPrompt()
                                },
                                onLongClickLabel = if (onOpenPromptHistory != null) tr("打开历史消息", "Open prompt history") else null,
                                onLongClick = onOpenPromptHistory?.let { open ->
                                    {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        open()
                                    }
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        PiIcon(
                            icon = PiIcons.History,
                            size = PiIconSize.Control,
                            tint = palette.muted,
                            contentDescription = tr("历史消息", "Prompt history"),
                        )
                    }
                }
            }

            Spacer(Modifier.weight(1f))

            if (streaming) {
                if (showDeliveryPills) {
                    UnifiedDeliveryCapsule(
                        canSteer = canSteer,
                        canFollowUp = canFollowUp,
                        onSteer = {
                            PiTactile.confirm(view)
                            onSteer()
                        },
                        onFollowUp = {
                            PiTactile.confirm(view)
                            onFollowUp()
                        },
                    )
                    Spacer(Modifier.width(4.dp))
                }
                // 同位 40dp 高对比墨色停止圆钮（与空闲发送钮零跳跃）+ 外围极细流式旋转微环
                val stopInteraction = remember { MutableInteractionSource() }
                val stopPressed by stopInteraction.collectIsPressedAsState()
                val stopScale by animateFloatAsState(
                    targetValue = if (stopPressed) PiMotion.pressScaleStrong else 1f,
                    animationSpec = PiMotion.press(),
                    label = "stopScale",
                )
                val stopCoreBg = palette.text
                val stopCoreFg = palette.pageBg
                Box(
                    modifier = Modifier
                        .size(PiSpacing.composerSendSize)
                        .graphicsLayer {
                            scaleX = stopScale
                            scaleY = stopScale
                        }
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = stopInteraction,
                            indication = LocalIndication.current,
                            role = Role.Button,
                            onClickLabel = tr("停止生成", "Stop generating"),
                            onClick = {
                                PiTactile.reject(view)
                                onStop()
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    app.pi.ui.components.PiSpinner(
                        size = PiSpacing.composerSendSize,
                        strokeWidth = 1.5.dp,
                        color = palette.thinking(thinkingLevel).copy(alpha = 0.72f),
                    )
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(stopCoreBg),
                        contentAlignment = Alignment.Center,
                    ) {
                        PiStopSquareGlyph(color = stopCoreFg)
                    }
                }
            } else {
                val bashCommandText = remember(draft, isBash) {
                    if (!isBash) "" else draft.trimStart().let { t ->
                        if (t.startsWith("!!")) t.removePrefix("!!") else t.removePrefix("!")
                    }.trim()
                }
                val isBashReady = isBash && bashCommandText.isNotEmpty()
                val hasPayload = if (isBash) isBashReady else (draft.isNotBlank() || canClear)
                val sendInteraction = remember { MutableInteractionSource() }
                val sendPressed by sendInteraction.collectIsPressedAsState()
                val sendScale by animateFloatAsState(
                    targetValue = when {
                        sendPressed && hasPayload -> PiMotion.pressScaleStrong
                        hasPayload -> 1f
                        else -> PiMotion.pressScale
                    },
                    animationSpec = PiMotion.quick(),
                    label = "sendScale",
                )
                val sendBg by animateColorAsState(
                    targetValue = when {
                        isBashReady -> palette.bashMode
                        hasPayload -> palette.accent
                        else -> if (isDark) Color.White.copy(alpha = 0.065f) else Color.Black.copy(alpha = 0.055f)
                    },
                    animationSpec = PiMotion.quick(),
                    label = "sendBtnBg",
                )
                val sendFg = when {
                    isBashReady -> palette.contrastOn(palette.bashMode)
                    hasPayload -> palette.contrastOn(palette.accent)
                    else -> palette.muted.copy(alpha = 0.54f)
                }
                val sendFillBrush = remember(sendBg, hasPayload, isDark) {
                    if (hasPayload) {
                        Brush.verticalGradient(
                            0.00f to lerp(sendBg, Color.White, 0.18f),
                            0.48f to sendBg,
                            1.00f to lerp(sendBg, Color.Black, 0.16f),
                        )
                    } else {
                        Brush.verticalGradient(listOf(sendBg, sendBg))
                    }
                }
                val sendRimBrush = remember(sendBg, hasPayload, palette.borderMuted, isDark) {
                    if (hasPayload) {
                        Brush.verticalGradient(
                            0.00f to lerp(sendBg, Color.White, 0.42f).copy(alpha = 0.78f),
                            0.55f to sendBg.copy(alpha = 0.25f),
                            1.00f to lerp(sendBg, Color.Black, 0.34f).copy(alpha = 0.65f),
                        )
                    } else {
                        val idleRim = if (isDark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.10f)
                        Brush.verticalGradient(listOf(idleRim, idleRim.copy(alpha = idleRim.alpha * 0.5f)))
                    }
                }
                Box(
                    modifier = Modifier
                        .size(PiSpacing.composerSendSize)
                        .graphicsLayer {
                            scaleX = sendScale
                            scaleY = sendScale
                        }
                        .then(
                            if (hasPayload) {
                                Modifier.dropShadow(
                                    shape = CircleShape,
                                    shadow = Shadow(
                                        radius = if (isDark) 10.dp else 9.dp,
                                        color = sendBg.copy(alpha = if (isDark) 0.44f else 0.30f),
                                        spread = 0.dp,
                                        offset = DpOffset(0.dp, 3.dp),
                                    ),
                                )
                            } else {
                                Modifier
                            },
                        )
                        .clip(CircleShape)
                        .background(sendFillBrush)
                        .border(if (hasPayload) 0.9.dp else 0.65.dp, sendRimBrush, CircleShape)
                        .clickable(
                            interactionSource = sendInteraction,
                            indication = LocalIndication.current,
                            enabled = hasPayload,
                            role = Role.Button,
                            onClickLabel = if (isBash) tr("运行命令", "Run command") else tr("发送", "Send"),
                            onClick = {
                                PiTactile.confirm(view)
                                onSend()
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (isBash) {
                        PiPlayTriangleGlyph(color = sendFg)
                    } else {
                        PiSendArrowGlyph(color = sendFg)
                    }
                }
            }
        }
        }
        // 独立边框叠加层：将 60/120Hz 流式呼吸动画与外层阴影、BasicTextField 完全隔离，且零逐帧 Brush 分配。
        val baseRimAlpha = (borderColor.alpha * idleAlpha).coerceIn(0.24f, 1f)
        val baseRim = borderColor.copy(alpha = baseRimAlpha)
        val rimTop = when {
            isBash -> lerp(palette.bashMode, Color.White, if (isDark) 0.28f else 0.36f).copy(alpha = baseRimAlpha)
            focused || streaming -> lerp(baseRim, Color.White, if (isDark) 0.34f else 0.48f)
            isDark -> Color.White.copy(alpha = 0.25f)
            else -> Color.White.copy(alpha = 0.98f)
        }
        val rimBottom = if (isDark) {
            lerp(baseRim, Color.Black, 0.24f)
        } else {
            lerp(baseRim, Color.Black, if (focused || isBash) 0.08f else 0.14f)
        }
        Box(
            modifier = Modifier
                .matchParentSize()
                .drawWithCache {
                    val strokePx = borderWidth.coerceAtLeast(0.85.dp).toPx()
                    val half = strokePx / 2f
                    val radiusPx = (composerCornerRadius.toPx() - half).coerceAtLeast(0f)
                    val rectTopLeft = Offset(half, half)
                    val rectSize = Size(
                        (size.width - strokePx).coerceAtLeast(0f),
                        (size.height - strokePx).coerceAtLeast(0f),
                    )
                    val corner = CornerRadius(radiusPx, radiusPx)
                    val stroke = Stroke(width = strokePx)
                    val rimBrush = Brush.verticalGradient(
                        0.00f to rimTop,
                        0.40f to baseRim,
                        1.00f to rimBottom,
                        startY = 0f,
                        endY = size.height.coerceAtLeast(1f),
                    )
                    onDrawBehind {
                        val factor = pulseState?.value ?: 1f
                        drawRoundRect(
                            brush = rimBrush,
                            topLeft = rectTopLeft,
                            size = rectSize,
                            cornerRadius = corner,
                            alpha = factor.coerceIn(0.24f, 1f),
                            style = stroke,
                        )
                    }
                },
        )
    }
}

/**
 * 模型与思考深度二合一精工胶囊：
 * - 左半：当前模型名 + 自绘极细下箭头（轻点选模型、长按在官方 scopedModels 间轮换）；
 * - 右半（仅当官方 SDK `supportsThinking()` 为 true 时展开）：0.5dp 细线分隔 + 自绘状态圆点（off 为空心环，其余为语义色实心圆点）+ 等宽档位名，
 *   去掉了原先扎眼的彩色背景块，仅让 6dp 圆点承载思考深度语义色；轻点轮换档位、长按打开档位面板。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun UnifiedModelThinkingCapsule(
    modelLabel: String?,
    thinkingLevel: String,
    thinkingSupported: Boolean,
    onOpenModel: () -> Unit,
    onCycleModel: () -> Unit,
    onCycleThinking: () -> Unit,
    onPickThinking: () -> Unit,
) {
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val haptic = LocalHapticFeedback.current
    val shape = PiShapes.chip
    val capsuleBg = if (isDark) {
        Color.White.copy(alpha = 0.065f)
    } else {
        Color.Black.copy(alpha = 0.045f)
    }
    val hairline = if (isDark) {
        Color.White.copy(alpha = 0.11f)
    } else {
        Color.Black.copy(alpha = 0.09f)
    }

    Row(
        modifier = Modifier
            .height(28.dp)
            .clip(shape)
            .background(capsuleBg)
            .border(PiSpacing.hairlineThin, hairline, shape),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .fillMaxHeight()
                .widthIn(max = 176.dp)
                .combinedClickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = LocalIndication.current,
                    onClickLabel = tr("选择模型", "Select model"),
                    onClick = onOpenModel,
                    onLongClickLabel = tr("切换到下一个模型", "Cycle to next model"),
                    onLongClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onCycleModel()
                    },
                )
                .padding(start = 11.dp, end = if (thinkingSupported) 7.dp else 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                text = modelLabel ?: tr("选择模型", "Select model"),
                modifier = Modifier.weight(1f, fill = false),
                style = PiType.chipLabel,
                color = if (modelLabel != null) palette.text else palette.accent,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
            PiSmallChevronDown(color = palette.muted.copy(alpha = 0.85f))
        }

        if (thinkingSupported) {
            val active = !thinkingLevel.equals("off", ignoreCase = true)
            val dotColor = palette.thinking(thinkingLevel)
            Box(
                modifier = Modifier
                    .width(PiSpacing.hairlineThin)
                    .height(13.dp)
                    .background(palette.borderMuted.copy(alpha = 0.65f)),
            )
            Row(
                modifier = Modifier
                    .fillMaxHeight()
                    .combinedClickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = LocalIndication.current,
                        onClickLabel = tr(
                            "切换思考等级：${thinkingLabelOf(thinkingLevel)}",
                            "Cycle thinking level: ${thinkingLabelOf(thinkingLevel)}",
                        ),
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onCycleThinking()
                        },
                        onLongClickLabel = tr("选择思考等级", "Select thinking level"),
                        onLongClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onPickThinking()
                        },
                    )
                    .padding(start = 8.dp, end = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                PiThinkingDot(
                    active = active,
                    color = dotColor,
                    mutedColor = palette.muted,
                )
                Text(
                    text = thinkingLabelOf(thinkingLevel),
                    style = PiType.monoSmall.copy(
                        fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                    ),
                    color = if (active) palette.text else palette.muted,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * 右上角上下文仪表：
 * 去掉冗余灰色贴片底盒，用 16dp 自绘圆环 + 等宽数字 + 一枚「上下文」小标签呈现 —— 裸百分比
 * 本身读不懂是什么的进度，标签把「这是上下文窗口占用」说清楚；
 * 健康占用（<=70%）保持克制中性墨色，仅在 >70% 亮预警黄、>90% 亮预警红。
 */
@Composable
private fun ContextUsageMeter(
    usage: PiResponses.ContextUsage?,
    onClick: () -> Unit,
) {
    val palette = PiTheme.palette
    val percent = usage?.percent
    val labelColor = when {
        percent == null -> palette.muted
        percent > 90.0 -> palette.error
        percent > 70.0 -> palette.warning
        else -> palette.text
    }
    Row(
        modifier = Modifier
            .height(28.dp)
            .clip(PiShapes.tag)
            .clickable(
                onClickLabel = tr("查看上下文与用量", "View context and usage"),
                onClick = onClick,
            )
            .padding(horizontal = PiSpacing.small),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        PiContextRing(
            percent = percent,
            diameter = 16.dp,
            stroke = 1.8.dp,
            placeholderStyle = PiType.monoSmall,
            neutral = true,
        )
        if (percent != null) {
            Text(
                text = String.format(Locale.US, "%.0f%%", percent),
                style = PiType.numeric,
                color = labelColor,
                maxLines = 1,
            )
        }
    }
}

/**
 * 扩展注册的快捷入口胶囊（100% 保留官方扩展快捷与长按操控行为）：
 * 去掉与思考圆点撞色的实心主题色圆点，改用自绘 2×2 几何指令格图标与克制中性胶囊底，
 * 仅在存在可交互扩展面板（`hasInteractive`）时给予极轻的主题色提示。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ComposerExtensionChip(
    chip: ComposerExtensionChipState,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    val palette = PiTheme.palette
    val shape = PiShapes.chip
    val capsuleBg = lerp(palette.pageBg, palette.cardBg, 0.35f)
    val borderColor = if (chip.hasInteractive) {
        palette.accent.copy(alpha = 0.42f)
    } else {
        palette.borderMuted.copy(alpha = 0.58f)
    }
    val glyphColor = if (chip.hasInteractive) palette.accent else palette.muted
    val chipInteraction = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .piPressScale(chipInteraction, pressedScale = PiMotion.pressScale)
            .height(28.dp)
            .widthIn(max = 148.dp)
            .piSurface(
                depth = PiDepth.Flat,
                shape = shape,
                containerColor = capsuleBg,
                borderColor = borderColor,
                borderWidth = PiSpacing.hairlineThin,
            )
            .combinedClickable(
                interactionSource = chipInteraction,
                indication = LocalIndication.current,
                onClickLabel = tr("打开扩展中心", "Open extensions"),
                onClick = onClick,
                onLongClickLabel = if (onLongClick != null) tr("直接操控扩展面板", "Interact with extension panel") else null,
                onLongClick = onLongClick,
            )
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        PiShortcutGlyph(color = glyphColor)
        Text(
            text = chip.label,
            modifier = Modifier.weight(1f, fill = false),
            style = PiType.chipLabel,
            color = palette.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (chip.count > 1) {
            Box(
                modifier = Modifier
                    .piSurface(
                        depth = PiDepth.Flat,
                        shape = PiShapes.tag,
                        containerColor = palette.cardBg.copy(alpha = 0.85f),
                        borderColor = if (chip.hasInteractive) palette.accent.copy(alpha = 0.35f) else palette.borderMuted.copy(alpha = 0.55f),
                        borderWidth = PiSpacing.hairlineThin,
                    )
                    .padding(horizontal = 5.dp, vertical = 0.5.dp),
            ) {
                Text(
                    text = chip.count.toString(),
                    style = PiType.monoSmall.copy(fontWeight = FontWeight.Medium),
                    color = if (chip.hasInteractive) palette.accent else palette.muted,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun PiSmallChevronDown(color: Color) {
    Canvas(modifier = Modifier.size(width = 8.dp, height = 5.dp)) {
        val strokePx = 1.3.dp.toPx()
        val insetX = strokePx * 0.7f
        val topY = strokePx * 0.65f
        val bottomY = size.height - strokePx * 0.65f
        val path = Path().apply {
            moveTo(insetX, topY)
            lineTo(size.width * 0.5f, bottomY)
            lineTo(size.width - insetX, topY)
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

@Composable
private fun PiThinkingDot(
    active: Boolean,
    color: Color,
    mutedColor: Color,
) {
    Canvas(modifier = Modifier.size(6.dp)) {
        val center = Offset(size.width * 0.5f, size.height * 0.5f)
        if (active) {
            drawCircle(
                color = color,
                radius = size.minDimension * 0.45f,
                center = center,
            )
        } else {
            val strokePx = 1.2.dp.toPx()
            drawCircle(
                color = mutedColor.copy(alpha = 0.72f),
                radius = (size.minDimension - strokePx) * 0.46f,
                center = center,
                style = Stroke(width = strokePx),
            )
        }
    }
}

@Composable
private fun PiShortcutGlyph(color: Color) {
    Canvas(modifier = Modifier.size(10.dp)) {
        val gap = 1.8.dp.toPx()
        val cell = (size.minDimension - gap) * 0.5f
        val radius = CornerRadius(1.1.dp.toPx(), 1.1.dp.toPx())
        val cellSize = Size(cell, cell)
        drawRoundRect(color = color, topLeft = Offset(0f, 0f), size = cellSize, cornerRadius = radius)
        drawRoundRect(color = color.copy(alpha = 0.72f), topLeft = Offset(cell + gap, 0f), size = cellSize, cornerRadius = radius)
        drawRoundRect(color = color.copy(alpha = 0.72f), topLeft = Offset(0f, cell + gap), size = cellSize, cornerRadius = radius)
        drawRoundRect(color = color, topLeft = Offset(cell + gap, cell + gap), size = cellSize, cornerRadius = radius)
    }
}

/** 将外接实体键盘的非剪贴板控制键映射为终端 ANSI 序列，供扩展 `ctx.ui.onTerminalInput` 监听（绝不干扰软键盘与复制粘贴）。 */
private fun terminalSequenceOf(event: KeyEvent): String? {
    if (event.type != KeyEventType.KeyDown) return null
    if (event.key == Key.Escape) return "\u001b"
    if (event.key == Key.Tab) return "\t"
    val cp = event.utf16CodePoint
    if (event.isCtrlPressed && !event.isAltPressed && cp in 32..126) {
        val lower = cp.toChar().lowercaseChar()
        if (lower in 'a'..'z' && lower !in charArrayOf('a', 'c', 'v', 'x', 'z')) {
            return (lower.code - 'a'.code + 1).toChar().toString()
        }
    }
    if (event.isAltPressed && !event.isCtrlPressed && cp in 32..126) {
        return "\u001b" + cp.toChar()
    }
    return null
}

private data class SingleTextEdit(
    val prefixLen: Int,
    val suffixLen: Int,
    val sequence: String,
)

/**
 * 识别软键盘提交的单步纯插入（≤16 字符）或单字符退格，映射为 `ctx.ui.onTerminalInput` 序列。
 * 整段粘贴或大范围替换返回 null，避免误拦剪贴板粘贴。
 */
private fun detectSingleTextEdit(oldText: String, newText: String): SingleTextEdit? {
    if (oldText == newText) return null
    val minLen = minOf(oldText.length, newText.length)
    var prefix = 0
    while (prefix < minLen && oldText[prefix] == newText[prefix]) prefix++
    var suffix = 0
    while (
        suffix < minLen - prefix &&
        oldText[oldText.length - 1 - suffix] == newText[newText.length - 1 - suffix]
    ) {
        suffix++
    }
    val deletedLen = oldText.length - prefix - suffix
    val insertedLen = newText.length - prefix - suffix
    return when {
        deletedLen == 0 && insertedLen in 1..16 -> SingleTextEdit(
            prefixLen = prefix,
            suffixLen = suffix,
            sequence = newText.substring(prefix, newText.length - suffix),
        )
        insertedLen == 0 && deletedLen == 1 -> SingleTextEdit(
            prefixLen = prefix,
            suffixLen = suffix,
            sequence = "\u007f",
        )
        else -> null
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ComposerQuickKey(
    label: String,
    contentDescription: String,
    active: Boolean,
    activeColor: Color,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val shape = CircleShape
    val keyInteraction = remember { MutableInteractionSource() }
    val activeBg = activeColor.copy(alpha = if (isDark) 0.20f else 0.14f)
    val activeRim = activeColor.copy(alpha = if (isDark) 0.48f else 0.38f)
    Box(
        modifier = Modifier
            .piPressScale(keyInteraction, pressedScale = PiMotion.pressScaleStrong)
            .size(PiSpacing.composerToolSize)
            .clip(shape)
            .then(
                if (active) {
                    Modifier
                        .background(activeBg)
                        .border(PiSpacing.hairlineThin, activeRim, shape)
                } else {
                    Modifier
                },
            )
            .combinedClickable(
                interactionSource = keyInteraction,
                indication = LocalIndication.current,
                onClickLabel = contentDescription,
                onClick = onClick,
                onLongClickLabel = if (onLongClick != null) contentDescription else null,
                onLongClick = onLongClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = PiTheme.text.mono.copy(
                fontWeight = if (active) FontWeight.Bold else FontWeight.SemiBold,
                fontSize = 15.sp,
            ),
            color = if (active) activeColor else palette.muted.copy(alpha = 0.88f),
        )
    }
}

/**
 * 流式打字时的「引导 │ 后续」一体双段胶囊：
 * 与顶部「模型 ▾ │ ● 思考」胶囊共享完全一致的材质、圆角与发丝分隔，形成上下对称的精密仪表感。
 */
/**
 * 流式输入时的主次双触感动作胶囊（与右侧 36dp 停止圆钮严格等高齐平）：
 *  - 「引导（Steer）」：高优先级插队纠偏，采用克制琥珀柔光釉面底 + 高光细描边 + 轻抬升；
 *  - 「后续（Follow-up）」：次级排队动作，采用冷静中性 `surfaceContainerHighest` 胶囊拉开层级。
 */
@Composable
private fun UnifiedDeliveryCapsule(
    canSteer: Boolean,
    canFollowUp: Boolean,
    onSteer: () -> Unit,
    onFollowUp: () -> Unit,
) {
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val shape = CircleShape
    val steerBg = if (canSteer) {
        lerp(MaterialTheme.colorScheme.surfaceContainerHigh, palette.warning, if (isDark) 0.22f else 0.14f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.65f)
    }
    val steerBorder = if (canSteer) {
        palette.warning.copy(alpha = if (isDark) 0.52f else 0.42f)
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
    }
    val followBg = MaterialTheme.colorScheme.surfaceContainerHighest
    val followBorder = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.55f else 0.72f)

    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .height(36.dp)
                .piInteractiveSurface(
                    depth = if (canSteer) PiDepth.Raised else PiDepth.Flat,
                    shape = shape,
                    containerColor = steerBg,
                    borderColor = steerBorder,
                    borderWidth = if (canSteer) 0.9.dp else PiSpacing.hairlineThin,
                    enabled = canSteer,
                    role = Role.Button,
                    onClickLabel = tr("引导", "Steer"),
                    pressedScale = PiMotion.pressScale,
                    haptic = PiHaptic.None,
                    onClick = onSteer,
                )
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            PiSteerArrowGlyph(color = if (canSteer) palette.warning else palette.muted)
            Text(
                text = tr("引导", "Steer"),
                style = PiType.chipLabel.copy(fontWeight = FontWeight.SemiBold),
                color = if (canSteer) palette.text else palette.muted,
                maxLines = 1,
            )
        }
        Row(
            modifier = Modifier
                .height(36.dp)
                .piInteractiveSurface(
                    depth = if (canFollowUp) PiDepth.Card else PiDepth.Flat,
                    shape = shape,
                    containerColor = followBg,
                    borderColor = followBorder,
                    borderWidth = PiSpacing.hairlineThin,
                    enabled = canFollowUp,
                    role = Role.Button,
                    onClickLabel = tr("后续", "Follow-up"),
                    pressedScale = PiMotion.pressScale,
                    haptic = PiHaptic.None,
                    onClick = onFollowUp,
                )
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            PiFollowUpArrowGlyph(color = if (canFollowUp) palette.accent else palette.dim)
            Text(
                text = tr("后续", "Follow-up"),
                style = PiType.chipLabel.copy(fontWeight = FontWeight.Medium),
                color = if (canFollowUp) palette.text else palette.muted,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun PiSendArrowGlyph(color: Color) {
    Canvas(modifier = Modifier.size(PiSpacing.composerSendIcon)) {
        val stroke = 1.9.dp.toPx()
        val cx = size.width * 0.5f
        val top = 2.6.dp.toPx()
        val bottom = size.height - 2.6.dp.toPx()
        val wing = 4.2.dp.toPx()
        drawLine(
            color = color,
            start = Offset(cx, bottom),
            end = Offset(cx, top),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        val head = Path().apply {
            moveTo(cx - wing, top + wing)
            lineTo(cx, top)
            lineTo(cx + wing, top + wing)
        }
        drawPath(head, color, style = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
private fun PiPlayTriangleGlyph(color: Color) {
    Canvas(modifier = Modifier.size(16.dp)) {
        val path = Path().apply {
            moveTo(size.width * 0.28f, size.height * 0.16f)
            lineTo(size.width * 0.86f, size.height * 0.50f)
            lineTo(size.width * 0.28f, size.height * 0.84f)
            close()
        }
        drawPath(path, color)
    }
}

@Composable
private fun PiStopSquareGlyph(color: Color) {
    Canvas(modifier = Modifier.size(11.dp)) {
        val r = 2.dp.toPx()
        drawRoundRect(
            color = color,
            topLeft = Offset.Zero,
            size = size,
            cornerRadius = CornerRadius(r, r),
        )
    }
}

@Composable
private fun PiSteerArrowGlyph(color: Color) {
    Canvas(modifier = Modifier.size(11.dp)) {
        val stroke = 1.4.dp.toPx()
        val pad = 1.4.dp.toPx()
        val midY = size.height * 0.5f
        val head = 3.dp.toPx()
        drawLine(
            color = color,
            start = Offset(pad, midY),
            end = Offset(size.width - pad, midY),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        val path = Path().apply {
            moveTo(size.width - pad - head, midY - head)
            lineTo(size.width - pad, midY)
            lineTo(size.width - pad - head, midY + head)
        }
        drawPath(path, color, style = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
private fun PiFollowUpArrowGlyph(color: Color) {
    Canvas(modifier = Modifier.size(11.dp)) {
        val stroke = 1.4.dp.toPx()
        val pad = 1.4.dp.toPx()
        val midX = size.width * 0.5f
        val head = 3.dp.toPx()
        drawLine(
            color = color,
            start = Offset(midX, pad),
            end = Offset(midX, size.height - pad),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        val path = Path().apply {
            moveTo(midX - head, size.height - pad - head)
            lineTo(midX, size.height - pad)
            lineTo(midX + head, size.height - pad - head)
        }
        drawPath(path, color, style = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

private fun bashModeOf(draft: String): Boolean = draft.trimStart().startsWith("!")

private fun bashExcludedOf(draft: String): Boolean = draft.trimStart().startsWith("!!")
