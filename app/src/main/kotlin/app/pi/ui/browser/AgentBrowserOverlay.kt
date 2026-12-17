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
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import app.pi.bridge.BrowserTabSummary
import app.pi.bridge.BrowserUiState
import app.pi.bridge.BrowserUserRequest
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
import app.pi.ui.components.piSurface
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme

/**
 * Decoupled root-level host for Pi's built-in dual-mode browser:
 *  - Renders a compact floating ceramic pill when a background browser session is alive and minimized.
 *  - Renders the full headed interactive browser overlay when expanded by the user or by
 *    `web_browser(action="request_user")` / `headed=true`.
 *
 * Mounted once in `PiRoot` alongside `ExtensionUiHost` — zero coupling with Pi engine or
 * `ChatScreen` transcript state.
 */
@Composable
fun AgentBrowserHost(modifier: Modifier = Modifier) {
    val uiState by HeadlessBrowserEngine.uiState.collectAsStateWithLifecycle()

    Box(modifier = modifier.fillMaxSize()) {
        // Minimized floating status pill below the top floating bar when any tab is alive.
        AnimatedVisibility(
            visible = !uiState.overlayVisible && uiState.hasActiveSessions,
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
            enter = slideInVertically(PiMotion.gentle()) { (it * 0.14f).toInt() } + fadeIn(PiMotion.tweenQuick()),
            exit = slideOutVertically(PiMotion.quick()) { (it * 0.14f).toInt() } + fadeOut(PiMotion.tweenFast()),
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
    val host = remember(active?.url, active?.title) {
        extractBrowserDisplayHost(active?.url).ifEmpty {
            active?.title?.take(24).orEmpty()
        }
    }
    val isBusy = uiState.agentActionLabel != null || active?.loading == true
    val pulseTransition = rememberInfiniteTransition(label = "browser-pill-pulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = if (isBusy) 0.35f else 1f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 760),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "browser-pill-dot",
    )
    val dotColor = when {
        isBusy -> palette.accent
        active?.frozen == true -> palette.dim
        else -> palette.success
    }
    val label = when {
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
                    .padding(start = 11.dp, end = 9.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.5.dp)
                        .alpha(if (isBusy) pulseAlpha else 1f)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Icon(
                    imageVector = PiIcons.Language,
                    contentDescription = null,
                    modifier = Modifier.size(13.5.dp),
                    tint = palette.muted,
                )
                Text(
                    text = label,
                    modifier = Modifier.widthIn(max = 176.dp),
                    style = PiType.label.copy(fontWeight = FontWeight.Medium),
                    color = palette.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (uiState.sessions.size > 1) {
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

@Composable
private fun HeadedBrowserOverlay(uiState: BrowserUiState) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val palette = PiTheme.palette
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
    var clearedNotice by remember { mutableStateOf(false) }

    LaunchedEffect(activeTab?.url, urlFocused) {
        if (!urlFocused) {
            urlDraft = activeTab?.url.orEmpty()
        }
    }

    LaunchedEffect(clearedNotice) {
        if (clearedNotice) {
            kotlinx.coroutines.delay(1_800L)
            clearedNotice = false
        }
    }

    BackHandler(enabled = uiState.overlayVisible) {
        when {
            activeTab?.canGoBack == true -> HeadlessBrowserEngine.goBack(activeTab.id)
            uiState.blankTabActive && uiState.hasActiveSessions -> HeadlessBrowserEngine.openOverlay()
            else -> HeadlessBrowserEngine.hideOverlay()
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
            // -------------------------------------------------- Top Chrome ----
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding(),
                ) {
                    // Compact tab bar when >1 tab or creating a new tab.
                    if (uiState.sessions.size > 1 || uiState.blankTabActive) {
                        BrowserTabStrip(
                            tabs = uiState.sessions,
                            activeTabId = activeTab?.id,
                            blankTabActive = uiState.blankTabActive,
                            onSelect = { HeadlessBrowserEngine.selectOverlaySession(it) },
                            onClose = { HeadlessBrowserEngine.closeSessionFromUser(it) },
                            onNewTab = {
                                HeadlessBrowserEngine.startNewBlankTab()
                                runCatching { urlFocusRequester.requestFocus() }
                            },
                        )
                    }

                    // Address & primary controls row.
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        BrowserIconButton(
                            icon = PiIcons.ChevronDown,
                            contentDescription = tr("收起浏览器", "Minimize browser"),
                            onClick = {
                                focusManager.clearFocus(force = true)
                                keyboardController?.hide()
                                HeadlessBrowserEngine.hideOverlay()
                            },
                        )

                        // Editable URL / search capsule.
                        val isHttps = activeTab?.url?.startsWith("https://", ignoreCase = true) == true
                        val displayHost = remember(activeTab?.url) { extractBrowserDisplayHost(activeTab?.url) }
                        val barShape = RoundedCornerShape(14.dp)
                        val barBorderColor = if (urlFocused) {
                            palette.accent.copy(alpha = 0.72f)
                        } else {
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (PiTheme.isDark) 0.55f else 0.75f)
                        }
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .height(40.dp)
                                .clip(barShape)
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                .border(
                                    width = if (urlFocused) 1.dp else PiSpacing.hairlineThin,
                                    color = barBorderColor,
                                    shape = barShape,
                                )
                                .padding(horizontal = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            Icon(
                                imageVector = if (isHttps) PiIcons.Verified else PiIcons.Language,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                                tint = if (isHttps) palette.success else palette.muted,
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
                                                text = tr("输入网址或搜索内容…", "Enter URL or search…"),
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
                                        .size(24.dp)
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
                                if (activeTab.desktopMode) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(palette.accent.copy(alpha = if (PiTheme.isDark) 0.22f else 0.14f))
                                            .piClickable(
                                                pressedScale = PiMotion.pressScaleStrong,
                                                haptic = PiHaptic.Tick,
                                                onClick = { HeadlessBrowserEngine.toggleDesktopMode(context, activeTab.id) },
                                            )
                                            .padding(horizontal = 6.dp, vertical = 2.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = tr("桌面", "PC"),
                                            style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                                            color = palette.accent,
                                            maxLines = 1,
                                        )
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .size(26.dp)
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
                                        contentDescription = if (activeTab.loading) tr("停止加载", "Stop loading") else tr("刷新页面", "Reload"),
                                        modifier = Modifier.size(15.dp),
                                        tint = palette.muted,
                                    )
                                }
                            }
                        }

                        // Overflow actions menu.
                        Box {
                            BrowserIconButton(
                                icon = PiIcons.MoreHorizontal,
                                contentDescription = tr("浏览器选项", "Browser options"),
                                onClick = { menuExpanded = true },
                            )
                            DropdownMenu(
                                expanded = menuExpanded,
                                onDismissRequest = { menuExpanded = false },
                            ) {
                                if (uiState.sessions.size < 3) {
                                    DropdownMenuItem(
                                        text = { Text(tr("新建空白标签页", "New tab"), style = PiType.body) },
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
                                            text = { Text(tr("在系统浏览器中打开", "Open in external browser"), style = PiType.body) },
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

                    // Smooth thin loading bar + hairline divider.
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
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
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

            // -------------------------------------------- WebView / Start ----
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.background),
            ) {
                if (activeTab != null) {
                    key(activeTab.id) {
                        val container = remember(activeTab.id) { FrameLayout(context) }
                        DisposableEffect(activeTab.id, activity) {
                            if (activity != null) {
                                HeadlessBrowserEngine.attachSessionToHeadedHost(activeTab.id, container, activity)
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

            // ---------------------------------------------- Bottom Action Dock ----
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
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                    )
                    if (pendingReq != null) {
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
                                        shape = RoundedCornerShape(12.dp),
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
                                    .weight(1.8f)
                                    .height(42.dp)
                                    .piInteractiveSurface(
                                        depth = PiDepth.Card,
                                        shape = RoundedCornerShape(12.dp),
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
                                        text = tr("已完成，交给 AI 继续", "Done, Hand Back to AI"),
                                        style = PiType.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                                        color = Color.White,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            BrowserIconButton(
                                icon = PiIcons.ArrowBack,
                                contentDescription = tr("后退", "Back"),
                                enabled = activeTab?.canGoBack == true,
                                onClick = { activeTab?.let { HeadlessBrowserEngine.goBack(it.id) } },
                            )
                            BrowserIconButton(
                                icon = PiIcons.ArrowForward,
                                contentDescription = tr("前进", "Forward"),
                                enabled = activeTab?.canGoForward == true,
                                onClick = { activeTab?.let { HeadlessBrowserEngine.goForward(it.id) } },
                            )
                            if (activeTab != null) {
                                val takeoverActive = uiState.userTakeover
                                Row(
                                    modifier = Modifier
                                        .height(34.dp)
                                        .piInteractiveSurface(
                                            depth = PiDepth.Flat,
                                            shape = RoundedCornerShape(10.dp),
                                            containerColor = if (takeoverActive) {
                                                palette.warning.copy(alpha = if (PiTheme.isDark) 0.20f else 0.12f)
                                            } else {
                                                Color.Transparent
                                            },
                                            borderColor = if (takeoverActive) {
                                                palette.warning.copy(alpha = 0.45f)
                                            } else {
                                                Color.Transparent
                                            },
                                            role = Role.Button,
                                            pressedScale = PiMotion.pressScale,
                                            haptic = PiHaptic.Tick,
                                            onClick = { HeadlessBrowserEngine.setUserTakeover(!takeoverActive) },
                                        )
                                        .padding(horizontal = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Icon(
                                        imageVector = PiIcons.Touch,
                                        contentDescription = null,
                                        modifier = Modifier.size(15.dp),
                                        tint = if (takeoverActive) palette.warning else palette.muted,
                                    )
                                    Text(
                                        text = if (takeoverActive) tr("接管中", "Paused AI") else tr("接管", "Take Over"),
                                        style = PiType.label.copy(fontWeight = FontWeight.Medium),
                                        color = if (takeoverActive) palette.warning else palette.muted,
                                    )
                                }
                            }
                            Spacer(Modifier.weight(1f))
                            // Primary handoff pill: minimizes back to chat while keeping the session live for AI.
                            val hasPage = activeTab != null
                            Row(
                                modifier = Modifier
                                    .height(36.dp)
                                    .piInteractiveSurface(
                                        depth = PiDepth.Flat,
                                        shape = RoundedCornerShape(999.dp),
                                        containerColor = if (hasPage) {
                                            palette.accent.copy(alpha = if (PiTheme.isDark) 0.22f else 0.12f)
                                        } else {
                                            MaterialTheme.colorScheme.surfaceContainerHigh
                                        },
                                        borderColor = if (hasPage) {
                                            palette.accent.copy(alpha = 0.42f)
                                        } else {
                                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                                        },
                                        role = Role.Button,
                                        pressedScale = PiMotion.pressScale,
                                        haptic = PiHaptic.Click,
                                        onClick = {
                                            focusManager.clearFocus(force = true)
                                            keyboardController?.hide()
                                            HeadlessBrowserEngine.hideOverlay()
                                        },
                                    )
                                    .padding(horizontal = 13.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = if (hasPage) PiIcons.Bot else PiIcons.Compress,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                    tint = if (hasPage) palette.accent else palette.muted,
                                )
                                Text(
                                    text = if (hasPage) tr("回对话交给 AI", "Hand Off to AI") else tr("返回对话", "Back to Chat"),
                                    style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                                    color = if (hasPage) palette.accent else palette.text,
                                )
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
            .padding(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 2.dp),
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
                        color = if (selected) palette.accent.copy(alpha = 0.55f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        shape = shape,
                    )
                    .piClickable(
                        pressedScale = PiMotion.pressScaleSubtle,
                        haptic = PiHaptic.Tick,
                        onClick = { onSelect(tab.id) },
                    )
                    .padding(start = 9.dp, end = 4.dp),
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
                    .background(palette.accent.copy(alpha = if (isDark) 0.16f else 0.09f))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Icon(
                    imageVector = PiIcons.Sparkles,
                    contentDescription = null,
                    modifier = Modifier.padding(top = 1.dp).size(16.dp),
                    tint = palette.accent,
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = tr("AI 请求你协助完成交互", "AI requested your assistance"),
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
                    text = tr("已清除内置浏览器的登录态与缓存", "Cleared built-in browser cookies & cache"),
                    style = PiType.caption,
                    color = palette.success,
                )
            }
        }
        agentActionLabel != null -> {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.accent.copy(alpha = if (isDark) 0.14f else 0.08f))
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
                Text(
                    text = tr("我来接管", "Take Over"),
                    style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                    color = palette.accent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .piClickable(
                            pressedScale = PiMotion.pressScale,
                            haptic = PiHaptic.Tick,
                            onClick = { onToggleTakeover(true) },
                        )
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }
        userTakeover -> {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.warning.copy(alpha = if (isDark) 0.16f else 0.10f))
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = PiIcons.Touch,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = palette.warning,
                )
                Text(
                    text = tr("你正在手动操作，AI 写入已暂停", "Manual takeover active · AI actions paused"),
                    modifier = Modifier.weight(1f),
                    style = PiType.caption,
                    color = palette.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = tr("交还 AI", "Resume AI"),
                    style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                    color = palette.warning,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .piClickable(
                            pressedScale = PiMotion.pressScale,
                            haptic = PiHaptic.Tick,
                            onClick = { onToggleTakeover(false) },
                        )
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BrowserStartSurface(
    onQuickNavigate: (String) -> Unit,
    onFocusUrl: () -> Unit,
) {
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val quickSites = remember {
        listOf(
            "GitHub" to "https://github.com",
            "Bing" to "https://www.bing.com",
            "Wikipedia" to "https://en.wikipedia.org",
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(58.dp)
                .piSurface(
                    depth = PiDepth.Card,
                    shape = CircleShape,
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    borderColor = palette.accent.copy(alpha = 0.25f),
                    borderWidth = 0.85.dp,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = PiIcons.Language,
                contentDescription = null,
                modifier = Modifier.size(26.dp),
                tint = palette.accent,
            )
        }
        Spacer(Modifier.height(16.dp))
        Text(
            text = tr("内置浏览器", "Built-in Browser"),
            style = PiType.title.copy(fontWeight = FontWeight.SemiBold),
            color = palette.text,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = tr(
                "输入任意网址打开或提前完成登录，点击底部「回对话交给 AI」即可让助手直接操作当前页面。",
                "Open any website or sign in first, then tap \"Hand Off to AI\" below so the assistant can continue directly on this page.",
            ),
            style = PiType.caption,
            color = palette.muted,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(20.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for ((name, url) in quickSites) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(
                        PiSpacing.hairlineThin,
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.6f else 0.78f),
                    ),
                    modifier = Modifier.piClickable(
                        pressedScale = PiMotion.pressScale,
                        haptic = PiHaptic.Tick,
                        onClick = { onQuickNavigate(url) },
                    ),
                ) {
                    Text(
                        text = name,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        style = PiType.label.copy(fontWeight = FontWeight.Medium),
                        color = palette.text,
                    )
                }
            }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = palette.accent.copy(alpha = if (isDark) 0.18f else 0.10f),
                border = BorderStroke(PiSpacing.hairlineThin, palette.accent.copy(alpha = 0.35f)),
                modifier = Modifier.piClickable(
                    pressedScale = PiMotion.pressScale,
                    haptic = PiHaptic.Tick,
                    onClick = onFocusUrl,
                ),
            ) {
                Text(
                    text = tr("输入网址…", "Enter URL…"),
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                    style = PiType.label.copy(fontWeight = FontWeight.Medium),
                    color = palette.accent,
                )
            }
        }
        Spacer(Modifier.height(28.dp))
        Text(
            text = tr(
                "登录态独立保留 · 后台 10 秒自动休眠 · 切会话自动释放内存",
                "Persistent profile · Auto-sleeps after 10s in background · Clears on chat switch",
            ),
            style = PiType.label,
            color = palette.dim,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun BrowserIconButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val palette = PiTheme.palette
    Box(
        modifier = Modifier
            .size(36.dp)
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
            modifier = Modifier.size(19.dp),
            tint = if (enabled) palette.text.copy(alpha = 0.84f) else palette.dim.copy(alpha = 0.42f),
        )
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
