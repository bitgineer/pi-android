package app.pi.ui.browser

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pi.bridge.BrowserDownloadNotice
import app.pi.bridge.BrowserPermissionPrompt
import app.pi.bridge.BrowserSearchEngine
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
import app.pi.ui.components.piClickable
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Full-screen interactive built-in browser overlay.
 * Shares the exact live WebView slot via `movableContentOf` so switching Floating <-> FullScreen
 * preserves scroll position, form inputs, and video playback with zero reload.
 */
@Composable
internal fun FullScreenBrowserOverlay(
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
    findOpen: Boolean,
    findQuery: String,
    findActiveOrdinal: Int,
    findTotalMatches: Int,
    onFindQueryChange: (String) -> Unit,
    onFindNext: (Boolean) -> Unit,
    onCloseFind: () -> Unit,
    onOpenFind: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenDevTools: () -> Unit,
    onOpenSearchEngine: () -> Unit,
    onAskPi: ((url: String, title: String) -> Unit)?,
    clearedNotice: Boolean,
    onClearedNotice: () -> Unit,
    copiedNotice: Boolean,
    onCopiedNotice: () -> Unit,
    onSubmitUrl: (String) -> Unit,
    onShrinkToFloating: () -> Unit,
    onDockMini: () -> Unit,
    onMinimize: () -> Unit,
    webViewSlot: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val palette = PiTheme.palette
    val chromeBg = MaterialTheme.colorScheme.surface
    val pillBg = MaterialTheme.colorScheme.surfaceContainerHigh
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
        label = "browser-fullscreen-progress",
    )

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = chromeBg,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding(),
        ) {
            // Top bar: omnibox + Ask Pi + Floating dock + More menu
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(chromeBg)
                    .statusBarsPadding()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(40.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(pillBg)
                        .border(
                            width = if (urlFocused) 1.dp else 0.5.dp,
                            color = if (urlFocused) palette.accent.copy(alpha = 0.65f) else palette.border.copy(alpha = 0.3f),
                            shape = RoundedCornerShape(999.dp),
                        )
                        .padding(start = 12.dp, end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Icon(
                        imageVector = when {
                            hasError -> PiIcons.ShieldAlert
                            isHttps -> PiIcons.Verified
                            else -> PiIcons.Search
                        },
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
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
                            textStyle = PiType.body.copy(fontSize = 14.sp),
                            accentColor = palette.accent,
                            textColor = palette.text,
                            placeholderColor = palette.muted,
                        )
                    }
                    if (urlFocused && urlDraft.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .piClickable(
                                    pressedScale = PiMotion.pressScaleStrong,
                                    haptic = PiHaptic.Tick,
                                    onClick = { onUrlDraftChange("") },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = PiIcons.Close,
                                contentDescription = tr("清空网址", "Clear URL"),
                                modifier = Modifier.size(14.dp),
                                tint = palette.muted,
                            )
                        }
                    } else if (activeTab != null) {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .piClickable(
                                    pressedScale = PiMotion.pressScaleStrong,
                                    haptic = PiHaptic.Tick,
                                    onClick = { HeadlessBrowserEngine.reloadOrStop(activeTab.id) },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (activeTab.loading) PiIcons.Close else PiIcons.Refresh,
                                contentDescription = if (activeTab.loading) tr("停止加载", "Stop") else tr("刷新", "Reload"),
                                modifier = Modifier.size(15.dp),
                                tint = palette.muted,
                            )
                        }
                    }
                }

                // "问问 Pi" quick hand-off pill when viewing a real page
                if (onAskPi != null && activeTab != null && activeTab.url.startsWith("http", ignoreCase = true)) {
                    Row(
                        modifier = Modifier
                            .height(34.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(palette.accent.copy(alpha = 0.13f))
                            .border(0.5.dp, palette.accent.copy(alpha = 0.35f), RoundedCornerShape(999.dp))
                            .piClickable(
                                pressedScale = PiMotion.pressScaleSubtle,
                                haptic = PiHaptic.Tick,
                                onClick = { onAskPi(activeTab.url, activeTab.title) },
                            )
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = PiIcons.Sparkles,
                            contentDescription = null,
                            modifier = Modifier.size(13.dp),
                            tint = palette.accent,
                        )
                        Text(
                            text = tr("问问 Pi", "Ask Pi"),
                            style = PiType.label.copy(fontWeight = FontWeight.SemiBold, fontSize = 12.sp),
                            color = palette.accent,
                            maxLines = 1,
                        )
                    }
                }

                BrowserTopIconButton(
                    icon = PiIcons.Compress,
                    contentDescription = tr("转为悬浮窗", "Switch to floating window"),
                    onClick = onShrinkToFloating,
                )

                Box {
                    BrowserTopIconButton(
                        icon = PiIcons.MoreHorizontal,
                        contentDescription = tr("更多选项", "More options"),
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
                            onOpenFind()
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
                        onDockMini = {
                            onMenuExpandedChange(false)
                            onDockMini()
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
            }

            // Thin 2dp loading indicator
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

            // Find-in-Page bar
            BrowserFindInPageBar(
                visible = findOpen && activeTab != null,
                query = findQuery,
                activeOrdinal = findActiveOrdinal,
                totalMatches = findTotalMatches,
                onQueryChange = onFindQueryChange,
                onPrev = { onFindNext(false) },
                onNext = { onFindNext(true) },
                onClose = onCloseFind,
            )

            // Collapsible Tab Strip with real favicons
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

            // Collapsible Live AI Timeline
            BrowserTimelinePanel(
                visible = timelineExpanded,
                entries = uiState.timeline,
                onClose = { onTimelineExpandedChange(false) },
            )

            // Handoff / Takeover / AI working banner
            BrowserStatusStrip(
                uiState = uiState,
                pendingReq = pendingReq,
                compact = false,
            )

            // Inline website permission banner (Camera / Mic / Location)
            uiState.pendingPermission?.let { perm ->
                BrowserPermissionBanner(
                    prompt = perm,
                    onAllow = { HeadlessBrowserEngine.resolvePermissionPrompt(perm.id, grant = true) },
                    onDeny = { HeadlessBrowserEngine.resolvePermissionPrompt(perm.id, grant = false) },
                )
            }

            // Page load / SSL error recovery banner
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
                    compact = false,
                    onOpenManager = onOpenDownloads,
                )
            }

            // Subtle toast strip for Cleared / Copied URL
            AnimatedVisibility(visible = clearedNotice || copiedNotice) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(palette.success.copy(alpha = 0.1f))
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = if (copiedNotice) {
                            tr("网址已复制到剪贴板", "URL copied to clipboard")
                        } else {
                            tr("已清除 Cookie、缓存与浏览历史", "Cookies, cache, and history cleared")
                        },
                        style = PiType.label,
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

            // Bottom navigation dock
            PiHairline()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(chromeBg)
                    .navigationBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                BrowserDockSlot(
                    modifier = Modifier.weight(1f),
                    enabled = activeTab?.canGoBack == true,
                    onClick = { activeTab?.let { HeadlessBrowserEngine.goBack(it.id) } },
                ) {
                    Icon(
                        imageVector = PiIcons.ArrowBack,
                        contentDescription = tr("后退", "Back"),
                        modifier = Modifier.size(20.dp),
                        tint = if (activeTab?.canGoBack == true) palette.text else palette.dim.copy(alpha = 0.34f),
                    )
                }

                BrowserDockSlot(
                    modifier = Modifier.weight(1f),
                    enabled = activeTab?.canGoForward == true,
                    onClick = { activeTab?.let { HeadlessBrowserEngine.goForward(it.id) } },
                ) {
                    Icon(
                        imageVector = PiIcons.ArrowForward,
                        contentDescription = tr("前进", "Forward"),
                        modifier = Modifier.size(20.dp),
                        tint = if (activeTab?.canGoForward == true) palette.text else palette.dim.copy(alpha = 0.34f),
                    )
                }

                BrowserDockSlot(
                    modifier = Modifier.weight(1f),
                    enabled = true,
                    onClick = {
                        if (uiState.sessions.isEmpty()) {
                            urlFocusRequester.requestFocus()
                        } else {
                            onTabStripExpandedChange(!tabStripExpanded)
                        }
                    },
                ) {
                    Box(
                        modifier = Modifier
                            .size(23.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .border(
                                width = 1.4.dp,
                                color = if (tabStripExpanded) palette.accent else palette.text.copy(alpha = 0.78f),
                                shape = RoundedCornerShape(6.dp),
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = uiState.sessions.size.coerceAtLeast(1).toString(),
                            style = PiType.label.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                            color = if (tabStripExpanded) palette.accent else palette.text,
                        )
                    }
                }

                // Mute audio toggle
                BrowserDockSlot(
                    modifier = Modifier.weight(1f),
                    enabled = activeTab != null,
                    onClick = { activeTab?.let { HeadlessBrowserEngine.toggleAudioMuted(it.id) } },
                ) {
                    val muted = activeTab?.audioMuted == true
                    Icon(
                        imageVector = if (muted) PiIcons.VolumeOff else PiIcons.VolumeUp,
                        contentDescription = if (muted) tr("取消静音", "Unmute") else tr("静音", "Mute"),
                        modifier = Modifier.size(19.dp),
                        tint = when {
                            activeTab == null -> palette.dim.copy(alpha = 0.34f)
                            muted -> palette.warning
                            else -> palette.text.copy(alpha = 0.84f)
                        },
                    )
                }

                // Live timeline toggle
                BrowserDockSlot(
                    modifier = Modifier.weight(1f),
                    enabled = true,
                    onClick = { onTimelineExpandedChange(!timelineExpanded) },
                ) {
                    Icon(
                        imageVector = PiIcons.Timeline,
                        contentDescription = tr("AI 操作时间线", "AI Timeline"),
                        modifier = Modifier.size(19.dp),
                        tint = if (timelineExpanded) palette.accent else palette.text.copy(alpha = 0.84f),
                    )
                }

                BrowserDockSlot(
                    modifier = Modifier.weight(1f),
                    enabled = true,
                    onClick = onMinimize,
                ) {
                    Icon(
                        imageVector = PiIcons.ChevronDown,
                        contentDescription = tr("收起浏览器", "Minimize browser"),
                        modifier = Modifier.size(20.dp),
                        tint = palette.text.copy(alpha = 0.84f),
                    )
                }
            }
        }
    }
}

