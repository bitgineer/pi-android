package app.pi.ui.browser

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pi.bridge.BrowserTabSummary
import app.pi.bridge.BrowserUiState
import app.pi.bridge.BrowserUserRequest
import app.pi.bridge.HeadlessBrowserEngine
import app.pi.bridge.extractBrowserDisplayHost
import app.pi.i18n.tr
import app.pi.ui.components.PiHairline
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiType
import app.pi.ui.components.piCeramicSurface
import app.pi.ui.components.piClickable
import app.pi.ui.components.piFloatingCapsuleShadow
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiTheme
import kotlin.math.roundToInt

/**
 * Draggable, resizable Floating Browser Window (PiP).
 * Keeps surrounding Chat fully touch-through, supports live AI visual cursor/timeline,
 * Touch-to-Takeover, one-tap collapse to the edge bubble, and zero-reload expansion to Full-Screen.
 */
@Composable
internal fun FloatingBrowserWindow(
    uiState: BrowserUiState,
    activeTab: BrowserTabSummary?,
    pendingReq: BrowserUserRequest?,
    urlDraft: String,
    onUrlDraftChange: (String) -> Unit,
    urlFocused: Boolean,
    onUrlFocusChange: (Boolean) -> Unit,
    urlFocusRequester: FocusRequester,
    menuExpanded: Boolean,
    onMenuExpandedChange: (Boolean) -> Unit,
    tabStripExpanded: Boolean,
    onTabStripExpandedChange: (Boolean) -> Unit,
    timelineExpanded: Boolean,
    onTimelineExpandedChange: (Boolean) -> Unit,
    clearedNotice: Boolean,
    onClearedNotice: () -> Unit,
    copiedNotice: Boolean,
    onCopiedNotice: () -> Unit,
    initialized: Boolean,
    widthDp: Float,
    heightDp: Float,
    offsetXDp: Float,
    offsetYDp: Float,
    onInitGeometry: (w: Float, h: Float, x: Float, y: Float) -> Unit,
    onMove: (newXDp: Float, newYDp: Float) -> Unit,
    onResize: (newWDp: Float, newHDp: Float) -> Unit,
    onSubmitUrl: (String) -> Unit,
    onOpenFindFullScreen: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenDevTools: () -> Unit,
    onOpenSearchEngine: () -> Unit,
    onAskPi: ((url: String, title: String) -> Unit)?,
    onExpandFullScreen: () -> Unit,
    onMinimize: () -> Unit,
    webViewSlot: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val screenW = maxWidth.value
        val screenH = maxHeight.value
        val statusTop = with(density) { WindowInsets.statusBars.getTop(density).toDp().value }
        val navBottom = with(density) { WindowInsets.navigationBars.getBottom(density).toDp().value }
        val imeBottom = with(density) { WindowInsets.ime.getBottom(density).toDp().value }

        val marginH = 8f
        val safeTop = statusTop + 6f
        val safeBottom = maxOf(navBottom, imeBottom) + 8f
        val minW = 236f.coerceAtMost((screenW - marginH * 2f).coerceAtLeast(180f))
        val maxW = (screenW - marginH * 2f).coerceAtLeast(minW)
        val minH = 228f.coerceAtMost((screenH - safeTop - safeBottom).coerceAtLeast(180f))
        val maxH = (screenH - safeTop - safeBottom).coerceAtLeast(minH)

        LaunchedEffect(initialized, screenW, screenH, statusTop) {
            if (!initialized && screenW > 0f && screenH > 0f) {
                val initW = (maxW * 0.92f).coerceIn(minW, minOf(388f, maxW))
                val initH = (screenH * 0.56f).coerceIn(
                    minH,
                    minOf(520f, (screenH - safeTop - navBottom - 16f).coerceAtLeast(minH)),
                )
                val initX = ((screenW - initW) / 2f).coerceIn(marginH, (screenW - initW - marginH).coerceAtLeast(marginH))
                val initY = (statusTop + 52f).coerceIn(safeTop, (screenH - navBottom - initH - 12f).coerceAtLeast(safeTop))
                onInitGeometry(initW, initH, initX, initY)
            }
        }

        val effW = widthDp.coerceIn(minW, maxW)
        val effH = heightDp.coerceIn(minH, maxH)
        val maxX = (screenW - effW - marginH).coerceAtLeast(marginH)
        val maxY = (screenH - safeBottom - effH).coerceAtLeast(safeTop)
        val effX = offsetXDp.coerceIn(marginH, maxX)
        val effY = offsetYDp.coerceIn(safeTop, maxY)

        val currentEffX by rememberUpdatedState(effX)
        val currentEffY by rememberUpdatedState(effY)
        val currentMaxX by rememberUpdatedState(maxX)
        val currentMaxY by rememberUpdatedState(maxY)
        val currentSafeTop by rememberUpdatedState(safeTop)
        val currentEffW by rememberUpdatedState(effW)
        val currentEffH by rememberUpdatedState(effH)
        val currentMinW by rememberUpdatedState(minW)
        val currentMaxW by rememberUpdatedState(maxW)
        val currentMinH by rememberUpdatedState(minH)
        val currentMaxH by rememberUpdatedState(maxH)

        val displayHost = remember(activeTab?.url) { extractBrowserDisplayHost(activeTab?.url) }
        val isHttps = activeTab?.url?.startsWith("https://", ignoreCase = true) == true
        val hasError = !activeTab?.lastError.isNullOrBlank()
        val animatedProgress by animateFloatAsState(
            targetValue = if (activeTab?.loading == true) {
                (activeTab.progress / 100f).coerceIn(0.08f, 0.96f)
            } else {
                0f
            },
            animationSpec = PiMotion.tweenQuick(),
            label = "browser-floating-progress",
        )
        val shape = RoundedCornerShape(18.dp)
        val chromeBg = MaterialTheme.colorScheme.surfaceContainerHigh

        Box(
            modifier = Modifier
                .offset {
                    IntOffset(
                        x = with(density) { effX.dp.roundToPx() },
                        y = with(density) { effY.dp.roundToPx() },
                    )
                }
                .width(effW.dp)
                .height(effH.dp)
                .piFloatingCapsuleShadow(shape = shape, isDark = isDark, intensity = 0.85f)
                .clip(shape)
                .background(chromeBg)
                .border(
                    width = 0.8.dp,
                    color = if (pendingReq != null) palette.warning.copy(alpha = 0.7f)
                    else palette.border.copy(alpha = if (isDark) 0.55f else 0.4f),
                    shape = shape,
                ),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Draggable Top Header + Compact Omnibox
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(chromeBg)
                        .pointerInput(Unit) {
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                val dxDp = dragAmount.x / density.density
                                val dyDp = dragAmount.y / density.density
                                onMove(
                                    (currentEffX + dxDp).coerceIn(marginH, currentMaxX),
                                    (currentEffY + dyDp).coerceIn(currentSafeTop, currentMaxY),
                                )
                            }
                        }
                        .padding(start = 8.dp, end = 6.dp, top = 7.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    // Drag indicator dot
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(
                                when {
                                    pendingReq != null -> palette.warning
                                    uiState.agentActionLabel != null || activeTab?.loading == true -> palette.accent
                                    else -> palette.success
                                },
                            ),
                    )
                    Spacer(Modifier.width(2.dp))
                    // Compact omnibox pill
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .height(30.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainer)
                            .border(
                                width = if (urlFocused) 1.dp else 0.5.dp,
                                color = if (urlFocused) palette.accent.copy(alpha = 0.6f) else palette.border.copy(alpha = 0.28f),
                                shape = RoundedCornerShape(999.dp),
                            )
                            .padding(horizontal = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = when {
                                hasError -> PiIcons.ShieldAlert
                                isHttps -> PiIcons.Verified
                                else -> PiIcons.Search
                            },
                            contentDescription = null,
                            modifier = Modifier.size(12.dp),
                            tint = when {
                                hasError -> palette.error
                                isHttps -> palette.success
                                else -> palette.muted
                            },
                        )
                        Box(
                            modifier = Modifier.weight(1f),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            BrowserOmniboxField(
                                urlDraft = urlDraft,
                                displayHost = displayHost,
                                urlFocused = urlFocused,
                                onUrlDraftChange = onUrlDraftChange,
                                onUrlFocusChange = onUrlFocusChange,
                                onSubmitUrl = onSubmitUrl,
                                focusRequester = urlFocusRequester,
                                textStyle = PiType.label.copy(fontSize = 12.sp),
                                accentColor = palette.accent,
                                textColor = palette.text,
                                placeholderColor = palette.muted,
                            )
                        }
                    }

                    FloatingHeaderIconButton(
                        icon = PiIcons.Timeline,
                        contentDescription = tr("AI 操作时间线", "AI Timeline"),
                        tint = if (timelineExpanded) palette.accent else null,
                        onClick = { onTimelineExpandedChange(!timelineExpanded) },
                    )
                    FloatingHeaderIconButton(
                        icon = PiIcons.Fullscreen,
                        contentDescription = tr("全屏展开", "Expand full screen"),
                        onClick = onExpandFullScreen,
                    )
                    FloatingHeaderIconButton(
                        icon = PiIcons.Remove,
                        contentDescription = tr("收起为悬浮球", "Collapse to edge bubble"),
                        onClick = onMinimize,
                    )
                }

                // Thin 2dp progress bar
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                        .background(palette.border.copy(alpha = 0.14f)),
                ) {
                    if (animatedProgress > 0.01f) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(animatedProgress)
                                .height(2.dp)
                                .background(palette.accent),
                        )
                    }
                }

                // Collapsible tab strip
                AnimatedVisibility(
                    visible = tabStripExpanded && uiState.sessions.isNotEmpty(),
                    enter = expandVertically(PiMotion.gentle()) + fadeIn(PiMotion.tweenQuick()),
                    exit = shrinkVertically(PiMotion.quick()) + fadeOut(PiMotion.tweenFast()),
                ) {
                    BrowserTabStrip(
                        tabs = uiState.sessions,
                        activeTabId = activeTab?.id,
                        onSelect = { id ->
                            HeadlessBrowserEngine.selectOverlaySession(id)
                            onTabStripExpandedChange(false)
                        },
                        onClose = { id -> HeadlessBrowserEngine.closeSessionFromUser(id) },
                        onNewTab = {
                            HeadlessBrowserEngine.startNewBlankTab()
                            onTabStripExpandedChange(false)
                        },
                    )
                }

                // Collapsible live AI timeline
                BrowserTimelinePanel(
                    visible = timelineExpanded,
                    entries = uiState.timeline,
                    onClose = { onTimelineExpandedChange(false) },
                )

                // Handoff / takeover / live AI status
                BrowserStatusStrip(
                    uiState = uiState,
                    pendingReq = pendingReq,
                    compact = true,
                )

                // Inline website permission banner
                uiState.pendingPermission?.let { perm ->
                    BrowserPermissionBanner(
                        prompt = perm,
                        onAllow = { HeadlessBrowserEngine.resolvePermissionPrompt(perm.id, grant = true) },
                        onDeny = { HeadlessBrowserEngine.resolvePermissionPrompt(perm.id, grant = false) },
                    )
                }

                // Error / SSL recovery strip
                if (activeTab != null && !activeTab.lastError.isNullOrBlank()) {
                    BrowserErrorRecoveryStrip(
                        tab = activeTab,
                        onRetry = { HeadlessBrowserEngine.retryPage(activeTab.id, allowSelfSignedSsl = false) },
                        onIgnoreSslOnce = { HeadlessBrowserEngine.retryPage(activeTab.id, allowSelfSignedSsl = true) },
                    )
                }

                // Live download banner
                uiState.latestDownload?.let { dl ->
                    BrowserDownloadBanner(
                        notice = dl,
                        compact = true,
                        onOpenManager = onOpenDownloads,
                    )
                }

                AnimatedVisibility(visible = clearedNotice || copiedNotice) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(palette.success.copy(alpha = 0.1f))
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = if (copiedNotice) tr("网址已复制", "URL copied")
                            else tr("已清除浏览数据", "Browsing data cleared"),
                            style = PiType.label.copy(fontSize = 11.sp),
                            color = palette.success,
                        )
                    }
                }

                // Viewport
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                ) {
                    if (activeTab != null) {
                        webViewSlot()
                    } else {
                        BrowserStartSurface(
                            searchEngine = uiState.searchEngine,
                            onOpenUrl = onSubmitUrl,
                            onFocusOmnibox = { urlFocusRequester.requestFocus() },
                            onPickSearchEngine = onOpenSearchEngine,
                        )
                    }
                }

                // Compact Bottom Toolbar + Resize Grip
                PiHairline()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(chromeBg)
                        .padding(start = 6.dp, end = 2.dp, top = 3.dp, bottom = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    FloatingFooterIconButton(
                        icon = PiIcons.ArrowBack,
                        contentDescription = tr("后退", "Back"),
                        enabled = activeTab?.canGoBack == true,
                        onClick = { activeTab?.let { HeadlessBrowserEngine.goBack(it.id) } },
                    )
                    FloatingFooterIconButton(
                        icon = PiIcons.ArrowForward,
                        contentDescription = tr("前进", "Forward"),
                        enabled = activeTab?.canGoForward == true,
                        onClick = { activeTab?.let { HeadlessBrowserEngine.goForward(it.id) } },
                    )
                    FloatingFooterIconButton(
                        icon = if (activeTab?.loading == true) PiIcons.Close else PiIcons.Refresh,
                        contentDescription = if (activeTab?.loading == true) tr("停止", "Stop") else tr("刷新", "Reload"),
                        enabled = activeTab != null,
                        onClick = { activeTab?.let { HeadlessBrowserEngine.reloadOrStop(it.id) } },
                    )

                    // Tab count pill
                    Box(
                        modifier = Modifier
                            .height(24.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .border(
                                width = 1.2.dp,
                                color = if (tabStripExpanded) palette.accent else palette.text.copy(alpha = 0.65f),
                                shape = RoundedCornerShape(6.dp),
                            )
                            .piClickable(
                                pressedScale = PiMotion.pressScaleSubtle,
                                haptic = PiHaptic.Tick,
                                onClick = {
                                    if (uiState.sessions.isEmpty()) urlFocusRequester.requestFocus()
                                    else onTabStripExpandedChange(!tabStripExpanded)
                                },
                            )
                            .padding(horizontal = 7.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = uiState.sessions.size.coerceAtLeast(1).toString(),
                            style = PiType.label.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                            color = if (tabStripExpanded) palette.accent else palette.text,
                        )
                    }

                    if (onAskPi != null && activeTab != null && activeTab.url.startsWith("http", true)) {
                        FloatingFooterIconButton(
                            icon = PiIcons.Sparkles,
                            contentDescription = tr("问问 Pi", "Ask Pi"),
                            enabled = true,
                            tint = palette.accent,
                            onClick = { onAskPi(activeTab.url, activeTab.title) },
                        )
                    }

                    Spacer(Modifier.weight(1f))

                    Box {
                        FloatingFooterIconButton(
                            icon = PiIcons.MoreHorizontal,
                            contentDescription = tr("更多选项", "More options"),
                            enabled = true,
                            onClick = { onMenuExpandedChange(true) },
                        )
                        BrowserOverflowMenu(
                            expanded = menuExpanded,
                            onDismiss = { onMenuExpandedChange(false) },
                            activeTab = activeTab,
                            recentDownloadCount = uiState.recentDownloadCount,
                            searchEngine = uiState.searchEngine,
                            onNewTab = {
                                onMenuExpandedChange(false)
                                HeadlessBrowserEngine.startNewBlankTab()
                            },
                            onFindInPage = {
                                onMenuExpandedChange(false)
                                onOpenFindFullScreen()
                            },
                            onAskPi = if (onAskPi != null && activeTab != null && activeTab.url.startsWith("http", true)) {
                                {
                                    onMenuExpandedChange(false)
                                    onAskPi(activeTab.url, activeTab.title)
                                }
                            } else {
                                null
                            },
                            onOpenDownloads = {
                                onMenuExpandedChange(false)
                                onOpenDownloads()
                            },
                            onOpenDevTools = {
                                onMenuExpandedChange(false)
                                onOpenDevTools()
                            },
                            onToggleMute = {
                                onMenuExpandedChange(false)
                                activeTab?.let { HeadlessBrowserEngine.toggleAudioMuted(it.id) }
                            },
                            onToggleDesktop = {
                                onMenuExpandedChange(false)
                                activeTab?.let { HeadlessBrowserEngine.toggleDesktopMode(context, it.id) }
                            },
                            onCopyUrl = {
                                onMenuExpandedChange(false)
                                activeTab?.url?.takeIf { it.isNotBlank() }?.let {
                                    copyBrowserTextToClipboard(context, "URL", it)
                                    onCopiedNotice()
                                }
                            },
                            onShareUrl = {
                                onMenuExpandedChange(false)
                                activeTab?.url?.takeIf { it.isNotBlank() }?.let {
                                    shareBrowserUrl(context, activeTab.title, it)
                                }
                            },
                            onPickSearchEngine = {
                                onMenuExpandedChange(false)
                                onOpenSearchEngine()
                            },
                            onOpenExternal = {
                                onMenuExpandedChange(false)
                                activeTab?.url?.let { openInExternalBrowser(context, it) }
                            },
                            onCloseTab = {
                                onMenuExpandedChange(false)
                                activeTab?.let { HeadlessBrowserEngine.closeSessionFromUser(it.id) }
                            },
                            onClearBrowsingData = {
                                onMenuExpandedChange(false)
                                HeadlessBrowserEngine.clearPersistentBrowsingData(context)
                                onClearedNotice()
                            },
                        )
                    }

                    // Bottom-right corner resize grip
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .pointerInput(Unit) {
                                detectDragGestures { change, dragAmount ->
                                    change.consume()
                                    val dw = dragAmount.x / density.density
                                    val dh = dragAmount.y / density.density
                                    onResize(
                                        (currentEffW + dw).coerceIn(currentMinW, currentMaxW),
                                        (currentEffH + dh).coerceIn(currentMinH, currentMaxH),
                                    )
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        val gripColor = palette.muted.copy(alpha = 0.55f)
                        Canvas(modifier = Modifier.size(12.dp)) {
                            drawLine(
                                color = gripColor,
                                start = Offset(size.width * 0.25f, size.height),
                                end = Offset(size.width, size.height * 0.25f),
                                strokeWidth = 1.5.dp.toPx(),
                                cap = StrokeCap.Round,
                            )
                            drawLine(
                                color = gripColor,
                                start = Offset(size.width * 0.62f, size.height),
                                end = Offset(size.width, size.height * 0.62f),
                                strokeWidth = 1.5.dp.toPx(),
                                cap = StrokeCap.Round,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Unified edge-docked magnetic monitor bubble shown whenever browser tabs are active and minimized
 * (or when AI requests human login/CAPTCHA assistance).
 * Snaps cleanly to the nearest left or right screen edge on release, displays real tab favicon +
 * pulsing AI activity ring + tab badge + 1-tap close badge, and pops straight back into Floating mode on tap.
 */
@Composable
internal fun BrowserMiniDockBubble(
    uiState: BrowserUiState,
    dockRight: Boolean,
    onDockRightChange: (Boolean) -> Unit,
    yFraction: Float,
    onYFractionChange: (Float) -> Unit,
    onExpand: () -> Unit,
    onCloseAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val active = uiState.activeTab
    val needsAssist = uiState.pendingUserRequest != null
    val isBusy = needsAssist || uiState.agentActionLabel != null || active?.loading == true

    val pulseTransition = rememberInfiniteTransition(label = "browser-minidock-pulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = if (isBusy) 0.35f else 0.9f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 820),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "browser-minidock-dot",
    )

    val faviconBitmap = remember(active?.id, active?.faviconVersion) {
        active?.id?.let { HeadlessBrowserEngine.faviconFor(it)?.asImageBitmap() }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val screenW = maxWidth.value
        val screenH = maxHeight.value
        val statusTop = with(density) { WindowInsets.statusBars.getTop(density).toDp().value }
        val navBottom = with(density) { WindowInsets.navigationBars.getBottom(density).toDp().value }

        val bubbleSize = 52f
        val containerPad = 5f
        val totalSize = bubbleSize + containerPad * 2f
        val edgeMargin = 8f
        val minY = statusTop + 64f
        val maxY = (screenH - navBottom - totalSize - 92f).coerceAtLeast(minY)
        val rightX = (screenW - totalSize - edgeMargin).coerceAtLeast(edgeMargin)

        var dragging by remember { mutableStateOf(false) }
        var dragX by remember { mutableFloatStateOf(if (dockRight) rightX else edgeMargin) }
        var dragY by remember { mutableFloatStateOf((screenH * yFraction).coerceIn(minY, maxY)) }

        val targetX = if (dragging) dragX else if (dockRight) rightX else edgeMargin
        val animX by animateFloatAsState(
            targetValue = targetX.coerceIn(edgeMargin, rightX),
            animationSpec = if (dragging) snap() else PiMotion.standard(),
            label = "minidock-x",
        )
        val clampedY = (if (dragging) dragY else (screenH * yFraction)).coerceIn(minY, maxY)
        val currentDockRight by rememberUpdatedState(dockRight)
        val currentYFraction by rememberUpdatedState(yFraction)
        val currentOnDockRightChange by rememberUpdatedState(onDockRightChange)
        val currentOnYFractionChange by rememberUpdatedState(onYFractionChange)
        val currentRightX by rememberUpdatedState(rightX)
        val currentScreenW by rememberUpdatedState(screenW)
        val currentScreenH by rememberUpdatedState(screenH)
        val currentMinY by rememberUpdatedState(minY)
        val currentMaxY by rememberUpdatedState(maxY)

        val ringColor = when {
            needsAssist -> palette.warning
            isBusy -> palette.accent
            active?.frozen == true -> palette.dim
            else -> palette.success
        }

        Box(
            modifier = Modifier
                .offset {
                    IntOffset(
                        x = with(density) { animX.dp.roundToPx() },
                        y = with(density) { clampedY.dp.roundToPx() },
                    )
                }
                .size(totalSize.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(bubbleSize.dp)
                    .pointerInput(Unit) {
                        detectDragGestures(
                            onDragStart = {
                                dragging = true
                                dragX = if (currentDockRight) currentRightX else edgeMargin
                                dragY = (currentScreenH * currentYFraction).coerceIn(currentMinY, currentMaxY)
                            },
                            onDragEnd = {
                                dragging = false
                                currentOnDockRightChange((dragX + totalSize / 2f) >= (currentScreenW / 2f))
                                if (currentScreenH > 0f) {
                                    currentOnYFractionChange((dragY / currentScreenH).coerceIn(0.08f, 0.88f))
                                }
                            },
                            onDragCancel = {
                                dragging = false
                            },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                dragX = (dragX + dragAmount.x / density.density).coerceIn(edgeMargin, currentRightX)
                                dragY = (dragY + dragAmount.y / density.density).coerceIn(currentMinY, currentMaxY)
                            },
                        )
                    }
                    .piFloatingCapsuleShadow(shape = CircleShape, isDark = isDark, intensity = 0.8f)
                    .piCeramicSurface(
                        shape = CircleShape,
                        borderColor = ringColor.copy(alpha = pulseAlpha * 0.85f),
                    )
                    .piClickable(
                        pressedScale = PiMotion.pressScaleStrong,
                        haptic = PiHaptic.Tick,
                        onClick = onExpand,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (faviconBitmap != null && !needsAssist) {
                    Image(
                        bitmap = faviconBitmap,
                        contentDescription = tr("展开内置浏览器", "Expand built-in browser"),
                        modifier = Modifier
                            .size(24.dp)
                            .clip(RoundedCornerShape(6.dp)),
                    )
                } else {
                    Icon(
                        imageVector = if (needsAssist) PiIcons.Touch else PiIcons.Language,
                        contentDescription = tr("展开内置浏览器", "Expand built-in browser"),
                        modifier = Modifier.size(22.dp),
                        tint = ringColor,
                    )
                }

                // Live status dot on opposite corner of close badge
                Box(
                    modifier = Modifier
                        .align(if (dockRight) Alignment.TopEnd else Alignment.TopStart)
                        .padding(6.dp)
                        .size(9.dp)
                        .alpha(pulseAlpha)
                        .clip(CircleShape)
                        .background(ringColor)
                        .border(1.5.dp, MaterialTheme.colorScheme.surface, CircleShape),
                )
            }

            // Tab count mini pill at outer bottom-end corner so CircleShape never clips it
            if (uiState.sessions.size > 1) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .clip(RoundedCornerShape(999.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                        .border(0.8.dp, palette.border.copy(alpha = 0.55f), RoundedCornerShape(999.dp))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = uiState.sessions.size.toString(),
                        style = PiType.label.copy(fontSize = 9.sp, fontWeight = FontWeight.Bold),
                        color = palette.text,
                    )
                }
            }

            // 1-tap Close-All mini badge on outer top corner (hidden when AI needs human input)
            if (!needsAssist) {
                Box(
                    modifier = Modifier
                        .align(if (dockRight) Alignment.TopStart else Alignment.TopEnd)
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                        .border(0.8.dp, palette.border.copy(alpha = 0.55f), CircleShape)
                        .piClickable(
                            pressedScale = PiMotion.pressScaleStrong,
                            haptic = PiHaptic.Tick,
                            onClick = onCloseAll,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = PiIcons.Close,
                        contentDescription = tr("关闭所有标签", "Close all tabs"),
                        modifier = Modifier.size(11.dp),
                        tint = palette.muted,
                    )
                }
            }
        }

        // Compact live action ticker aligned cleanly to the docked screen edge so it never clips off-screen
        val ticker = uiState.agentActionLabel ?: if (needsAssist) tr("需要协助 · 点此打开", "Needs you · Tap") else null
        if (!ticker.isNullOrBlank() && !dragging) {
            Box(
                modifier = Modifier
                    .align(if (dockRight) Alignment.TopEnd else Alignment.TopStart)
                    .padding(horizontal = edgeMargin.dp)
                    .offset {
                        IntOffset(
                            x = 0,
                            y = with(density) { (clampedY + totalSize + 4f).dp.roundToPx() },
                        )
                    }
                    .widthIn(max = 148.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f))
                    .border(0.5.dp, ringColor.copy(alpha = 0.45f), RoundedCornerShape(999.dp))
                    .piClickable(
                        pressedScale = PiMotion.pressScaleSubtle,
                        haptic = PiHaptic.Tick,
                        onClick = onExpand,
                    )
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Text(
                    text = ticker,
                    style = PiType.label.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium),
                    color = palette.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
