package app.pi.ui.browser

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pi.bridge.BrowserDisplayMode
import app.pi.bridge.BrowserTabSummary
import app.pi.bridge.BrowserUiState
import app.pi.bridge.BrowserUserRequest
import app.pi.bridge.DeviceCapabilityStore
import app.pi.bridge.HeadlessBrowserEngine
import app.pi.bridge.extractBrowserDisplayHost
import app.pi.i18n.tr
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiType
import app.pi.ui.components.piCeramicSurface
import app.pi.ui.components.piClickable
import app.pi.ui.components.piFloatingCapsuleShadow
import app.pi.ui.components.piInteractiveSurface
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme

/**
 * Decoupled root-level host for Pi's built-in dual-mode browser:
 *  - Tracks whether the Chat screen is in the foreground so AI-initiated auto-opens never
 *    interrupt Settings, Workbench, Terminal, or Sessions.
 *  - Shows a minimal floating ceramic pill on Chat when background tabs are alive (or anywhere
 *    only when AI is actively waiting for user login/CAPTCHA assistance).
 *  - Renders the full interactive browser overlay when expanded.
 */
@Composable
fun AgentBrowserHost(
    isChatForeground: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val uiState by HeadlessBrowserEngine.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        val mode = runCatching { DeviceCapabilityStore.get(context).getBrowserDisplayMode() }
            .getOrDefault(BrowserDisplayMode.Auto)
        HeadlessBrowserEngine.syncDisplayMode(mode)
    }

    LaunchedEffect(isChatForeground) {
        HeadlessBrowserEngine.setChatForeground(isChatForeground)
    }

    val showFloatingPill = !uiState.overlayVisible && (
        uiState.pendingUserRequest != null || (isChatForeground && uiState.hasActiveSessions)
        )

    Box(modifier = modifier.fillMaxSize()) {
        // Compact floating pill below top bar when minimized on Chat (or when assistance is waiting).
        AnimatedVisibility(
            visible = showFloatingPill,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 56.dp, start = 16.dp, end = 16.dp),
            enter = slideInVertically(PiMotion.gentle()) { -it / 2 } + fadeIn(PiMotion.tweenQuick()),
            exit = slideOutVertically(PiMotion.quick()) { -it / 2 } + fadeOut(PiMotion.tweenFast()),
            label = "browser-floating-pill",
        ) {
            BrowserFloatingPill(
                uiState = uiState,
                onExpand = { HeadlessBrowserEngine.openOverlay() },
                onCloseAll = { HeadlessBrowserEngine.closeAllSessions() },
            )
        }

        // Full interactive headed browser overlay.
        AnimatedVisibility(
            visible = uiState.overlayVisible,
            modifier = Modifier.fillMaxSize(),
            enter = slideInVertically(PiMotion.gentle()) { (it * 0.12f).toInt() } + fadeIn(PiMotion.tweenQuick()),
            exit = slideOutVertically(PiMotion.quick()) { (it * 0.12f).toInt() } + fadeOut(PiMotion.tweenFast()),
            label = "browser-headed-overlay",
        ) {
            HeadedBrowserOverlay(uiState = uiState)
        }
    }
}

