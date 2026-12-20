package app.pi.ui.extension

import app.pi.ui.components.PiStateBasicTextField

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pi.i18n.tr
import app.pi.ui.components.PiAutoFocus
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiDialog
import app.pi.ui.components.PiDialogAction
import app.pi.ui.components.PiDialogActions
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcon
import app.pi.ui.components.PiIconSize
import app.pi.ui.components.PiIconTile
import app.pi.ui.components.LocalPiSheetDismiss
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiSheet
import app.pi.ui.components.PiSheetChromeMetrics
import app.pi.ui.components.piClickable
import app.pi.ui.components.piInteractiveSurface
import app.pi.ui.components.piSurface
import app.pi.ui.settings.PiEditorField
import app.pi.ui.settings.PiSettingsMetrics
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.components.rememberPiClipboard
import app.pi.ui.components.PiTextField

/**
 * 扩展阻塞式交互弹窗宿主（对应 Pi SDK `ctx.ui.select` / `confirm` / `input` / `editor`）。
 *
 * ## 针对 Pi 扩展机制与手机单手操作的设计
 *
 *  - **`select` 与 `editor` 统一走底部 [PiSheet]**：Pi 扩展常用多级嵌套 `select` 菜单（如 `/rp`
 *    主菜单 → 子菜单 → 详情），统一留在底部拇指热区避免在居中弹窗与底部弹层之间来回跳动；
 *    `editor` 也天然需要全宽与软键盘联动空间。
 *  - **`confirm` 与 `input` 走居中 [PiDialog]**：权限/危险操作确认与单行快速输入在屏幕视觉焦点
 *    居中呈现，输入时自动聚焦并随 `imePadding()` 避让软键盘。
 *  - **`key(dialog.id)` + `resetKey = dialog.id` 强隔离**：当队列里前后两个扩展请求无缝顶上时，
 *    外层窗口保持稳定无闪烁，内部草稿、筛选词、列表滚动位与拖拽位移全部按 `dialog.id` 干净重置，
 *    绝不串号、绝不继承上一个弹窗的关闭或隐藏态。
 */
@Composable
fun ExtensionDialogHost(
    dialog: ExtensionDialog?,
    backlog: Int = 0,
    onAnswer: (String, ExtensionAnswer) -> Unit,
) {
    if (dialog == null) return

    val useSheet = dialog.method == ExtensionDialogMethod.Select ||
        dialog.method == ExtensionDialogMethod.Editor

    if (useSheet) {
        PiSheet(
            onDismiss = { onAnswer(dialog.id, ExtensionAnswer.Cancelled) },
            resetKey = dialog.id,
        ) {
            key(dialog.id) {
                var draft by remember(dialog.id) { mutableStateOf(dialog.prefill.orEmpty()) }
                when (dialog.method) {
                    ExtensionDialogMethod.Select -> SelectSheetContent(dialog, backlog, onAnswer)
                    ExtensionDialogMethod.Editor -> EditorSheetContent(dialog, draft, { draft = it }, backlog, onAnswer)
                    else -> Unit
                }
            }
        }
    } else {
        PiDialog(onDismissRequest = { onAnswer(dialog.id, ExtensionAnswer.Cancelled) }) {
            key(dialog.id) {
                var draft by remember(dialog.id) { mutableStateOf(dialog.prefill.orEmpty()) }
                DialogHeading(dialog)
                DialogMessage(dialog.message)
                if (dialog.method == ExtensionDialogMethod.Input) {
                    InputBody(dialog, draft, { draft = it }, onAnswer)
                }
                DialogActions(dialog, draft, onAnswer)
                DialogFooter(dialog, backlog)
            }
        }
    }
}

// ------------------------------------------------------------------- select sheet

/** 仅当选项数达到该阈值时显示筛选框，避免 2–8 项高频菜单出现冗余输入栏并误触弹出软键盘。 */
internal const val SelectFilterMinOptions = 9

/**
 * 纯展示语义判断：识别扩展选项里的「返回 / 关闭 / 取消 / 退出」类导航项，仅调整柔和视觉权重，
 * 点击仍原样回传完整 `option` 字符串（100% 忠实于 Pi 协议）。
 */
