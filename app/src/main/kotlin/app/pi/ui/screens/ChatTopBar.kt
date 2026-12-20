package app.pi.ui.screens

import app.pi.ui.components.PiTactile
import androidx.compose.ui.platform.LocalView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pi.bridge.DeviceCapability
import app.pi.bridge.DeviceCapabilityStore
import app.pi.bridge.HeadlessBrowserEngine
import app.pi.bridge.extractBrowserDisplayHost
import app.pi.i18n.tr
import app.pi.ui.chat.ChatAction
import app.pi.ui.chat.activity.ActivityDisplayMode
import app.pi.ui.components.PiDepth
import app.pi.ui.components.piCeramicSurface
import app.pi.ui.components.piFloatingCapsuleShadow
import app.pi.ui.components.LocalPiSheetDismiss
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcon
import app.pi.ui.components.PiIconSize
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiSheet
import app.pi.ui.components.PiType
import app.pi.ui.components.piClickable
import app.pi.ui.components.piInteractiveBackground
import app.pi.ui.components.piPressScale
import app.pi.ui.components.piInteractiveSurface
import app.pi.ui.components.piSurface
import app.pi.ui.theme.LocalPiSharedScope
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiSharedKeys
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.piSharedBounds

/**
 * 悬浮双胶囊对话顶栏（与底部悬浮工作台上下镜像呼应，彻底释放无界阅读画布）：
 *  - 左侧合并胶囊：消除原先「☰ 按钮 + 会话标题」双入口重复，合并为一枚自撑宽精工药丸
 *    （极简自绘侧栏微标 + 引擎呼吸状态点 + 会话名/工作区 + 极细下箭头），一键拉出会话抽屉；
 *  - 右侧工具胶囊：把新建会话 `+`、终端 `>_`（含运行绿点）、项目文件 `📁`、（宽屏/查找态 `🔍`）
 *    与 `⋯` 命令中心收进一枚同高发丝描边胶囊，彻底杜绝零散悬浮球噪点。
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun ChatTopBar(
    engineLabel: String,
    sessionTitle: String?,
    workspaceName: String? = null,
    extensionTitle: String? = null,
    searchOpen: Boolean,
    scrolled: Boolean,
    toolsExpanded: Boolean,
    toolDisplayMode: String = ActivityDisplayMode.CARDS,
    terminalRunningCount: Int = 0,
    onOpenSessions: () -> Unit,
    onOpenWorkspace: () -> Unit,
    onOpenTerminal: () -> Unit,
    onToggleSearch: (clearOnClose: Boolean) -> Unit,
    onJumpQuestion: (forward: Boolean) -> Unit,
    onToggleTools: () -> Unit,
    onSelectToolDisplayMode: (String) -> Unit = {},
    onAction: (ChatAction) -> Unit,
) {
    var commandCenterOpen by remember { mutableStateOf(false) }
    val palette = PiTheme.palette
    val wideScreen = app.pi.ui.theme.piWindowWidthDp() >= 520
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboardController = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val hideIme = {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }

    val subtitleText = remember(workspaceName, extensionTitle, sessionTitle) {
        dedupeTopBarSubtitle(
            workspaceName = workspaceName,
            extensionTitle = extensionTitle,
            sessionTitle = sessionTitle,
        )
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { testTag = "chat_top_bar" }
            .statusBarsPadding()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // 左侧合并会话胶囊：第一行对话名、第二行项目名（自动去重与标题重叠的扩展标题），柔和陶瓷/玻璃质感。
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart,
        ) {
            val sessionInteraction = remember { MutableInteractionSource() }
            FloatingTopCapsule(
                scrolled = scrolled,
                modifier = Modifier.piPressScale(sessionInteraction, pressedScale = PiMotion.pressScale),
            ) {
                val view = LocalView.current
                val sharedScope = LocalPiSharedScope.current
                Row(
                    modifier = Modifier
                        .heightIn(min = 42.dp)
                        .clickable(
                            interactionSource = sessionInteraction,
                            indication = LocalIndication.current,
                            role = Role.Button,
                            onClickLabel = tr("打开会话列表", "Open sessions"),
                        ) {
                            PiTactile.tick(view)
                            hideIme()
                            onOpenSessions()
                        }
                        .padding(start = 12.dp, end = 14.dp, top = 5.dp, bottom = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PiSidebarBarsGlyph(color = palette.dim)
                    Column(
                        modifier = Modifier.weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(1.5.dp, Alignment.CenterVertically),
                    ) {
                        Text(
                            text = sessionTitle ?: tr("新对话", "New Chat"),
                            modifier = Modifier.semantics {
                                heading()
                                testTag = "chat_session_title"
                            },
                            style = PiType.rowTitle.copy(
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = palette.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!subtitleText.isNullOrBlank()) {
                            val wsKey = workspaceName?.takeIf { it.isNotBlank() && subtitleText == it }
                            Text(
                                text = subtitleText,
                                modifier = if (sharedScope != null && wsKey != null) {
                                    with(sharedScope.shared) {
                                        piSharedBounds(
                                            PiSharedKeys.projectTitle(wsKey),
                                            sharedScope.visibility,
                                        )
                                    }
                                } else {
                                    Modifier
                                },
                                style = PiType.label,
                                color = palette.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }

        // 右侧聚合精工工具胶囊：主操作（新建会话）为一枚墨色实心圆钮，
        // 终端 / 项目文件 / 查找退为无底次要图标，`⋯` 命令中心由发丝分隔线单独成组。
        FloatingTopCapsule(scrolled = scrolled) {
            Row(
                modifier = Modifier
                    .heightIn(min = 42.dp)
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                FloatingCapsuleIcon(
                    onClick = {
                        hideIme()
                        onAction(ChatAction.NewSession)
                    },
                    contentDescription = tr("新建会话", "New session"),
                    icon = PiIcons.Add,
                )
                Box {
                    FloatingCapsuleAction(
                        onClick = {
                            hideIme()
                            onOpenTerminal()
                        },
                        contentDescription = if (terminalRunningCount > 0) {
                            tr("打开终端（$terminalRunningCount 个运行中）", "Open terminal ($terminalRunningCount running)")
                        } else {
                            tr("打开终端", "Open terminal")
                        },
                    ) {
                        PiTerminalGlyph(
                            color = if (terminalRunningCount > 0) palette.accent else palette.muted,
                        )
                    }
                    if (terminalRunningCount > 0) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 6.dp, end = 6.dp)
                                .size(5.5.dp)
                                .clip(CircleShape)
                                .background(palette.success),
                        )
                    }
                }
                FloatingCapsuleIcon(
                    onClick = {
                        hideIme()
                        onOpenWorkspace()
                    },
                    contentDescription = tr("项目与文件", "Project & Files"),
                    icon = PiIcons.Folder,
                )
                if (wideScreen || searchOpen) {
                    FloatingCapsuleIcon(
                        onClick = { onToggleSearch(false) },
                        contentDescription = if (searchOpen) tr("关闭对话内查找", "Close search") else tr("在对话里查找", "Search in chat"),
                        icon = PiIcons.Search,
                        highlighted = searchOpen,
                    )
                }
                Box(
                    modifier = Modifier
                        .padding(horizontal = 2.dp)
                        .width(PiSpacing.hairlineThin)
                        .height(14.dp)
                        .background(palette.borderMuted.copy(alpha = 0.45f)),
                )
                FloatingCapsuleIcon(
                    onClick = {
                        hideIme()
                        commandCenterOpen = true
                    },
                    contentDescription = tr("更多操作", "More actions"),
                    icon = PiIcons.MoreHorizontal,
                )
            }
        }
    }

    if (commandCenterOpen) {
        ChatCommandCenterSheet(
            engineLabel = engineLabel,
            sessionTitle = sessionTitle,
            workspaceName = workspaceName,
            searchOpen = searchOpen,
            toolsExpanded = toolsExpanded,
            toolDisplayMode = toolDisplayMode,
            onDismiss = { commandCenterOpen = false },
            onOpenWorkspace = {
                commandCenterOpen = false
                onOpenWorkspace()
            },
            onToggleSearch = {
                commandCenterOpen = false
                onToggleSearch(true)
            },
            onJumpQuestion = { forward ->
                // 连续点击上一问/下一问时不强关面板，让用户边看上方画布滚动边连续定位
                onJumpQuestion(forward)
            },
            onToggleTools = {
                commandCenterOpen = false
                onToggleTools()
            },
            onSelectToolDisplayMode = onSelectToolDisplayMode,
            onAction = { action ->
                commandCenterOpen = false
                onAction(action)
            },
        )
    }
}

/**
 * 顶部悬浮胶囊副标题去重：保留「项目名」，仅在扩展标题与主对话标题不重复时才拼接，
 * 避免 `sees · ◆ 关东 Redemption...` 在 42dp 胶囊里重复显示主标题。
 */