/**
 * Find-in-Page bar built with Compose 1.13 [BasicTextField] (`TextFieldState`).
 */
@Composable
internal fun BrowserFindInPageBar(
    visible: Boolean,
    query: String,
    activeOrdinal: Int,
    totalMatches: Int,
    onQueryChange: (String) -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
) {
    val palette = PiTheme.palette
    val focusRequester = remember { FocusRequester() }
    val fieldState = rememberTextFieldState(initialText = query)
    val latestOnQuery by rememberUpdatedState(onQueryChange)

    LaunchedEffect(visible) {
        if (visible) {
            runCatching { focusRequester.requestFocus() }
        }
    }
    LaunchedEffect(query) {
        if (fieldState.text.toString() != query) {
            fieldState.edit { replace(0, length, query) }
        }
    }
    LaunchedEffect(fieldState) {
        snapshotFlow { fieldState.text.toString() }.collect { current ->
            latestOnQuery(current)
        }
    }

    AnimatedVisibility(
        visible = visible,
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
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = PiIcons.Search,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                    tint = palette.muted,
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(PiShapes.controlInner)
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    BasicTextField(
                        state = fieldState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester),
                        lineLimits = TextFieldLineLimits.SingleLine,
                        textStyle = PiType.caption.copy(color = palette.text),
                        cursorBrush = SolidColor(palette.accent),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        onKeyboardAction = KeyboardActionHandler { onNext() },
                        decorator = TextFieldDecorator { inner ->
                            if (fieldState.text.isEmpty()) {
                                Text(
                                    text = tr("在当前网页中查找…", "Find in page…"),
                                    style = PiType.caption,
                                    color = palette.muted,
                                    maxLines = 1,
                                )
                            }
                            inner()
                        },
                    )
                }
                if (query.isNotEmpty()) {
                    val counter = if (totalMatches > 0) "${activeOrdinal + 1}/$totalMatches" else "0/0"
                    Text(
                        text = counter,
                        style = PiType.label.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                        color = if (totalMatches > 0) palette.text else palette.muted,
                    )
                }
                FloatingHeaderIconButton(
                    icon = PiIcons.ChevronUp,
                    contentDescription = tr("上一个匹配", "Previous match"),
                    onClick = onPrev,
                )
                FloatingHeaderIconButton(
                    icon = PiIcons.ChevronDown,
                    contentDescription = tr("下一个匹配", "Next match"),
                    onClick = onNext,
                )
                FloatingHeaderIconButton(
                    icon = PiIcons.Close,
                    contentDescription = tr("关闭查找", "Close find"),
                    onClick = onClose,
                )
            }
            PiHairline()
        }
    }
}