internal fun isNavigationSelectOption(rawOption: String): Boolean {
    val clean = stripAnsiControls(rawOption).trim()
    if (clean.isEmpty()) return false
    if (clean.startsWith("←") || clean.startsWith("↩") || clean.startsWith("✕") || clean.startsWith("×")) {
        return true
    }
    val lower = clean.lowercase()
    return lower.startsWith("返回") ||
        lower.startsWith("取消") ||
        lower.startsWith("关闭") ||
        lower.startsWith("退出") ||
        lower.startsWith("back") ||
        lower.startsWith("cancel") ||
        lower.startsWith("close") ||
        lower.startsWith("exit")
}

internal data class SelectTextPair(
    val primary: String,
    val secondary: String? = null,
)

/**
 * 纯展示排版拆解：把扩展选项末尾的括号摘要 `主标题（详情）` / `Label (meta)` 拆为主副两层显示，
 * 让列表一眼看出重点；仅作用于无 ANSI 转义色的纯文本，点击仍原样回传完整 `rawOption` 给 Pi SDK。
 */
internal fun splitSelectOptionDisplay(rawOption: String): SelectTextPair {
    if (rawOption.contains('\u001B')) return SelectTextPair(rawOption)
    val trimmed = rawOption.trim()
    if (trimmed.length < 5) return SelectTextPair(rawOption)
    val closeChar = trimmed.last()
    val openChar = when (closeChar) {
        '）' -> '（'
        ')' -> '('
        else -> return SelectTextPair(rawOption)
    }
    var depth = 0
    var openIdx = -1
    for (i in trimmed.lastIndex downTo 0) {
        when (trimmed[i]) {
            closeChar -> depth++
            openChar -> {
                depth--
                if (depth == 0) {
                    openIdx = i
                    break
                }
            }
        }
    }
    if (openIdx <= 0) return SelectTextPair(rawOption)
    val primary = trimmed.substring(0, openIdx).trimEnd()
    val detail = trimmed.substring(openIdx + 1, trimmed.lastIndex).trim()
    if (primary.isEmpty() || detail.isEmpty()) return SelectTextPair(rawOption)
    return SelectTextPair(primary = primary, secondary = detail)
}

/**
 * 纯展示排版拆解：把扩展传来的超长 `标题 · 副信息 · 状态` 拆成紧凑主标题 + 柔和上下文副标题，
 * 避免 3 行大号粗体压垮弹层头部；含 ANSI 转义色或短标题原样渲染。
 */
internal fun splitSelectHeaderDisplay(rawTitle: String): SelectTextPair {
    if (rawTitle.contains('\u001B')) return SelectTextPair(rawTitle)
    val trimmed = rawTitle.trim()
    if (trimmed.length < 24) return SelectTextPair(trimmed)
    val sep = " · "
    val idx = trimmed.indexOf(sep)
    if (idx <= 0) return SelectTextPair(trimmed)
    val primary = trimmed.substring(0, idx).trim()
    val secondary = trimmed.substring(idx + sep.length).trim()
    if (primary.isEmpty() || secondary.isEmpty()) return SelectTextPair(trimmed)
    return SelectTextPair(primary = primary, secondary = secondary)
}