internal fun dedupeTopBarSubtitle(
    workspaceName: String?,
    extensionTitle: String?,
    sessionTitle: String?,
): String? {
    val ws = workspaceName?.trim()?.takeIf { it.isNotEmpty() }
    val extRaw = extensionTitle?.trim()?.takeIf { it.isNotEmpty() }
    val ext = extRaw?.takeIf { candidate ->
        if (candidate == ws || candidate == sessionTitle) return@takeIf false
        val coreSession = normalizeTitleCore(sessionTitle)
        val coreExt = normalizeTitleCore(candidate)
        if (coreSession.length >= 4 && coreExt.length >= 4 && (coreExt.contains(coreSession) || coreSession.contains(coreExt))) {
            false
        } else {
            true
        }
    }
    return when {
        ws != null && ext != null -> "$ws · $ext"
        ext != null -> ext
        else -> ws
    }
}

private fun normalizeTitleCore(raw: String?): String {
    if (raw.isNullOrBlank()) return ""
    val trimmed = raw.trim().dropWhile { ch ->
        !ch.isLetterOrDigit() && ch.code !in 0x4E00..0x9FFF
    }
    return trimmed.lowercase()
}

/**
 * 顶部悬浮精工胶囊外壳：柔和低饱和环境阴影 + 垂直微光泽表面 + 顶部高光/底部微深度描边，
 * 消除纯平半透明灰边带来的塑料贴纸感，浅色与深色主题均具备清晰实体层次。
 */