/**
 * Shared overflow menu for both Floating and Full-Screen overlays.
 */
@Composable
internal fun BrowserOverflowMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    activeTab: BrowserTabSummary?,
    recentDownloadCount: Int,
    searchEngine: BrowserSearchEngine,
    onNewTab: () -> Unit,
    onFindInPage: (() -> Unit)?,
    onAskPi: (() -> Unit)?,
    onOpenDownloads: () -> Unit,
    onOpenDevTools: (() -> Unit)?,
    onToggleMute: () -> Unit,
    onToggleDesktop: () -> Unit,
    onCopyUrl: () -> Unit,
    onShareUrl: () -> Unit,
    onPickSearchEngine: () -> Unit,
    onDockMini: (() -> Unit)?,
    onOpenExternal: () -> Unit,
    onCloseTab: () -> Unit,
    onClearBrowsingData: () -> Unit,
) {
    val palette = PiTheme.palette
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        DropdownMenuItem(
            text = { Text(tr("新建标签页", "New tab"), style = PiType.body) },
            leadingIcon = { Icon(PiIcons.Add, contentDescription = null, modifier = Modifier.size(18.dp)) },
            onClick = onNewTab,
        )
        if (onAskPi != null) {
            DropdownMenuItem(
                text = { Text(tr("问问 Pi（引用当前网页）", "Ask Pi about this page"), style = PiType.body) },
                leadingIcon = { Icon(PiIcons.Sparkles, contentDescription = null, modifier = Modifier.size(18.dp), tint = palette.accent) },
                onClick = onAskPi,
            )
        }
        if (activeTab != null && onFindInPage != null) {
            DropdownMenuItem(
                text = { Text(tr("页内查找", "Find in page"), style = PiType.body) },
                leadingIcon = { Icon(PiIcons.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onClick = onFindInPage,
            )
        }
        DropdownMenuItem(
            text = {
                Text(
                    text = if (recentDownloadCount > 0) {
                        tr("下载管理 ($recentDownloadCount)", "Downloads ($recentDownloadCount)")
                    } else {
                        tr("下载管理", "Downloads")
                    },
                    style = PiType.body,
                )
            },
            leadingIcon = { Icon(PiIcons.Download, contentDescription = null, modifier = Modifier.size(18.dp)) },
            onClick = onOpenDownloads,
        )
        if (activeTab != null && onOpenDevTools != null) {
            DropdownMenuItem(
                text = { Text(tr("开发者检查器", "DevTools Lite"), style = PiType.body) },
                leadingIcon = { Icon(PiIcons.Code, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onClick = onOpenDevTools,
            )
        }
        if (activeTab != null) {
            DropdownMenuItem(
                text = {
                    Text(
                        if (activeTab.audioMuted) tr("取消页面静音", "Unmute tab")
                        else tr("页面静音", "Mute tab"),
                        style = PiType.body,
                    )
                },
                leadingIcon = {
                    Icon(
                        if (activeTab.audioMuted) PiIcons.VolumeUp else PiIcons.VolumeOff,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                },
                onClick = onToggleMute,
            )
            DropdownMenuItem(
                text = {
                    Text(
                        if (activeTab.desktopMode) tr("切换为移动版网页", "Switch to mobile site")
                        else tr("切换为桌面版网页", "Switch to desktop site"),
                        style = PiType.body,
                    )
                },
                leadingIcon = {
                    Icon(
                        if (activeTab.desktopMode) PiIcons.Phone else PiIcons.Memory,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                },
                onClick = onToggleDesktop,
            )
        }
        if (activeTab?.url?.startsWith("http", ignoreCase = true) == true) {
            DropdownMenuItem(
                text = { Text(tr("复制当前网址", "Copy URL"), style = PiType.body) },
                leadingIcon = { Icon(PiIcons.Copy, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onClick = onCopyUrl,
            )
            DropdownMenuItem(
                text = { Text(tr("分享当前网页", "Share URL"), style = PiType.body) },
                leadingIcon = { Icon(PiIcons.Share, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onClick = onShareUrl,
            )
            DropdownMenuItem(
                text = { Text(tr("用系统浏览器打开", "Open in external browser"), style = PiType.body) },
                leadingIcon = { Icon(PiIcons.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onClick = onOpenExternal,
            )
        }
        DropdownMenuItem(
            text = {
                Text(
                    tr("搜索引擎：${searchEngine.labelZh}", "Search: ${searchEngine.labelEn}"),
                    style = PiType.body,
                )
            },
            leadingIcon = { Icon(PiIcons.Language, contentDescription = null, modifier = Modifier.size(18.dp)) },
            onClick = onPickSearchEngine,
        )
        if (onDockMini != null) {
            DropdownMenuItem(
                text = { Text(tr("贴边收起为悬浮球", "Dock to edge bubble"), style = PiType.body) },
                leadingIcon = { Icon(PiIcons.Compress, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onClick = onDockMini,
            )
        }
        if (activeTab != null) {
            DropdownMenuItem(
                text = { Text(tr("关闭当前标签", "Close current tab"), style = PiType.body) },
                leadingIcon = { Icon(PiIcons.Delete, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onClick = onCloseTab,
            )
        }
        DropdownMenuItem(
            text = { Text(tr("清除浏览数据", "Clear browsing data"), style = PiType.body, color = palette.error) },
            leadingIcon = { Icon(PiIcons.Cleaning, contentDescription = null, modifier = Modifier.size(18.dp), tint = palette.error) },
            onClick = onClearBrowsingData,
        )
    }
}

/**
 * Horizontal tab strip displaying real tab favicons, mute indicators, active styling, and quick close.
 */
@Composable
internal fun BrowserTabStrip(
    tabs: List<BrowserTabSummary>,
    activeTabId: String?,
    onSelect: (String) -> Unit,
    onClose: (String) -> Unit,
    onNewTab: () -> Unit,
) {
    val palette = PiTheme.palette
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 10.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (tab in tabs) {
                val isSelected = tab.id == activeTabId
                val label = remember(tab.title, tab.url) {
                    tab.title.takeIf { it.isNotBlank() && !it.equals("about:blank", ignoreCase = true) }
                        ?: extractBrowserDisplayHost(tab.url).ifEmpty { tr("新标签页", "New tab") }
                }
                val faviconBitmap = remember(tab.id, tab.faviconVersion) {
                    HeadlessBrowserEngine.faviconFor(tab.id)?.asImageBitmap()
                }
                Row(
                    modifier = Modifier
                        .widthIn(min = 96.dp, max = 186.dp)
                        .clip(PiShapes.control)
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.surfaceContainerLowest
                            else MaterialTheme.colorScheme.surfaceContainer,
                        )
                        .border(
                            width = if (isSelected) 1.dp else 0.5.dp,
                            color = if (isSelected) palette.accent.copy(alpha = 0.55f) else palette.border.copy(alpha = 0.35f),
                            shape = PiShapes.control,
                        )
                        .piClickable(
                            pressedScale = PiMotion.pressScaleSubtle,
                            haptic = PiHaptic.Tick,
                            onClick = { onSelect(tab.id) },
                        )
                        .padding(start = 9.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (faviconBitmap != null) {
                        Image(
                            bitmap = faviconBitmap,
                            contentDescription = null,
                            modifier = Modifier
                                .size(14.dp)
                                .clip(RoundedCornerShape(3.dp)),
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        tab.loading -> palette.accent
                                        tab.frozen -> palette.dim
                                        isSelected -> palette.success
                                        else -> palette.muted.copy(alpha = 0.5f)
                                    },
                                ),
                        )
                    }
                    Text(
                        text = label,
                        style = PiType.label.copy(
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = if (isSelected) palette.text else palette.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (tab.audioMuted) {
                        Icon(
                            imageVector = PiIcons.VolumeOff,
                            contentDescription = null,
                            modifier = Modifier.size(11.dp),
                            tint = palette.warning,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(20.dp)
                            .clip(CircleShape)
                            .piClickable(
                                pressedScale = PiMotion.pressScaleStrong,
                                haptic = PiHaptic.Tick,
                                onClick = { onClose(tab.id) },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = PiIcons.Close,
                            contentDescription = tr("关闭标签", "Close tab"),
                            modifier = Modifier.size(11.dp),
                            tint = palette.muted,
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainer)
                    .border(0.5.dp, palette.border.copy(alpha = 0.35f), CircleShape)
                    .piClickable(
                        pressedScale = PiMotion.pressScaleStrong,
                        haptic = PiHaptic.Tick,
                        onClick = onNewTab,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = PiIcons.Add,
                    contentDescription = tr("新建标签", "New tab"),
                    modifier = Modifier.size(15.dp),
                    tint = palette.text,
                )
            }
        }
        PiHairline()
    }
}

/**
 * Shared human-in-the-loop / takeover / live AI status strip.
 */
@Composable
internal fun BrowserStatusStrip(
    uiState: BrowserUiState,
    pendingReq: BrowserUserRequest?,
    compact: Boolean,
) {
    val palette = PiTheme.palette
    val hPad = if (compact) 10.dp else 14.dp
    val vPad = if (compact) 7.dp else 9.dp
    val showBanner = pendingReq != null || uiState.userTakeover || uiState.agentActionLabel != null

    AnimatedVisibility(
        visible = showBanner,
        enter = expandVertically(PiMotion.gentle()) + fadeIn(PiMotion.tweenQuick()),
        exit = shrinkVertically(PiMotion.quick()) + fadeOut(PiMotion.tweenFast()),
    ) {
        when {
            pendingReq != null -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(palette.warning.copy(alpha = 0.11f)),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = hPad, vertical = vPad),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = PiIcons.Touch,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = palette.warning,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = tr("需要你操作网页", "Your action is needed"),
                                style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                                color = palette.warning,
                            )
                            Text(
                                text = pendingReq.reason,
                                style = PiType.caption,
                                color = palette.text,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.82f))
                                .piClickable(
                                    pressedScale = PiMotion.pressScaleSubtle,
                                    haptic = PiHaptic.Tick,
                                    onClick = { HeadlessBrowserEngine.completeUserRequest(pendingReq.requestId, cancelled = true) },
                                )
                                .padding(horizontal = 9.dp, vertical = 5.dp),
                        ) {
                            Text(
                                text = tr("取消", "Cancel"),
                                style = PiType.label,
                                color = palette.muted,
                            )
                        }
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(palette.accent)
                                .piClickable(
                                    pressedScale = PiMotion.pressScaleSubtle,
                                    haptic = PiHaptic.Confirm,
                                    onClick = { HeadlessBrowserEngine.completeUserRequest(pendingReq.requestId, cancelled = false) },
                                )
                                .padding(horizontal = 11.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = PiIcons.Check,
                                contentDescription = null,
                                modifier = Modifier.size(13.dp),
                                tint = Color.White,
                            )
                            Text(
                                text = tr("完成", "Done"),
                                style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                                color = Color.White,
                            )
                        }
                    }
                    PiHairline()
                }
            }

            uiState.userTakeover -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(palette.accent.copy(alpha = 0.1f)),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = hPad, vertical = vPad),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = PiIcons.Touch,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                            tint = palette.accent,
                        )
                        Text(
                            text = tr("已暂停 AI · 正在人工接管", "AI paused · You have control"),
                            style = PiType.label.copy(fontWeight = FontWeight.Medium),
                            color = palette.text,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(palette.accent)
                                .piClickable(
                                    pressedScale = PiMotion.pressScaleSubtle,
                                    haptic = PiHaptic.Tick,
                                    onClick = { HeadlessBrowserEngine.setUserTakeover(false) },
                                )
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                        ) {
                            Text(
                                text = tr("交还 AI", "Hand back"),
                                style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                                color = Color.White,
                            )
                        }
                    }
                    PiHairline()
                }
            }

            uiState.agentActionLabel != null -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(palette.accent.copy(alpha = 0.08f)),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = hPad, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Icon(
                            imageVector = PiIcons.Sparkles,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = palette.accent,
                        )
                        Text(
                            text = uiState.agentActionLabel,
                            style = PiType.label,
                            color = palette.text,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(palette.accent.copy(alpha = 0.14f))
                                .piClickable(
                                    pressedScale = PiMotion.pressScaleSubtle,
                                    haptic = PiHaptic.Tick,
                                    onClick = { HeadlessBrowserEngine.setUserTakeover(true) },
                                )
                                .padding(horizontal = 9.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = tr("接管", "Take over"),
                                style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                                color = palette.accent,
                            )
                        }
                    }
                    PiHairline()
                }
            }
        }
    }
}