@Composable
private fun BrowserFloatingPill(
    uiState: BrowserUiState,
    onExpand: () -> Unit,
    onCloseAll: () -> Unit,
) {
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val active = uiState.activeTab
    val needsAssist = uiState.pendingUserRequest != null
    val host = remember(active?.url, active?.title) {
        extractBrowserDisplayHost(active?.url).ifEmpty {
            active?.title?.take(22).orEmpty()
        }
    }
    val isBusy = needsAssist || uiState.agentActionLabel != null || active?.loading == true
    val pulseTransition = rememberInfiniteTransition(label = "browser-pill-pulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = if (isBusy) 0.38f else 1f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 760),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "browser-pill-dot",
    )
    val dotColor = when {
        needsAssist -> palette.warning
        isBusy -> palette.accent
        active?.frozen == true -> palette.dim
        else -> palette.success
    }
    val label = when {
        needsAssist -> tr("需要你在浏览器协助 · 点此打开", "Browser needs your input · Tap to open")
        uiState.agentActionLabel != null -> uiState.agentActionLabel
        host.isNotEmpty() -> host
        else -> tr("内置浏览器", "Built-in Browser")
    }
    val shape = RoundedCornerShape(999.dp)

    Box(
        modifier = Modifier
            .piFloatingCapsuleShadow(shape = shape, isDark = isDark, intensity = 0.72f)
            .piCeramicSurface(
                shape = shape,
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                borderWidth = 0.85.dp,
                surfaceAlpha = if (isDark) 0.96f else 0.985f,
            ),
    ) {
        Row(
            modifier = Modifier.height(34.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .piClickable(
                        pressedScale = PiMotion.pressScaleSubtle,
                        haptic = PiHaptic.Tick,
                        onClick = onExpand,
                    )
                    .padding(start = 12.dp, end = if (needsAssist) 12.dp else 9.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.5.dp)
                        .alpha(if (isBusy) pulseAlpha else 1f)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Text(
                    text = label,
                    modifier = Modifier.widthIn(max = if (needsAssist) 232.dp else 172.dp),
                    style = PiType.label.copy(fontWeight = FontWeight.Medium),
                    color = if (needsAssist) palette.warning else palette.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!needsAssist && uiState.sessions.size > 1) {
                    Text(
                        text = "${uiState.sessions.size}",
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(palette.accent.copy(alpha = if (isDark) 0.22f else 0.12f))
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                        style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                        color = palette.accent,
                        maxLines = 1,
                    )
                }
            }
            if (!needsAssist) {
                Box(
                    modifier = Modifier
                        .width(PiSpacing.hairlineThin)
                        .height(14.dp)
                        .background(palette.borderMuted.copy(alpha = 0.55f)),
                )
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .piClickable(
                            pressedScale = PiMotion.pressScaleStrong,
                            haptic = PiHaptic.Tick,
                            onClick = onCloseAll,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = PiIcons.Close,
                        contentDescription = tr("关闭内置浏览器", "Close built-in browser"),
                        modifier = Modifier.size(13.5.dp),
                        tint = palette.muted,
                    )
                }
            }
        }
    }
}