@Composable
private fun SelectSheetContent(
    dialog: ExtensionDialog,
    backlog: Int,
    onAnswer: (String, ExtensionAnswer) -> Unit,
) {
    val palette = PiTheme.palette
    var query by remember(dialog.id) { mutableStateOf("") }
    val needle = query.trim().lowercase()
    val filtered = remember(dialog.options, needle) {
        if (needle.isEmpty()) dialog.options
        else dialog.options.filter { chromeText(it).lowercase().contains(needle) }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PiSettingsMetrics.pageHorizontal)
            .padding(top = 2.dp, bottom = 14.dp),
    ) {
        DialogHeading(
            dialog = dialog,
            onClose = { onAnswer(dialog.id, ExtensionAnswer.Cancelled) },
        )
        DialogMessage(dialog.message)

        if (dialog.options.size >= SelectFilterMinOptions) {
            Spacer(Modifier.height(DialogControlGap))
            PiEditorField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = tr("筛选选项（共 ${dialog.options.size} 项）", "Filter options (${dialog.options.size} total)"),
                height = PiSettingsMetrics.searchFieldHeight,
            )
            if (needle.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = tr("匹配 ${filtered.size} / ${dialog.options.size} 项", "${filtered.size} of ${dialog.options.size} matched"),
                    style = PiTheme.text.meta,
                    color = palette.dim,
                )
            }
        }

        Spacer(Modifier.height(DialogControlGap))
        val shape = RoundedCornerShape(DialogListRadius)
        if (dialog.options.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .piSurface(
                        depth = PiDepth.Card,
                        shape = shape,
                        containerColor = PiSheetChromeMetrics.sheetCardBg,
                        borderColor = palette.borderMuted.copy(alpha = 0.55f),
                    )
                    .padding(PiSpacing.cardPadding),
            ) {
                Text(
                    tr("这个扩展没有给出任何选项。", "This extension provided no options."),
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.warning,
                )
            }
        } else {
            if (filtered.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .piSurface(
                            depth = PiDepth.Card,
                            shape = shape,
                            containerColor = PiSheetChromeMetrics.sheetCardBg,
                            borderColor = palette.borderMuted.copy(alpha = 0.55f),
                        )
                        .padding(PiSpacing.cardPadding),
                ) {
                    Text(
                        tr("没有匹配「$query」的选项。", "No options matching \"$query\"."),
                        style = PiTheme.text.meta,
                        color = palette.muted,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .heightIn(max = SelectListMaxHeight),
                    verticalArrangement = Arrangement.spacedBy(app.pi.ui.components.PiCardGroupMetrics.itemGap),
                ) {
                    itemsIndexed(filtered, key = { index, opt -> "$index:$opt" }, contentType = { _, _ -> "select_option" }) { index, option ->
                        app.pi.ui.components.PiCardGroupRow(
                            position = app.pi.ui.components.PiCardGroupPosition.of(index, filtered.size),
                            containerColor = PiSheetChromeMetrics.sheetCardBg,
                            borderColor = palette.borderMuted.copy(alpha = 0.55f),
                            contentPadding = PaddingValues(0.dp),
                            lightweight = true,
                        ) {
                            SelectOptionRow(dialog.id, option, onAnswer)
                        }
                    }
                }
            }
        }

        DialogFooter(dialog, backlog)
    }
}

@Composable
private fun SelectOptionRow(
    dialogId: String,
    option: String,
    onAnswer: (String, ExtensionAnswer) -> Unit,
) {
    val palette = PiTheme.palette
    val isNav = remember(option) { isNavigationSelectOption(option) }
    val split = remember(option) { splitSelectOptionDisplay(option) }
    val spans = remember(option) { if (split.secondary == null) chromeSpans(option) else emptyList() }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = SelectOptionMinHeight)
            .piClickable(
                role = Role.Button,
                pressedScale = PiMotion.pressScaleSubtle,
                haptic = PiHaptic.Click,
                onClick = { onAnswer(dialogId, ExtensionAnswer.Value(option)) },
            )
            .padding(horizontal = 14.dp, vertical = 11.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (split.secondary != null) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = split.primary,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontWeight = if (isNav) FontWeight.Normal else FontWeight.Medium,
                        lineHeight = 20.sp,
                    ),
                    color = if (isNav) palette.muted else palette.text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = split.secondary,
                    style = PiTheme.text.meta.copy(
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                    ),
                    color = if (isNav) palette.dim else palette.muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            ExtensionSpans(
                spans = spans,
                defaultColor = if (isNav) palette.muted else palette.text,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = if (isNav) FontWeight.Normal else FontWeight.Medium,
                ),
                modifier = Modifier.weight(1f),
                richStyle = true,
            )
        }
        if (!isNav) {
            PiIcon(
                icon = PiIcons.ChevronRight,
                size = PiIconSize.Control,
                tint = palette.dim.copy(alpha = 0.72f),
                contentDescription = null,
            )
        }
    }
}

// ------------------------------------------------------------------- editor sheet