/**
 * Inline website permission request banner (Camera / Mic / Location).
 */
@Composable
internal fun BrowserPermissionBanner(
    prompt: BrowserPermissionPrompt,
    onAllow: () -> Unit,
    onDeny: () -> Unit,
) {
    val palette = PiTheme.palette
    val host = remember(prompt.origin) { extractBrowserDisplayHost(prompt.origin).ifEmpty { prompt.origin } }
    val capsLabel = remember(prompt.resources, prompt.isGeolocation) {
        if (prompt.isGeolocation) {
            tr("位置信息", "Location")
        } else {
            prompt.resources.joinToString(" / ") { res ->
                when {
                    res.contains("VIDEO", ignoreCase = true) -> tr("摄像头", "Camera")
                    res.contains("AUDIO", ignoreCase = true) -> tr("麦克风", "Microphone")
                    else -> res.substringAfterLast('.')
                }
            }.ifBlank { tr("设备权限", "Device access") }
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = if (prompt.isGeolocation) PiIcons.Locate else PiIcons.Camera,
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                tint = palette.accent,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = tr("$host 请求访问$capsLabel", "$host wants $capsLabel"),
                    style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                    color = palette.text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(palette.border.copy(alpha = 0.25f))
                    .piClickable(pressedScale = PiMotion.pressScaleSubtle, haptic = PiHaptic.Tick, onClick = onDeny)
                    .padding(horizontal = 9.dp, vertical = 5.dp),
            ) {
                Text(text = tr("拒绝", "Deny"), style = PiType.label, color = palette.muted)
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(palette.accent)
                    .piClickable(pressedScale = PiMotion.pressScaleSubtle, haptic = PiHaptic.Confirm, onClick = onAllow)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text(
                    text = tr("允许", "Allow"),
                    style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                )
            }
        }
        PiHairline()
    }
}