@Composable
private fun FloatingTopCapsule(
    scrolled: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val isDark = PiTheme.isDark
    val capsuleShape = RoundedCornerShape(21.dp)
    val shadowIntensity = if (isDark) (if (scrolled) 0.90f else 0.54f) else (if (scrolled) 0.86f else 0.52f)
    Box(
        modifier = modifier
            .piFloatingCapsuleShadow(
                shape = capsuleShape,
                isDark = isDark,
                intensity = shadowIntensity,
            )
            .piCeramicSurface(
                shape = capsuleShape,
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                borderWidth = 0.85.dp,
                topHighlightAlpha = if (isDark) (if (scrolled) 0.24f else 0.18f) else (if (scrolled) 0.98f else 0.88f),
                surfaceAlpha = if (isDark) 0.97f else 0.985f,
            ),
    ) {
        content()
    }
}

@Composable
private fun FloatingCapsuleAction(
    onClick: () -> Unit,
    contentDescription: String,
    primary: Boolean = false,
    content: @Composable () -> Unit,
) {
    val palette = PiTheme.palette
    val view = LocalView.current
    val actionInteraction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .piPressScale(actionInteraction, pressedScale = PiMotion.pressScaleStrong)
            .size(34.dp)
            .clip(CircleShape)
            .then(
                if (primary) {
                    Modifier.background(palette.accent.copy(alpha = if (PiTheme.isDark) 0.16f else 0.11f))
                } else {
                    Modifier
                },
            )
            .clickable(
                interactionSource = actionInteraction,
                indication = LocalIndication.current,
                role = Role.Button,
                onClickLabel = contentDescription,
                onClick = {
                    PiTactile.tick(view)
                    onClick()
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

@Composable
private fun FloatingCapsuleIcon(
    onClick: () -> Unit,
    contentDescription: String,
    icon: ImageVector,
    highlighted: Boolean = false,
    primary: Boolean = false,
) {
    val palette = PiTheme.palette
    FloatingCapsuleAction(
        onClick = onClick,
        contentDescription = contentDescription,
        primary = primary,
    ) {
        PiIcon(
            icon = icon,
            size = PiIconSize.Control,
            tint = when {
                primary -> palette.accent
                highlighted -> palette.accent
                else -> palette.muted
            },
            contentDescription = contentDescription,
        )
    }
}

/** 统一细线光学笔重的终端图标（圆角外框 + `>_`），替代实心黑块 Filled.Terminal。 */
@Composable
private fun PiTerminalGlyph(color: Color) {
    Canvas(modifier = Modifier.size(17.dp)) {
        val strokePx = 1.45.dp.toPx()
        val inset = strokePx * 0.6f
        val rectW = size.width - inset * 2f
        val rectH = size.height - inset * 2f - 1.5.dp.toPx()
        val topY = inset + 0.75.dp.toPx()
        drawRoundRect(
            color = color,
            topLeft = Offset(inset, topY),
            size = Size(rectW, rectH),
            cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
            style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
        val chevronLeft = size.width * 0.27f
        val chevronMid = size.width * 0.43f
        val cy = topY + rectH * 0.50f
        val chevronHalf = rectH * 0.17f
        drawLine(color, Offset(chevronLeft, cy - chevronHalf), Offset(chevronMid, cy), strokePx, StrokeCap.Round)
        drawLine(color, Offset(chevronMid, cy), Offset(chevronLeft, cy + chevronHalf), strokePx, StrokeCap.Round)
        drawLine(
            color,
            Offset(size.width * 0.53f, cy + chevronHalf),
            Offset(size.width * 0.73f, cy + chevronHalf),
            strokePx,
            StrokeCap.Round,
        )
    }
}

@Composable
private fun PiSidebarBarsGlyph(color: Color) {
    Canvas(modifier = Modifier.size(width = 14.5.dp, height = 11.dp)) {
        val stroke = 1.5.dp.toPx()
        val inset = stroke * 0.5f
        val topY = inset + 0.5.dp.toPx()
        val midY = size.height * 0.5f
        val botY = size.height - inset - 0.5.dp.toPx()
        drawLine(color, Offset(inset, topY), Offset(size.width - inset, topY), stroke, StrokeCap.Round)
        drawLine(color, Offset(inset, midY), Offset(size.width * 0.78f, midY), stroke, StrokeCap.Round)
        drawLine(color, Offset(inset, botY), Offset(size.width * 0.56f, botY), stroke, StrokeCap.Round)
    }
}

@Composable
private fun ChatCommandCenterSheet(
    engineLabel: String,
    sessionTitle: String?,
    workspaceName: String?,
    searchOpen: Boolean,
    toolsExpanded: Boolean,
    toolDisplayMode: String,
    onDismiss: () -> Unit,
    onOpenWorkspace: () -> Unit,
    onToggleSearch: () -> Unit,
    onJumpQuestion: (forward: Boolean) -> Unit,
    onToggleTools: () -> Unit,
    onSelectToolDisplayMode: (String) -> Unit,
    onAction: (ChatAction) -> Unit,
) {
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    PiSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 580.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = PiSpacing.pageHorizontal)
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 顶部会话抬头 + 可点工作区入口 + 静谧状态胶囊
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = sessionTitle ?: tr("当前对话", "Current Chat"),
                        style = PiType.title,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!workspaceName.isNullOrBlank()) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(
                                    onClickLabel = tr("打开项目与文件", "Open project & files"),
                                    onClick = {
                                        haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                                        onOpenWorkspace()
                                    },
                                )
                                .padding(vertical = 1.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = PiIcons.FolderOpen,
                                contentDescription = null,
                                modifier = Modifier.size(13.dp),
                                tint = palette.muted,
                            )
                            Text(
                                text = workspaceName,
                                style = PiTheme.text.meta,
                                color = palette.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Icon(
                                imageVector = PiIcons.ChevronRight,
                                contentDescription = null,
                                modifier = Modifier.size(13.dp),
                                tint = palette.dim,
                            )
                        }
                    }
                }
                val sheetDismiss = LocalPiSheetDismiss.current
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .piInteractiveBackground(
                            color = app.pi.ui.components.PiSheetChromeMetrics.sheetControlBg,
                            shape = CircleShape,
                            pressedScale = PiMotion.pressScaleStrong,
                            haptic = PiHaptic.Tick,
                        ) { (sheetDismiss ?: onDismiss)() },
                    contentAlignment = Alignment.Center,
                ) {
                    PiIcon(
                        icon = PiIcons.Close,
                        size = PiIconSize.Control,
                        tint = palette.muted,
                        contentDescription = tr("关闭", "Close"),
                    )
                }
            }

            // 顶部 2×3 极简单色高频入口（与设置页视觉语言 100% 统一，零六色彩块噪音）
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    QuickTile(
                        icon = PiIcons.Tree,
                        label = tr("会话树", "Session Tree"),
                        modifier = Modifier.weight(1f),
                        onClick = { onAction(ChatAction.OpenTree) },
                    )
                    QuickTile(
                        icon = PiIcons.FileText,
                        label = tr("系统提示词", "System Prompt"),
                        modifier = Modifier.weight(1f),
                        onClick = { onAction(ChatAction.ViewSystemPrompt) },
                    )
                    QuickTile(
                        icon = PiIcons.Refresh,
                        label = tr("重载扩展", "Reload"),
                        modifier = Modifier.weight(1f),
                        onClick = { onAction(ChatAction.ReloadResources) },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    QuickTile(
                        icon = PiIcons.Share,
                        label = tr("导出会话", "Export"),
                        modifier = Modifier.weight(1f),
                        onClick = { onAction(ChatAction.ExportSession) },
                    )
                    QuickTile(
                        icon = PiIcons.Info,
                        label = tr("会话统计", "Session Stats"),
                        modifier = Modifier.weight(1f),
                        onClick = { onAction(ChatAction.SessionStats) },
                    )
                    QuickTile(
                        icon = PiIcons.Settings,
                        label = tr("设置", "Settings"),
                        modifier = Modifier.weight(1f),
                        onClick = { onAction(ChatAction.OpenSettings) },
                    )
                }
            }

            // 内置浏览器入口（仅当用户在「设置 → 设备能力」启用内置浏览器时出现，零耦合）
            val context = LocalContext.current
            val capStore = remember(context) { DeviceCapabilityStore.get(context) }
            val capVersion by capStore.version.collectAsStateWithLifecycle()
            val browserEnabled = remember(capStore, capVersion) {
                capStore.isExtensionEnabled() && capStore.isEnabled(DeviceCapability.GpuRenderer)
            }
            if (browserEnabled) {
                val browserState by HeadlessBrowserEngine.uiState.collectAsStateWithLifecycle()
                val activeBrowserTab = browserState.activeTab
                val browserSubtitle = remember(activeBrowserTab?.url, activeBrowserTab?.title) {
                    val host = extractBrowserDisplayHost(activeBrowserTab?.url)
                    when {
                        !activeBrowserTab?.title.isNullOrBlank() && host.isNotEmpty() -> "${activeBrowserTab?.title} · $host"
                        host.isNotEmpty() -> host
                        else -> null
                    }
                } ?: tr("打开网页或提前登录，回到会话即可让 AI 接着操作", "Open a page or sign in, then return to chat for AI")
                ActionGroupCard(title = tr("内置浏览器", "Built-in Browser")) {
                    SheetActionRow(
                        icon = PiIcons.Language,
                        label = if (browserState.hasActiveSessions) {
                            tr("返回内置浏览器", "Return to Built-in Browser")
                        } else {
                            tr("打开内置浏览器", "Open Built-in Browser")
                        },
                        subtitle = browserSubtitle,
                        trailingBadge = if (browserState.sessions.isNotEmpty()) {
                            tr("${browserState.sessions.size} 个页面", "${browserState.sessions.size} open")
                        } else {
                            null
                        },
                        showChevron = browserState.sessions.isEmpty(),
                        onClick = {
                            onDismiss()
                            HeadlessBrowserEngine.openOverlay()
                        },
                    )
                }
            }

            // 视图与定位组
            val isCompactMode = ActivityDisplayMode.isCompact(toolDisplayMode)
            ActionGroupCard(title = tr("视图与定位", "View & Navigation")) {
                ToolDisplayModeSwitchRow(
                    selectedMode = toolDisplayMode,
                    onSelect = { mode ->
                        if (ActivityDisplayMode.normalize(toolDisplayMode) != mode) {
                            haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                            onSelectToolDisplayMode(mode)
                        }
                    },
                )
                SheetHairline()
                SheetActionRow(
                    icon = PiIcons.Search,
                    label = if (searchOpen) tr("关闭对话内查找", "Close search") else tr("查找内容 / 快速定位提问", "Search chat / jump prompts"),
                    showChevron = !searchOpen,
                    onClick = onToggleSearch,
                )
                SheetHairline()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PromptJumpButton(
                        icon = PiIcons.ChevronUp,
                        label = tr("上一条提问", "Prev prompt"),
                        modifier = Modifier.weight(1f),
                        onClick = {
                            haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                            onJumpQuestion(false)
                        },
                    )
                    PromptJumpButton(
                        icon = PiIcons.ChevronDown,
                        label = tr("下一条提问", "Next prompt"),
                        modifier = Modifier.weight(1f),
                        onClick = {
                            haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                            onJumpQuestion(true)
                        },
                    )
                }
                SheetHairline()
                SheetActionRow(
                    icon = if (toolsExpanded) PiIcons.UnfoldLess else PiIcons.UnfoldMore,
                    label = when {
                        isCompactMode && toolsExpanded -> tr("收起全部执行过程", "Collapse all traces")
                        isCompactMode -> tr("展开全部执行过程", "Expand all traces")
                        toolsExpanded -> tr("收起全部工具输出", "Collapse all tool outputs")
                        else -> tr("展开全部工具输出", "Expand all tool outputs")
                    },
                    trailingBadge = if (toolsExpanded) tr("已展开", "Expanded") else tr("已收起", "Collapsed"),
                    onClick = onToggleTools,
                )
                SheetHairline()
                SheetActionRow(
                    icon = PiIcons.Copy,
                    label = tr("复制最后一条回复", "Copy last response"),
                    onClick = { onAction(ChatAction.CopyLastAssistant) },
                )
            }

            // 当前会话与策略组
            ActionGroupCard(title = tr("当前会话与策略", "Session & Policy")) {
                SheetActionRow(
                    icon = PiIcons.Edit,
                    label = tr("重命名会话", "Rename session"),
                    showChevron = true,
                    onClick = { onAction(ChatAction.RenameSession) },
                )
                SheetHairline()
                SheetActionRow(
                    icon = PiIcons.Tree,
                    label = tr("从历史消息分叉", "Fork from message"),
                    subtitle = tr("回到某条用户消息创建独立分支会话", "Branch into a new session from an earlier prompt"),
                    showChevron = true,
                    onClick = { onAction(ChatAction.PickFork) },
                )
                SheetHairline()
                SheetActionRow(
                    icon = PiIcons.Copy,
                    label = tr("克隆当前会话", "Clone session"),
                    onClick = { onAction(ChatAction.CloneSession) },
                )
                SheetHairline()
                SheetActionRow(
                    icon = PiIcons.Compress,
                    label = tr("立即压缩上下文", "Compact context now"),
                    subtitle = tr("总结较早轮次释放上下文窗口", "Summarize earlier turns to free context window"),
                    onClick = { onAction(ChatAction.Compact) },
                )
                SheetHairline()
                SheetActionRow(
                    icon = PiIcons.Tune,
                    label = tr("队列与自动容错策略", "Queue & Auto-Policy"),
                    subtitle = tr("引导/后续投递方式、自动压缩与自动重试开关", "Steering/follow-up mode, auto-compaction & auto-retry"),
                    showChevron = true,
                    onClick = { onAction(ChatAction.ToolsSheet) },
                )
                SheetHairline()
                SheetActionRow(
                    icon = PiIcons.Upload,
                    label = tr("导入 JSONL 会话文件", "Import JSONL session"),
                    showChevron = true,
                    onClick = { onAction(ChatAction.ImportSession) },
                )
            }
        }
    }
}