/** 宽屏多行编辑面板：全宽底部弹层承载多行文本，配合 PiSheet 统一处理手势条与软键盘避让。 */
@Composable
private fun EditorSheetContent(
    dialog: ExtensionDialog,
    draft: String,
    onDraftChange: (String) -> Unit,
    backlog: Int,
    onAnswer: (String, ExtensionAnswer) -> Unit,
) {
    val lines = remember(draft) { if (draft.isEmpty()) 0 else draft.count { it == '\n' } + 1 }
    val clipboard = rememberPiClipboard()

    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = PiSettingsMetrics.pageHorizontal)
            .padding(top = 2.dp, bottom = 14.dp),
    ) {
        DialogHeading(
            dialog = dialog,
            onClose = { onAnswer(dialog.id, ExtensionAnswer.Cancelled) },
        )
        DialogMessage(dialog.message)
        Spacer(Modifier.height(DialogControlGap))
        PiTextField(
            value = draft,
            onValueChange = onDraftChange,
            placeholder = dialog.placeholder ?: tr("编辑内容", "Edit text"),
            singleLine = false,
            maxLines = 14,
            minHeight = 148.dp,
            containerColor = PiSheetChromeMetrics.sheetControlBg,
        )
        Spacer(Modifier.height(PiSpacing.small))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                tr("$lines 行 · ${draft.length} 字", "$lines lines · ${draft.length} chars"),
                style = PiTheme.text.meta,
                color = PiTheme.palette.dim,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    modifier = Modifier
                        .heightIn(min = 32.dp)
                        .piInteractiveSurface(
                            depth = PiDepth.Raised,
                            shape = CircleShape,
                            containerColor = PiTheme.palette.accent.copy(alpha = 0.12f),
                            borderColor = PiTheme.palette.accent.copy(alpha = 0.34f),
                            role = Role.Button,
                            pressedScale = PiMotion.pressScale,
                            haptic = PiHaptic.Tick,
                            onClick = {
                                val clip = clipboard.readText()
                                if (!clip.isNullOrEmpty()) onDraftChange(if (draft.isEmpty()) clip else draft + clip)
                            },
                        
                        )
                        .padding(horizontal = 11.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    PiIcon(
                        icon = PiIcons.Paste,
                        size = PiIconSize.Inline,
                        tint = PiTheme.palette.accent,
                        contentDescription = null,
                    )
                    Text(
                        tr("粘贴", "Paste"),
                        style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                        color = PiTheme.palette.accent,
                    )
                }
                if (draft.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .heightIn(min = 32.dp)
                            .piInteractiveSurface(
                                depth = PiDepth.Flat,
                                shape = CircleShape,
                                containerColor = PiSheetChromeMetrics.sheetControlBg,
                                borderColor = PiTheme.palette.borderMuted.copy(alpha = 0.5f),
                                role = Role.Button,
                                pressedScale = PiMotion.pressScale,
                                haptic = PiHaptic.Tick,
                                onClick = { onDraftChange("") },
                            
                            )
                            .padding(horizontal = 11.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        PiIcon(
                            icon = PiIcons.Close,
                            size = PiIconSize.Inline,
                            tint = PiTheme.palette.muted,
                            contentDescription = null,
                        )
                        Text(
                            tr("清空", "Clear"),
                            style = PiTheme.text.meta,
                            color = PiTheme.palette.muted,
                        )
                    }
                }
            }
        }
        DialogActions(dialog, draft, onAnswer)
        DialogFooter(dialog, backlog)
    }
}

// -------------------------------------------------------------- input / shared

@Composable
private fun InputBody(
    dialog: ExtensionDialog,
    value: String,
    onValueChange: (String) -> Unit,
    onAnswer: (String, ExtensionAnswer) -> Unit,
) {
    Spacer(Modifier.height(DialogControlGap))
    PiTextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = dialog.placeholder ?: tr("输入内容", "Enter text"),
        singleLine = true,
        minHeight = FieldHeight,
        containerColor = PiSheetChromeMetrics.sheetControlBg,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onAnswer(dialog.id, ExtensionAnswer.Value(value)) }),
    )
}