/**
 * Inline page load / SSL / renderer crash recovery banner.
 */
@Composable
internal fun BrowserErrorRecoveryStrip(
    tab: BrowserTabSummary,
    onRetry: () -> Unit,
    onIgnoreSslOnce: () -> Unit,
) {
    val palette = PiTheme.palette
    val err = tab.lastError.orEmpty()
    val isSsl = err.contains("SSL", ignoreCase = true) || err.contains("cert", ignoreCase = true)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.error.copy(alpha = 0.1f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = if (isSsl) PiIcons.ShieldAlert else PiIcons.Error,
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                tint = palette.error,
            )
            Text(
                text = err,
                style = PiType.label,
                color = palette.text,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (isSsl) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(palette.warning.copy(alpha = 0.18f))
                        .piClickable(pressedScale = PiMotion.pressScaleSubtle, haptic = PiHaptic.Tick, onClick = onIgnoreSslOnce)
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = tr("继续访问", "Proceed"),
                        style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                        color = palette.warning,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(palette.error.copy(alpha = 0.16f))
                    .piClickable(pressedScale = PiMotion.pressScaleSubtle, haptic = PiHaptic.Tick, onClick = onRetry)
                    .padding(horizontal = 9.dp, vertical = 4.dp),
            ) {
                Text(
                    text = tr("重试", "Retry"),
                    style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                    color = palette.error,
                )
            }
        }
        PiHairline()
    }
}