@Composable
private fun PromptJumpButton(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Row(
        modifier = modifier
            .piInteractiveSurface(
                depth = PiDepth.Flat,
                shape = RoundedCornerShape(10.dp),
                containerColor = app.pi.ui.components.PiSheetChromeMetrics.sheetControlBg,
                role = Role.Button,
                onClickLabel = label,
                pressedScale = PiMotion.pressScale,
                haptic = PiHaptic.Tick,
                onClick = onClick,
            
            )
            .padding(vertical = 8.dp, horizontal = 10.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.82f),
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = label,
            style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun QuickTile(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Column(
        modifier = modifier
            .piInteractiveSurface(
                depth = PiDepth.Card,
                shape = RoundedCornerShape(14.dp),
                containerColor = app.pi.ui.components.PiSheetChromeMetrics.sheetCardBg,
                role = Role.Button,
                onClickLabel = label,
                pressedScale = PiMotion.pressScale,
                haptic = PiHaptic.Tick,
                onClick = onClick,
            
            )
            .padding(vertical = 12.dp, horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        app.pi.ui.components.PiIconTile(
            icon = icon,
            size = 34.dp,
            iconSize = 18.dp,
            containerColor = app.pi.ui.components.PiSheetChromeMetrics.sheetControlBg,
            contentDescription = null,
        )
        Text(
            text = label,
            style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ActionGroupCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Text(
            text = title,
            modifier = Modifier.padding(start = 6.dp),
            style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
            color = PiTheme.palette.muted,
        )
        app.pi.ui.components.PiCard(
            modifier = Modifier.fillMaxWidth(),
            depth = PiDepth.Card,
            shape = RoundedCornerShape(14.dp),
            containerColor = app.pi.ui.components.PiSheetChromeMetrics.sheetCardBg,
        ) {
            content()
        }
    }
}

@Composable
private fun SheetActionRow(
    icon: ImageVector,
    label: String,
    subtitle: String? = null,
    trailingBadge: String? = null,
    showChevron: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .piClickable(
                pressedScale = PiMotion.pressScaleSubtle,
                haptic = PiHaptic.Click,
                onClick = onClick,
            )
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(19.dp),
            tint = PiTheme.palette.muted,
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = label,
                style = PiType.rowTitle,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = PiTheme.text.meta,
                    color = PiTheme.palette.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailingBadge != null) {
            Text(
                text = trailingBadge,
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(app.pi.ui.components.PiSheetChromeMetrics.sheetControlBg)
                    .border(PiSpacing.hairlineThin, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f), RoundedCornerShape(999.dp))
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                style = PiTheme.text.meta,
                color = PiTheme.palette.muted,
                maxLines = 1,
            )
        } else if (showChevron) {
            Icon(
                imageVector = PiIcons.ChevronRight,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = PiTheme.palette.dim,
            )
        }
    }
}

@Composable
private fun ToolDisplayModeSwitchRow(
    selectedMode: String,
    onSelect: (String) -> Unit,
) {
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val normalized = ActivityDisplayMode.normalize(selectedMode)
    val isCompact = normalized == ActivityDisplayMode.COMPACT
    val trackBg = if (isDark) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.surfaceContainerHigh
    val activeBg = if (isDark) MaterialTheme.colorScheme.surfaceContainerHighest else Color.White
    val trackBorder = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.55f else 0.72f)
    val activeBorder = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.75f else 0.90f)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = PiIcons.Layers,
                contentDescription = null,
                modifier = Modifier.size(19.dp),
                tint = palette.muted,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = tr("工具与过程展示", "Tool & Process Display"),
                    style = PiType.rowTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (isCompact) {
                        tr("思考与工具收成单行摘要，正文更突出", "Folds trace into a calm bar so prose stands out")
                    } else {
                        tr("逐条展示工具卡片，对齐官方 Pi", "Shows each tool card individually, official Pi")
                    },
                    style = PiTheme.text.meta,
                    color = palette.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        val trackShape = RoundedCornerShape(10.dp)
        val itemShape = RoundedCornerShape(7.dp)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = trackShape,
            color = trackBg,
            border = BorderStroke(PiSpacing.hairlineThin, trackBorder),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                val options = listOf(
                    ActivityDisplayMode.CARDS to tr("Pi 原版", "Pi Original"),
                    ActivityDisplayMode.COMPACT to tr("专注折叠", "Compact"),
                )
                for ((value, label) in options) {
                    val selected = normalized == value
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(itemShape)
                            .background(if (selected) activeBg else Color.Transparent)
                            .border(
                                width = if (selected) PiSpacing.hairlineThin else 0.dp,
                                color = if (selected) activeBorder else Color.Transparent,
                                shape = itemShape,
                            )
                            .clickable(role = Role.RadioButton, onClick = { onSelect(value) })
                            .padding(vertical = 8.dp, horizontal = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            style = PiTheme.text.meta.copy(
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            ),
                            color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SheetHairline() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 45.dp),
        thickness = PiSpacing.hairlineThin,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
    )
}