@Composable
private fun DialogHeading(
    dialog: ExtensionDialog,
    onClose: (() -> Unit)? = null,
) {
    val palette = PiTheme.palette
    val isPermission = dialog.blockedKind == "permission" ||
        (dialog.blockedKind == null && dialog.method == ExtensionDialogMethod.Confirm)
    val isLogin = dialog.blockedKind == "login"
    val (icon, badgeTint) = when {
        isPermission -> PiIcons.Warning to palette.warning
        dialog.method == ExtensionDialogMethod.Select -> PiIcons.List to palette.accent
        else -> PiIcons.Edit to palette.accent
    }
    val kindLabel = when {
        isPermission -> tr("权限确认", "Permission")
        isLogin -> tr("登录认证", "Sign in")
        else -> null
    }
    val isSelect = dialog.method == ExtensionDialogMethod.Select
    val showBadge = !isSelect || isPermission || isLogin
    val titleText = dialog.title.ifBlank { dialog.method.fallbackTitle }
    val headerSplit = remember(titleText, isSelect) {
        if (isSelect) splitSelectHeaderDisplay(titleText) else SelectTextPair(titleText)
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = if (headerSplit.secondary != null) Alignment.Top else Alignment.CenterVertically,
    ) {
        if (showBadge) {
            PiIconTile(
                icon = icon,
                size = 28.dp,
                iconSize = 16.dp,
                tone = badgeTint,
                shape = CircleShape,
                contentDescription = null,
            )
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(top = if (headerSplit.secondary != null) 1.dp else 0.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            if (kindLabel != null) {
                Text(
                    text = kindLabel,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = badgeTint,
                    maxLines = 1,
                )
            }
            if (headerSplit.secondary != null) {
                Text(
                    text = headerSplit.primary,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 15.5.sp,
                        lineHeight = 21.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = palette.text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = headerSplit.secondary,
                    style = PiTheme.text.meta.copy(
                        fontSize = 12.sp,
                        lineHeight = 16.5.sp,
                    ),
                    color = palette.muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                ExtensionSpans(
                    spans = remember(titleText) { chromeSpans(titleText) },
                    defaultColor = palette.text,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 15.5.sp,
                        lineHeight = 21.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    richStyle = true,
                )
            }
        }
        dialog.remainingSeconds()?.let { secs ->
            Text(
                text = "${secs}s",
                modifier = Modifier
                    .clip(CircleShape)
                    .background(palette.warning.copy(alpha = 0.16f))
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                style = PiTheme.text.monoSmall.copy(fontWeight = FontWeight.SemiBold),
                color = palette.warning,
                maxLines = 1,
            )
        }
        if (onClose != null) {
            val closeLabel = tr("关闭", "Close")
            val sheetDismiss = LocalPiSheetDismiss.current
            PiIconTile(
                icon = PiIcons.Close,
                modifier = Modifier.piClickable(
                    role = Role.Button,
                    onClickLabel = closeLabel,
                    pressedScale = PiMotion.pressScaleStrong,
                    haptic = PiHaptic.Tick,
                    onClick = { (sheetDismiss ?: onClose)() },
                ),
                size = 30.dp,
                iconSize = 15.dp,
                tone = palette.muted,
                containerColor = PiSheetChromeMetrics.sheetControlBg,
                shape = CircleShape,
                contentDescription = closeLabel,
            )
        }
    }
    if (dialog.timed) CountdownRow(dialog)
}

@Composable
private fun CountdownRow(dialog: ExtensionDialog) {
    val palette = PiTheme.palette
    val total = (dialog.timeoutMs ?: 1L).coerceAtLeast(1L)
    val remaining = (dialog.remainingMs ?: total).coerceIn(0L, total)
    val fraction = (remaining.toFloat() / total.toFloat()).coerceIn(0f, 1f)
    Spacer(Modifier.height(DialogControlGap))
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(4.dp)
            .clip(CircleShape)
            .background(palette.borderMuted.copy(alpha = 0.45f)),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(fraction)
                .height(4.dp)
                .clip(CircleShape)
                .background(palette.warning),
        )
    }
}

@Composable
private fun DialogMessage(message: String?) {
    if (message.isNullOrBlank()) return
    Spacer(Modifier.height(DialogControlGap))
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 260.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        SelectionContainer {
            ExtensionSpans(
                spans = remember(message) { chromeSpans(message) },
                defaultColor = PiTheme.palette.text,
                style = MaterialTheme.typography.bodyMedium,
                richStyle = true,
            )
        }
    }
}

@Composable
private fun DialogActions(
    dialog: ExtensionDialog,
    draft: String,
    onAnswer: (String, ExtensionAnswer) -> Unit,
) {
    PiDialogActions {
        when (dialog.method) {
            ExtensionDialogMethod.Select -> PiDialogAction(
                label = tr("取消", "Cancel"),
                primary = false,
                onClick = { onAnswer(dialog.id, ExtensionAnswer.Cancelled) },
            )
            ExtensionDialogMethod.Confirm -> {
                PiDialogAction(
                    label = tr("拒绝", "Decline"),
                    primary = false,
                    onClick = { onAnswer(dialog.id, ExtensionAnswer.Confirmed(false)) },
                )
                PiDialogAction(
                    label = tr("允许", "Allow"),
                    primary = true,
                    onClick = { onAnswer(dialog.id, ExtensionAnswer.Confirmed(true)) },
                )
            }
            ExtensionDialogMethod.Input,
            ExtensionDialogMethod.Editor,
            -> {
                PiDialogAction(
                    label = tr("取消", "Cancel"),
                    primary = false,
                    onClick = { onAnswer(dialog.id, ExtensionAnswer.Cancelled) },
                )
                PiDialogAction(
                    label = tr("确定", "OK"),
                    primary = true,
                    onClick = { onAnswer(dialog.id, ExtensionAnswer.Value(draft)) },
                )
            }
        }
    }
}