/**
 * Live download progress & completion banner with one-tap Open / Share / Save / Downloads Manager.
 */
@Composable
internal fun BrowserDownloadBanner(
    notice: BrowserDownloadNotice,
    compact: Boolean,
    onOpenManager: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val palette = PiTheme.palette
    val isDownloading = notice.status == "downloading"
    val isDone = notice.status == "completed"
    val isFailed = notice.status == "failed"
    val isCancelled = notice.status == "cancelled"
    val tone = when {
        isFailed -> palette.error
        isCancelled -> palette.warning
        isDone -> palette.success
        else -> palette.accent
    }
    val subline = when {
        isFailed -> notice.error ?: tr("下载失败", "Download failed")
        isCancelled -> tr("下载已取消", "Download cancelled")
        isDone -> buildString {
            append(formatBrowserByteSize(notice.bytes))
            if (notice.exportedToPublic) {
                append(tr(" · 已保存到下载", " · Saved"))
            }
        }
        else -> buildString {
            append(formatBrowserByteSize(notice.bytes))
            if (notice.progressPercent in 0..100) append(" (${notice.progressPercent}%)")
            if (notice.speedBytesPerSec > 0L) append(" · ${formatBrowserByteSize(notice.speedBytesPerSec)}/s")
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tone.copy(alpha = 0.09f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .piClickable(
                    pressedScale = 1f,
                    haptic = PiHaptic.Tick,
                    onClick = onOpenManager,
                )
                .padding(horizontal = if (compact) 10.dp else 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = when {
                    isFailed -> PiIcons.Error
                    isCancelled -> PiIcons.Close
                    isDone -> PiIcons.Check
                    else -> PiIcons.Download
                },
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                tint = tone,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = notice.filename,
                    style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                    color = palette.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subline,
                    style = PiType.label.copy(fontSize = 11.sp),
                    color = if (isFailed) palette.error else palette.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (isDownloading) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(palette.error.copy(alpha = 0.14f))
                        .piClickable(
                            pressedScale = PiMotion.pressScaleSubtle,
                            haptic = PiHaptic.Tick,
                            onClick = { HeadlessBrowserEngine.cancelDownload(notice.id) },
                        )
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(text = tr("取消", "Cancel"), style = PiType.label, color = palette.error)
                }
            } else if (isDone) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(palette.accent.copy(alpha = 0.14f))
                        .piClickable(
                            pressedScale = PiMotion.pressScaleSubtle,
                            haptic = PiHaptic.Tick,
                            onClick = { HeadlessBrowserEngine.openDownloadById(context, notice.id) },
                        )
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(text = tr("打开", "Open"), style = PiType.label.copy(fontWeight = FontWeight.SemiBold), color = palette.accent)
                }
                if (!notice.exportedToPublic && !compact) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(palette.success.copy(alpha = 0.14f))
                            .piClickable(
                                pressedScale = PiMotion.pressScaleSubtle,
                                haptic = PiHaptic.Tick,
                                onClick = {
                                    scope.launch(Dispatchers.IO) {
                                        HeadlessBrowserEngine.exportDownloadToPublic(context, notice.id)
                                    }
                                },
                            )
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(text = tr("存到下载", "Save"), style = PiType.label.copy(fontWeight = FontWeight.SemiBold), color = palette.success)
                    }
                }
            }
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .piClickable(
                        pressedScale = PiMotion.pressScaleStrong,
                        haptic = PiHaptic.Tick,
                        onClick = { HeadlessBrowserEngine.dismissDownloadNotice() },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = PiIcons.Close,
                    contentDescription = tr("关闭提示", "Dismiss"),
                    modifier = Modifier.size(12.dp),
                    tint = palette.muted,
                )
            }
        }
        PiHairline()
    }
}