@Composable
private fun HeadedBrowserOverlay(uiState: BrowserUiState) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val urlFocusRequester = remember { FocusRequester() }

    val activeTab = uiState.activeTab
    val pendingReq = uiState.pendingUserRequest
    var urlDraft by remember(activeTab?.id, activeTab?.url) {
        mutableStateOf(activeTab?.url.orEmpty())
    }
    var urlFocused by remember { mutableStateOf(false) }
    var menuExpanded by remember { mutableStateOf(false) }
    var tabStripExpanded by remember { mutableStateOf(false) }
    var clearedNotice by remember { mutableStateOf(false) }

    LaunchedEffect(activeTab?.url, urlFocused) {
        if (!urlFocused) {
            urlDraft = activeTab?.url.orEmpty()
        }
    }

    LaunchedEffect(uiState.sessions.size) {
        if (uiState.sessions.isEmpty()) tabStripExpanded = false
    }

    LaunchedEffect(clearedNotice) {
        if (clearedNotice) {
            kotlinx.coroutines.delay(1_800L)
            clearedNotice = false
        }
    }

    val minimizeOverlay = {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        HeadlessBrowserEngine.hideOverlay()
    }

    BackHandler(enabled = uiState.overlayVisible) {
        when {
            urlFocused -> {
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
            }
            activeTab?.canGoBack == true -> HeadlessBrowserEngine.goBack(activeTab.id)
            uiState.blankTabActive && uiState.hasActiveSessions -> HeadlessBrowserEngine.openOverlay()
            else -> minimizeOverlay()
        }
    }

    val submitUrl = { raw: String ->
        val trimmed = raw.trim()
        if (trimmed.isNotEmpty()) {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
            HeadlessBrowserEngine.navigateFromUser(context, trimmed, activeTab?.id)
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // -------------------------------------------------- Top Omnibox ----
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val isHttps = activeTab?.url?.startsWith("https://", ignoreCase = true) == true
                        val displayHost = remember(activeTab?.url) { extractBrowserDisplayHost(activeTab?.url) }
                        val barShape = RoundedCornerShape(21.dp)
                        val barBorderColor = if (urlFocused) {
                            palette.accent.copy(alpha = 0.72f)
                        } else {
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.42f else 0.65f)
                        }

                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp)
                                .clip(barShape)
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                .border(
                                    width = if (urlFocused) 1.dp else PiSpacing.hairlineThin,
                                    color = barBorderColor,
                                    shape = barShape,
                                )
                                .padding(start = 13.dp, end = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = if (isHttps) PiIcons.Verified else PiIcons.Search,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                                tint = if (isHttps) palette.success else palette.dim,
                            )
                            Box(
                                modifier = Modifier.weight(1f),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                BasicTextField(
                                    value = if (urlFocused) urlDraft else displayHost.ifEmpty { urlDraft },
                                    onValueChange = { urlDraft = it },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .focusRequester(urlFocusRequester)
                                        .onFocusChanged { state ->
                                            val nowFocused = state.isFocused
                                            if (nowFocused && !urlFocused) {
                                                urlDraft = activeTab?.url.orEmpty()
                                            }
                                            urlFocused = nowFocused
                                        },
                                    singleLine = true,
                                    textStyle = PiType.body.copy(
                                        color = palette.text,
                                        fontWeight = if (urlFocused) FontWeight.Normal else FontWeight.Medium,
                                    ),
                                    cursorBrush = SolidColor(palette.accent),
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Uri,
                                        imeAction = ImeAction.Go,
                                    ),
                                    keyboardActions = KeyboardActions(
                                        onGo = { submitUrl(urlDraft) },
                                        onDone = { submitUrl(urlDraft) },
                                    ),
                                    decorationBox = { inner ->
                                        if ((if (urlFocused) urlDraft else displayHost.ifEmpty { urlDraft }).isEmpty()) {
                                            Text(
                                                text = tr("搜索或输入网址", "Search or enter URL"),
                                                style = PiType.body,
                                                color = palette.dim,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        inner()
                                    },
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
                                            onClick = { urlDraft = "" },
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

                        // Overflow actions menu.
                        Box {
                            BrowserTopIconButton(
                                icon = PiIcons.MoreHorizontal,
                                contentDescription = tr("更多选项", "More options"),
                                onClick = { menuExpanded = true },
                            )
                            DropdownMenu(
                                expanded = menuExpanded,
                                onDismissRequest = { menuExpanded = false },
                            ) {
                                if (uiState.sessions.size < 3) {
                                    DropdownMenuItem(
                                        text = { Text(tr("新建标签页", "New tab"), style = PiType.body) },
                                        leadingIcon = {
                                            Icon(PiIcons.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                        },
                                        onClick = {
                                            menuExpanded = false
                                            HeadlessBrowserEngine.startNewBlankTab()
                                        },
                                    )
                                }
                                if (activeTab != null) {
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                if (activeTab.desktopMode) {
                                                    tr("切换为移动版视图", "Switch to mobile site")
                                                } else {
                                                    tr("切换为桌面版视图", "Switch to desktop site")
                                                },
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
                                        onClick = {
                                            menuExpanded = false
                                            HeadlessBrowserEngine.toggleDesktopMode(context, activeTab.id)
                                        },
                                    )
                                    if (activeTab.url.startsWith("http://", true) || activeTab.url.startsWith("https://", true)) {
                                        DropdownMenuItem(
                                            text = { Text(tr("用系统浏览器打开", "Open in external browser"), style = PiType.body) },
                                            leadingIcon = {
                                                Icon(PiIcons.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                                            },
                                            onClick = {
                                                menuExpanded = false
                                                runCatching {
                                                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(activeTab.url)).apply {
                                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                    }
                                                    context.startActivity(intent)
                                                }
                                            },
                                        )
                                    }
                                    DropdownMenuItem(
                                        text = { Text(tr("关闭当前标签页", "Close current tab"), style = PiType.body) },
                                        leadingIcon = {
                                            Icon(PiIcons.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                                        },
                                        onClick = {
                                            menuExpanded = false
                                            HeadlessBrowserEngine.closeSessionFromUser(activeTab.id)
                                        },
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text(tr("清除登录态与站点数据", "Clear cookies & site data"), style = PiType.body) },
                                    leadingIcon = {
                                        Icon(PiIcons.Cleaning, contentDescription = null, modifier = Modifier.size(18.dp))
                                    },
                                    onClick = {
                                        menuExpanded = false
                                        HeadlessBrowserEngine.clearPersistentBrowsingData(context)
                                        clearedNotice = true
                                    },
                                )
                            }
                        }
                    }

                    // Collapsible tab strip when >1 tab, blank tab active, or toggled via tab counter.
                    AnimatedVisibility(
                        visible = tabStripExpanded || uiState.sessions.size > 1 || uiState.blankTabActive,
                        enter = expandVertically(PiMotion.quick()) + fadeIn(PiMotion.tweenFast()),
                        exit = shrinkVertically(PiMotion.quick()) + fadeOut(PiMotion.tweenFast()),
                    ) {
                        BrowserTabStrip(
                            tabs = uiState.sessions,
                            activeTabId = activeTab?.id,
                            blankTabActive = uiState.blankTabActive,
                            onSelect = {
                                HeadlessBrowserEngine.selectOverlaySession(it)
                            },
                            onClose = { HeadlessBrowserEngine.closeSessionFromUser(it) },
                            onNewTab = {
                                HeadlessBrowserEngine.startNewBlankTab()
                                runCatching { urlFocusRequester.requestFocus() }
                            },
                        )
                    }

                    // Thin progress bar / hairline divider.
                    val animatedProgress by animateFloatAsState(
                        targetValue = if (activeTab?.loading == true) (activeTab.progress / 100f).coerceIn(0.08f, 1f) else 0f,
                        animationSpec = tween(durationMillis = 180),
                        label = "browser-load-progress",
                    )
                    Box(modifier = Modifier.fillMaxWidth().height(2.dp)) {
                        if (animatedProgress > 0.01f) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(animatedProgress)
                                    .height(2.dp)
                                    .background(palette.accent),
                            )
                        } else {
                            HorizontalDivider(
                                thickness = PiSpacing.hairlineThin,
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                            )
                        }
                    }
                }
            }

            // ---------------------------------------- Contextual Status Bar ----
            AnimatedVisibility(
                visible = pendingReq != null || uiState.agentActionLabel != null || uiState.userTakeover || clearedNotice,
                enter = expandVertically(PiMotion.gentle()) + fadeIn(PiMotion.tweenQuick()),
                exit = shrinkVertically(PiMotion.quick()) + fadeOut(PiMotion.tweenFast()),
            ) {
                BrowserStatusStrip(
                    pendingReq = pendingReq,
                    agentActionLabel = uiState.agentActionLabel,
                    userTakeover = uiState.userTakeover,
                    clearedNotice = clearedNotice,
                    onToggleTakeover = { HeadlessBrowserEngine.setUserTakeover(it) },
                )
            }

            // -------------------------------------------- WebView / Home ----
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.background),
            ) {
                if (activeTab != null) {
                    LaunchedEffect(activeTab.id, pendingReq?.requestId) {
                        focusManager.clearFocus(force = true)
                    }
                    key(activeTab.id) {
                        val container = remember(activeTab.id) {
                            FrameLayout(context).apply {
                                isFocusable = true
                                isFocusableInTouchMode = false
                                descendantFocusability = android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS
                            }
                        }
                        DisposableEffect(activeTab.id, activity) {
                            if (activity != null) {
                                HeadlessBrowserEngine.attachSessionToHeadedHost(
                                    sessionId = activeTab.id,
                                    host = container,
                                    activity = activity,
                                    onUserTouch = {
                                        if (urlFocused) {
                                            focusManager.clearFocus(force = true)
                                        } else {
                                            focusManager.clearFocus(force = false)
                                        }
                                    },
                                )
                            }
                            onDispose {
                                HeadlessBrowserEngine.detachSessionFromHeadedHost(activeTab.id, container)
                            }
                        }
                        AndroidView(
                            factory = { container },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                } else {
                    BrowserStartSurface(
                        onQuickNavigate = { url -> submitUrl(url) },
                        onFocusUrl = { runCatching { urlFocusRequester.requestFocus() } },
                    )
                }
            }

            // ------------------------------------------ Symmetric Bottom Bar ----
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .imePadding(),
                ) {
                    HorizontalDivider(
                        thickness = PiSpacing.hairlineThin,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                    )
                    if (pendingReq != null) {
                        // Equal-width symmetric confirmation bar for human-in-the-loop assistance.
                        val keepWatching = uiState.displayMode == BrowserDisplayMode.AlwaysShow
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(42.dp)
                                    .piInteractiveSurface(
                                        depth = PiDepth.Flat,
                                        shape = RoundedCornerShape(13.dp),
                                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                        role = Role.Button,
                                        pressedScale = PiMotion.pressScale,
                                        haptic = PiHaptic.Tick,
                                        onClick = { HeadlessBrowserEngine.completeUserRequest(pendingReq.requestId, cancelled = true) },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = tr("取消", "Cancel"),
                                    style = PiType.rowTitle.copy(fontWeight = FontWeight.Medium),
                                    color = palette.muted,
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(42.dp)
                                    .piInteractiveSurface(
                                        depth = PiDepth.Card,
                                        shape = RoundedCornerShape(13.dp),
                                        containerColor = palette.accent,
                                        borderColor = Color.Transparent,
                                        role = Role.Button,
                                        pressedScale = PiMotion.pressScale,
                                        haptic = PiHaptic.Click,
                                        onClick = { HeadlessBrowserEngine.completeUserRequest(pendingReq.requestId, cancelled = false) },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = PiIcons.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = Color.White,
                                    )
                                    Text(
                                        text = if (keepWatching) {
                                            tr("已完成", "Done")
                                        } else {
                                            tr("完成并返回", "Done")
                                        },
                                        style = PiType.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                                        color = Color.White,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    } else {
                        // Balanced 5-slot mobile browser bar: Back | Forward | Desktop/Mobile | Tabs | 回会话
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp)
                                .padding(horizontal = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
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
                                    tint = if (activeTab?.canGoBack == true) palette.text.copy(alpha = 0.86f) else palette.dim.copy(alpha = 0.36f),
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
                                    tint = if (activeTab?.canGoForward == true) palette.text.copy(alpha = 0.86f) else palette.dim.copy(alpha = 0.36f),
                                )
                            }

                            // Instant Desktop <-> Mobile view toggle right at thumb reach.
                            val isDesktop = activeTab?.desktopMode == true
                            BrowserDockSlot(
                                modifier = Modifier.weight(1f),
                                enabled = activeTab != null,
                                onClick = { activeTab?.let { HeadlessBrowserEngine.toggleDesktopMode(context, it.id) } },
                            ) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(
                                            if (isDesktop) palette.accent.copy(alpha = if (isDark) 0.22f else 0.12f)
                                            else Color.Transparent,
                                        )
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = if (isDesktop) tr("桌面", "PC") else tr("移动", "Mob"),
                                        style = PiType.label.copy(fontWeight = if (isDesktop) FontWeight.SemiBold else FontWeight.Medium),
                                        color = when {
                                            activeTab == null -> palette.dim.copy(alpha = 0.36f)
                                            isDesktop -> palette.accent
                                            else -> palette.text.copy(alpha = 0.78f)
                                        },
                                        maxLines = 1,
                                    )
                                }
                            }

                            // Classic mobile browser tab counter badge.
                            val tabCount = uiState.sessions.size
                            BrowserDockSlot(
                                modifier = Modifier.weight(1f),
                                enabled = true,
                                onClick = {
                                    if (tabCount == 0) {
                                        runCatching { urlFocusRequester.requestFocus() }
                                    } else {
                                        tabStripExpanded = !tabStripExpanded
                                    }
                                },
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(22.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .border(
                                            width = 1.5.dp,
                                            color = if (tabStripExpanded) palette.accent else palette.text.copy(alpha = 0.72f),
                                            shape = RoundedCornerShape(6.dp),
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = if (tabCount > 0) "$tabCount" else "+",
                                        style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                                        color = if (tabStripExpanded) palette.accent else palette.text.copy(alpha = 0.84f),
                                        maxLines = 1,
                                    )
                                }
                            }

                            // Clean, unambiguous minimize back to chat.
                            BrowserDockSlot(
                                modifier = Modifier.weight(1.25f),
                                enabled = true,
                                onClick = minimizeOverlay,
                            ) {
                                Row(
                                    modifier = Modifier
                                        .height(34.dp)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                        .border(
                                            width = PiSpacing.hairlineThin,
                                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.45f else 0.7f),
                                            shape = RoundedCornerShape(999.dp),
                                        )
                                        .padding(horizontal = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        imageVector = PiIcons.ChevronDown,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp),
                                        tint = palette.text.copy(alpha = 0.82f),
                                    )
                                    Text(
                                        text = tr("回会话", "Chat"),
                                        style = PiType.label.copy(fontWeight = FontWeight.Medium),
                                        color = palette.text,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BrowserTabStrip(
    tabs: List<BrowserTabSummary>,
    activeTabId: String?,
    blankTabActive: Boolean,
    onSelect: (String) -> Unit,
    onClose: (String) -> Unit,
    onNewTab: () -> Unit,
) {
    val palette = PiTheme.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(start = 12.dp, end = 12.dp, bottom = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (tab in tabs) {
            val selected = !blankTabActive && tab.id == activeTabId
            val host = extractBrowserDisplayHost(tab.url)
            val label = tab.title.takeIf { it.isNotBlank() }?.take(18) ?: host.ifEmpty { tr("新标签页", "New Tab") }
            val shape = RoundedCornerShape(10.dp)
            Row(
                modifier = Modifier
                    .height(30.dp)
                    .clip(shape)
                    .background(
                        if (selected) MaterialTheme.colorScheme.surfaceContainerHighest
                        else MaterialTheme.colorScheme.surfaceContainer,
                    )
                    .border(
                        width = PiSpacing.hairlineThin,
                        color = if (selected) palette.accent.copy(alpha = 0.55f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                        shape = shape,
                    )
                    .piClickable(
                        pressedScale = PiMotion.pressScaleSubtle,
                        haptic = PiHaptic.Tick,
                        onClick = { onSelect(tab.id) },
                    )
                    .padding(start = 10.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = label,
                    modifier = Modifier.widthIn(max = 128.dp),
                    style = PiType.label.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
                    color = if (selected) palette.text else palette.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    modifier = Modifier
                        .size(22.dp)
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
                        contentDescription = tr("关闭标签页", "Close tab"),
                        modifier = Modifier.size(12.dp),
                        tint = palette.dim,
                    )
                }
            }
        }
        if (tabs.size < 3) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        if (blankTabActive) palette.accent.copy(alpha = 0.14f)
                        else MaterialTheme.colorScheme.surfaceContainer,
                    )
                    .piClickable(
                        pressedScale = PiMotion.pressScaleStrong,
                        haptic = PiHaptic.Tick,
                        onClick = onNewTab,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = PiIcons.Add,
                    contentDescription = tr("新建标签页", "New tab"),
                    modifier = Modifier.size(15.dp),
                    tint = if (blankTabActive) palette.accent else palette.muted,
                )
            }
        }
    }
}