@Composable
private fun DialogFooter(dialog: ExtensionDialog, backlog: Int) {
    val parts = buildList {
        if (backlog > 0) {
            add(tr("还有 $backlog 个扩展对话框在排队", "$backlog more extension dialog(s) queued"))
        }
        if (dialog.timed) {
            add(
                tr(
                    "超时后${dialog.method.timeoutVerb}，晚到的回复会被丢弃。",
                    "Will ${dialog.method.timeoutVerb} on timeout; late answers are ignored.",
                ),
            )
        }
    }
    if (parts.isEmpty()) return
    Spacer(Modifier.height(DialogControlGap))
    Text(
        text = parts.joinToString(tr("。", " ")),
        style = PiTheme.text.meta,
        color = PiTheme.palette.muted,
    )
}

@Composable
private fun ExtField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    singleLine: Boolean,
    height: Dp?,
    paddingHorizontal: Dp,
    paddingVertical: Dp,
    onSubmit: () -> Unit,
    minLinesOverride: Int = EditorMinLines,
    maxLinesOverride: Int = EditorMaxLines,
    inSheet: Boolean = false,
) {
    val palette = PiTheme.palette
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val focusRequester = remember { FocusRequester() }
    PiAutoFocus(focusRequester)
    val shape = RoundedCornerShape(FieldRadius)
    val fieldBg = if (inSheet) {
        PiSheetChromeMetrics.sheetCardBg
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (height != null) Modifier.height(height) else Modifier)
            .piSurface(
                depth = PiDepth.Flat,
                shape = shape,
                containerColor = fieldBg,
                borderColor = if (focused) palette.borderAccent else palette.borderMuted.copy(alpha = 0.7f),
                borderWidth = 1.dp,
            )
            .padding(horizontal = paddingHorizontal, vertical = paddingVertical),
        verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top,
    ) {
        PiStateBasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier
                .weight(1f)
                .focusRequester(focusRequester),
            textStyle = (if (singleLine) MaterialTheme.typography.bodyMedium else PiTheme.text.mono)
                .copy(color = palette.text),
            singleLine = singleLine,
            minLines = if (singleLine) 1 else minLinesOverride,
            maxLines = if (singleLine) 1 else maxLinesOverride,
            cursorBrush = SolidColor(palette.accent),
            interactionSource = interaction,
            keyboardOptions = KeyboardOptions(
                imeAction = if (singleLine) ImeAction.Done else ImeAction.Default,
            ),
            keyboardActions = KeyboardActions(onDone = { onSubmit() }),
            decorationBox = { inner ->
                if (value.isEmpty()) {
                    ExtensionSpans(
                        spans = remember(placeholder) { chromeSpans(placeholder) },
                        defaultColor = palette.muted,
                        style = if (singleLine) MaterialTheme.typography.bodyMedium else PiTheme.text.mono,
                        maxLines = 1,
                    )
                }
                inner()
            },
        )
        if (singleLine && value.isNotEmpty()) {
            Spacer(Modifier.width(4.dp))
            val clearLabel = tr("清空", "Clear")
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .piClickable(
                        role = Role.Button,
                        onClickLabel = clearLabel,
                        pressedScale = PiMotion.pressScaleStrong,
                        haptic = PiHaptic.Tick,
                        onClick = { onValueChange("") },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                PiIcon(
                    icon = PiIcons.Close,
                    size = PiIconSize.Inline,
                    tint = palette.dim,
                    contentDescription = clearLabel,
                )
            }
        }
    }
}

private val DialogControlGap = 10.dp
private val DialogListRadius = 14.dp
private val SelectListMaxHeight = 480.dp
private val SelectOptionMinHeight = 48.dp
private val FieldHeight = 44.dp
private val FieldRadius = 12.dp
private const val EditorMinLines = 4
private const val EditorMaxLines = 10