/**
 * Clean blank-tab start surface with search bar, active search engine chip, and quick links.
 */
@Composable
internal fun BrowserStartSurface(
    searchEngine: BrowserSearchEngine,
    onOpenUrl: (String) -> Unit,
    onFocusOmnibox: () -> Unit,
    onPickSearchEngine: () -> Unit,
) {
    val palette = PiTheme.palette
    val quickLinks = remember {
        listOf(
            "GitHub" to "https://github.com",
            "Bing" to "https://www.bing.com",
            "Wikipedia" to "https://www.wikipedia.org",
            "MDN" to "https://developer.mozilla.org",
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(46.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(palette.accent.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = PiIcons.Language,
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = palette.accent,
            )
        }
        Spacer(Modifier.height(12.dp))
        Text(
            text = tr("Pi 内置浏览器", "Pi Built-in Browser"),
            style = PiType.title.copy(fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
            color = palette.text,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = tr(
                "共享 Cookie 与登录态，随时人工接管或让 AI 后台操作",
                "Shared cookies and sessions — browse freely or let AI work live",
            ),
            style = PiType.label,
            color = palette.muted,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(18.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 360.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .border(0.5.dp, palette.border.copy(alpha = 0.35f), RoundedCornerShape(999.dp))
                .piClickable(
                    pressedScale = PiMotion.pressScaleSubtle,
                    haptic = PiHaptic.Tick,
                    onClick = onFocusOmnibox,
                )
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = PiIcons.Search,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = palette.muted,
            )
            Text(
                text = tr("搜索或输入网址", "Search or enter URL"),
                style = PiType.caption,
                color = palette.muted,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(palette.accent.copy(alpha = 0.12f))
                    .piClickable(
                        pressedScale = PiMotion.pressScaleSubtle,
                        haptic = PiHaptic.Tick,
                        onClick = onPickSearchEngine,
                    )
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Text(
                    text = tr(searchEngine.labelZh, searchEngine.labelEn),
                    style = PiType.label.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.accent,
                )
            }
        }

        Spacer(Modifier.height(14.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for ((label, url) in quickLinks) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .border(0.5.dp, palette.border.copy(alpha = 0.3f), RoundedCornerShape(999.dp))
                        .piClickable(
                            pressedScale = PiMotion.pressScaleSubtle,
                            haptic = PiHaptic.Tick,
                            onClick = { onOpenUrl(url) },
                        )
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                ) {
                    Text(
                        text = label,
                        style = PiType.label.copy(fontWeight = FontWeight.Medium),
                        color = palette.text,
                    )
                }
            }
        }
    }
}

/**
 * Shared Chrome/Safari-grade Omnibox field backed by Compose 1.13 [TextFieldState]:
 *  - Shows clean hostname when unfocused, full URL when focused.
 *  - Automatically selects all text once on focus entry so typing replaces the URL in 1 tap.
 */
@Composable
internal fun BrowserOmniboxField(
    urlDraft: String,
    displayHost: String,
    urlFocused: Boolean,
    onUrlDraftChange: (String) -> Unit,
    onUrlFocusChange: (Boolean) -> Unit,
    onSubmitUrl: (String) -> Unit,
    focusRequester: FocusRequester,
    textStyle: androidx.compose.ui.text.TextStyle,
    accentColor: Color,
    textColor: Color,
    placeholderColor: Color,
) {
    val shownText = if (urlFocused) urlDraft else displayHost.ifEmpty { urlDraft }
    val fieldState = rememberTextFieldState(initialText = shownText)
    val latestFocused by rememberUpdatedState(urlFocused)
    val latestUrlDraft by rememberUpdatedState(urlDraft)
    val latestOnDraftChange by rememberUpdatedState(onUrlDraftChange)
    val latestOnSubmit by rememberUpdatedState(onSubmitUrl)
    var prevFocused by remember { mutableStateOf(false) }

    // Transition false -> true: load full URL and auto-select all once.
    LaunchedEffect(urlFocused) {
        if (urlFocused && !prevFocused) {
            fieldState.edit {
                replace(0, length, latestUrlDraft)
                if (length > 0) selection = TextRange(0, length)
            }
        } else if (!urlFocused && prevFocused) {
            val idleText = displayHost.ifEmpty { latestUrlDraft }
            if (fieldState.text.toString() != idleText) {
                fieldState.edit { replace(0, length, idleText) }
            }
        }
        prevFocused = urlFocused
    }

    // Sync external text updates (page navigation when unfocused, or Clear button when focused).
    LaunchedEffect(shownText) {
        val current = fieldState.text.toString()
        if (current != shownText) {
            if (!latestFocused || shownText.isEmpty()) {
                fieldState.edit {
                    replace(0, length, shownText)
                    selection = TextRange(length)
                }
            }
        }
    }

    LaunchedEffect(fieldState) {
        snapshotFlow { fieldState.text.toString() }.collect { current ->
            if (latestFocused && current != latestUrlDraft) {
                latestOnDraftChange(current)
            }
        }
    }

    BasicTextField(
        state = fieldState,
        modifier = Modifier
            .fillMaxWidth()
            .focusRequester(focusRequester)
            .onFocusChanged { onUrlFocusChange(it.isFocused) },
        lineLimits = TextFieldLineLimits.SingleLine,
        textStyle = textStyle.copy(
            color = textColor,
            fontWeight = if (urlFocused) FontWeight.Normal else FontWeight.Medium,
        ),
        cursorBrush = SolidColor(accentColor),
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Uri,
            imeAction = ImeAction.Go,
        ),
        onKeyboardAction = KeyboardActionHandler {
            latestOnSubmit(fieldState.text.toString())
        },
        decorator = TextFieldDecorator { inner ->
            if (fieldState.text.isEmpty()) {
                Text(
                    text = tr("搜索或输入网址", "Search or enter URL"),
                    style = textStyle,
                    color = placeholderColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            inner()
        },
    )
}

@Composable
internal fun FloatingHeaderIconButton(
    icon: ImageVector,
    contentDescription: String,
    tint: Color? = null,
    onClick: () -> Unit,
) {
    val palette = PiTheme.palette
    Box(
        modifier = Modifier
            .size(28.dp)
            .clip(CircleShape)
            .piClickable(
                pressedScale = PiMotion.pressScaleStrong,
                haptic = PiHaptic.Tick,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(15.dp),
            tint = tint ?: palette.text.copy(alpha = 0.82f),
        )
    }
}

@Composable
internal fun FloatingFooterIconButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    tint: Color? = null,
    onClick: () -> Unit,
) {
    val palette = PiTheme.palette
    Box(
        modifier = Modifier
            .size(30.dp)
            .clip(CircleShape)
            .then(
                if (enabled) {
                    Modifier.piClickable(
                        pressedScale = PiMotion.pressScaleStrong,
                        haptic = PiHaptic.Tick,
                        onClick = onClick,
                    )
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(16.dp),
            tint = when {
                !enabled -> palette.dim.copy(alpha = 0.34f)
                tint != null -> tint
                else -> palette.text.copy(alpha = 0.82f)
            },
        )
    }
}

@Composable
internal fun BrowserTopIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    val palette = PiTheme.palette
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .piClickable(
                pressedScale = PiMotion.pressScaleStrong,
                haptic = PiHaptic.Tick,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(19.dp),
            tint = palette.text.copy(alpha = 0.84f),
        )
    }
}

@Composable
internal fun BrowserDockSlot(
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = modifier
            .height(42.dp)
            .clip(PiShapes.control)
            .then(
                if (enabled) {
                    Modifier.piClickable(
                        pressedScale = PiMotion.pressScaleStrong,
                        haptic = PiHaptic.Tick,
                        onClick = onClick,
                    )
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

internal fun openInExternalBrowser(context: Context, url: String) {
    runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}

internal fun shareBrowserUrl(context: Context, title: String, url: String) {
    runCatching {
        val shareText = if (title.isNotBlank()) "$title\n$url" else url
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TEXT, shareText)
        }
        val chooser = Intent.createChooser(intent, null).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }
}

internal fun formatBrowserByteSize(bytes: Long): String {
    if (bytes < 1024L) return "${bytes.coerceAtLeast(0L)} B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(java.util.Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(java.util.Locale.US, "%.1f MB", mb)
    return String.format(java.util.Locale.US, "%.2f GB", mb / 1024.0)
}