@Composable
private fun BrowserStatusStrip(
    pendingReq: BrowserUserRequest?,
    agentActionLabel: String?,
    userTakeover: Boolean,
    clearedNotice: Boolean,
    onToggleTakeover: (Boolean) -> Unit,
) {
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    when {
        pendingReq != null -> {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.accent.copy(alpha = if (isDark) 0.15f else 0.08f))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Icon(
                    imageVector = PiIcons.Sparkles,
                    contentDescription = null,
                    modifier = Modifier.padding(top = 1.dp).size(15.dp),
                    tint = palette.accent,
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = tr("需要你协助完成操作", "Your input is needed"),
                        style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                        color = palette.accent,
                    )
                    Text(
                        text = pendingReq.reason,
                        style = PiType.caption,
                        color = palette.text,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        clearedNotice -> {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.success.copy(alpha = if (isDark) 0.16f else 0.10f))
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Icon(
                    imageVector = PiIcons.Check,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = palette.success,
                )
                Text(
                    text = tr("已清除登录态与站点数据", "Cleared cookies & site data"),
                    style = PiType.caption,
                    color = palette.success,
                )
            }
        }
        agentActionLabel != null -> {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.accent.copy(alpha = if (isDark) 0.14f else 0.07f))
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(palette.accent),
                )
                Text(
                    text = agentActionLabel,
                    modifier = Modifier.weight(1f),
                    style = PiType.caption.copy(fontWeight = FontWeight.Medium),
                    color = palette.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(palette.accent.copy(alpha = if (isDark) 0.22f else 0.12f))
                        .piClickable(
                            pressedScale = PiMotion.pressScale,
                            haptic = PiHaptic.Tick,
                            onClick = { onToggleTakeover(true) },
                        )
                        .padding(horizontal = 9.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = tr("暂停 AI", "Pause AI"),
                        style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                        color = palette.accent,
                    )
                }
            }
        }
        userTakeover -> {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.warning.copy(alpha = if (isDark) 0.16f else 0.09f))
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = PiIcons.Pause,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = palette.warning,
                )
                Text(
                    text = tr("已暂停 AI，你可自由操作页面", "AI paused · browse freely"),
                    modifier = Modifier.weight(1f),
                    style = PiType.caption,
                    color = palette.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(palette.warning.copy(alpha = if (isDark) 0.22f else 0.14f))
                        .piClickable(
                            pressedScale = PiMotion.pressScale,
                            haptic = PiHaptic.Tick,
                            onClick = { onToggleTakeover(false) },
                        )
                        .padding(horizontal = 9.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = tr("恢复 AI", "Resume AI"),
                        style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                        color = palette.warning,
                    )
                }
            }
        }
    }
}

private data class BrowserQuickSite(
    val title: String,
    val monogram: String,
    val url: String,
)

@Composable
private fun BrowserStartSurface(
    onQuickNavigate: (String) -> Unit,
    onFocusUrl: () -> Unit,
) {
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val quickSites = listOf(
        BrowserQuickSite("Bing", "B", "https://www.bing.com"),
        BrowserQuickSite("GitHub", "GH", "https://github.com"),
        BrowserQuickSite(tr("知乎", "Wiki"), tr("知", "W"), tr("https://www.zhihu.com", "https://en.wikipedia.org")),
        BrowserQuickSite(tr("B 站", "HN"), tr("B", "Y"), tr("https://www.bilibili.com", "https://news.ycombinator.com")),
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(palette.accent.copy(alpha = if (isDark) 0.18f else 0.10f))
                .border(
                    width = PiSpacing.hairlineThin,
                    color = palette.accent.copy(alpha = if (isDark) 0.34f else 0.24f),
                    shape = RoundedCornerShape(16.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = PiIcons.Language,
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = palette.accent,
            )
        }
        Spacer(Modifier.height(14.dp))
        Text(
            text = tr("内置浏览器", "Built-in Browser"),
            style = PiType.title.copy(fontWeight = FontWeight.SemiBold),
            color = palette.text,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = tr(
                "直接访问或登录网站，回到会话即可让 AI 接着操作",
                "Browse or sign in here, then return to chat to continue with AI",
            ),
            style = PiType.caption,
            color = palette.muted,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(22.dp))

        // Clean tappable search/URL entry card.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .border(
                    width = PiSpacing.hairlineThin,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.5f else 0.72f),
                    shape = RoundedCornerShape(14.dp),
                )
                .piClickable(
                    pressedScale = PiMotion.pressScaleSubtle,
                    haptic = PiHaptic.Tick,
                    onClick = onFocusUrl,
                )
                .padding(horizontal = 15.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = PiIcons.Search,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = palette.dim,
            )
            Text(
                text = tr("搜索或输入网址…", "Search or enter URL…"),
                style = PiType.body,
                color = palette.dim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(Modifier.height(20.dp))

        // Symmetric 4-column quick-access grid.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            for (site in quickSites) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .border(
                            width = PiSpacing.hairlineThin,
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.42f else 0.6f),
                            shape = RoundedCornerShape(14.dp),
                        )
                        .piClickable(
                            pressedScale = PiMotion.pressScale,
                            haptic = PiHaptic.Tick,
                            onClick = { onQuickNavigate(site.url) },
                        )
                        .padding(vertical = 12.dp, horizontal = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = site.monogram,
                            style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                            color = palette.text,
                            maxLines = 1,
                        )
                    }
                    Text(
                        text = site.title,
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

@Composable
private fun BrowserTopIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    val palette = PiTheme.palette
    Box(
        modifier = Modifier
            .size(38.dp)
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
private fun BrowserDockSlot(
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = modifier
            .height(44.dp)
            .clip(RoundedCornerShape(12.dp))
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

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
