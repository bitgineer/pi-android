package app.pi.ui.browser

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pi.bridge.BrowserDisplayMode
import app.pi.bridge.BrowserOverlayMode
import app.pi.bridge.BrowserSearchEngine
import app.pi.bridge.BrowserUiState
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
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiPredictiveBackHandler
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.piPredictiveBackTransform
import app.pi.ui.theme.rememberPiPredictiveBackState
import kotlinx.coroutines.delay

/**
 * Decoupled root-level host for Pi's built-in dual-mode Agent Browser:
 *  - Syncs persisted display mode, Touch-to-Takeover, and default search engine on start.
 *  - Shows a minimal floating ceramic pill on Chat when background tabs are alive (or anywhere
 *    when AI requests user login/CAPTCHA assistance).
 *  - Switches cleanly across `MiniDock` (edge-docked monitor bubble), `Floating` (draggable/resizable
 *    PiP), and `FullScreen` via a single `movableContentOf` WebView slot with zero page reload.
 *  - Hosts native zero-DOM AI cursor/highlight overlay, live timeline, Find-in-Page, Downloads
 *    Manager, DevTools Lite, Search Engine picker, and HTML5 full-screen video overlay.
 */
@Composable
fun AgentBrowserHost(
    isChatForeground: Boolean,
    onAskPi: ((url: String, title: String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val uiState by HeadlessBrowserEngine.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        val store = runCatching { DeviceCapabilityStore.get(context) }.getOrNull()
        val mode = store?.getBrowserDisplayMode() ?: BrowserDisplayMode.Background
        val touchToTakeover = store?.isBrowserTouchToTakeoverEnabled() ?: true
        val searchEngine = store?.getBrowserSearchEngine() ?: BrowserSearchEngine.Bing
        HeadlessBrowserEngine.syncPreferences(
            mode = mode,
            touchToTakeover = touchToTakeover,
            searchEngine = searchEngine,
        )
    }

    LaunchedEffect(isChatForeground) {
        HeadlessBrowserEngine.setChatForeground(isChatForeground)
    }

    val showFloatingPill = uiState.overlayMode == BrowserOverlayMode.Hidden && (
        uiState.pendingUserRequest != null || (isChatForeground && uiState.hasActiveSessions)
        )
    val showMiniDock = uiState.overlayMode == BrowserOverlayMode.MiniDock
    val showWindow = uiState.overlayMode == BrowserOverlayMode.Floating ||
        uiState.overlayMode == BrowserOverlayMode.FullScreen

    Box(modifier = modifier.fillMaxSize()) {
        // Minimized ceramic pill on Chat when background sessions are alive or assist is pending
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

        // Edge-docked magnetic monitor bubble
        AnimatedVisibility(
            visible = showMiniDock,
            modifier = Modifier.fillMaxSize(),
            enter = fadeIn(PiMotion.tweenQuick()) + scaleIn(initialScale = 0.85f, animationSpec = PiMotion.gentle()),
            exit = fadeOut(PiMotion.tweenFast()) + scaleOut(targetScale = 0.85f, animationSpec = PiMotion.quick()),
            label = "browser-mini-dock",
        ) {
            BrowserMiniDockBubble(
                uiState = uiState,
                onExpand = { HeadlessBrowserEngine.setOverlayMode(BrowserOverlayMode.Floating) },
            )
        }

        // Unified headed browser host: smoothly switches Floating <-> FullScreen with zero reload
        AnimatedVisibility(
            visible = showWindow,
            modifier = Modifier.fillMaxSize(),
            enter = fadeIn(PiMotion.tweenQuick()) + scaleIn(
                initialScale = 0.96f,
                animationSpec = PiMotion.gentle(),
            ),
            exit = fadeOut(PiMotion.tweenFast()) + scaleOut(
                targetScale = 0.96f,
                animationSpec = PiMotion.quick(),
            ),
            label = "browser-active-overlay",
        ) {
            ActiveBrowserOverlay(
                uiState = uiState,
                onAskPi = onAskPi,
            )
        }

        // HTML5 full-screen <video> custom view host
        if (uiState.hasFullScreenVideo) {
            FullScreenVideoOverlay()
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
    val faviconBitmap = remember(active?.id, active?.faviconVersion) {
        active?.id?.let { HeadlessBrowserEngine.faviconFor(it)?.asImageBitmap() }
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
                borderColor = if (needsAssist) palette.warning.copy(alpha = 0.7f) else null,
            )
            .piClickable(
                pressedScale = PiMotion.pressScaleSubtle,
                haptic = PiHaptic.Tick,
                onClick = onExpand,
            )
            .padding(start = 11.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            if (faviconBitmap != null && !needsAssist) {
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
                        .size(7.dp)
                        .alpha(pulseAlpha)
                        .clip(CircleShape)
                        .background(dotColor),
                )
            }
            Text(
                text = label,
                style = PiType.label.copy(fontWeight = FontWeight.Medium),
                color = palette.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 212.dp),
            )
            if (uiState.sessions.size > 1) {
                Text(
                    text = "${uiState.sessions.size}",
                    style = PiType.label.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.accent,
                )
            }
            if (!needsAssist) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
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
                        contentDescription = tr("关闭所有标签", "Close all tabs"),
                        modifier = Modifier.size(12.dp),
                        tint = palette.muted,
                    )
                }
            }
        }
    }
}

@Composable
private fun ActiveBrowserOverlay(
    uiState: BrowserUiState,
    onAskPi: ((url: String, title: String) -> Unit)?,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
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
    var timelineExpanded by remember { mutableStateOf(false) }
    var clearedNotice by remember { mutableStateOf(false) }
    var copiedNotice by remember { mutableStateOf(false) }

    // Sheets state
    var downloadsSheetOpen by remember { mutableStateOf(false) }
    var devToolsSheetOpen by remember { mutableStateOf(false) }
    var searchEngineSheetOpen by remember { mutableStateOf(false) }

    // Find-in-Page state
    var findOpen by remember { mutableStateOf(false) }
    var findQuery by remember { mutableStateOf("") }
    var findActiveOrdinal by remember { mutableIntStateOf(0) }
    var findTotalMatches by remember { mutableIntStateOf(0) }

    // Persist floating window geometry across Floating <-> MiniDock <-> FullScreen toggles
    var floatingInitialized by remember { mutableStateOf(false) }
    var floatingWidthDp by remember { mutableFloatStateOf(332f) }
    var floatingHeightDp by remember { mutableFloatStateOf(430f) }
    var floatingOffsetXDp by remember { mutableFloatStateOf(14f) }
    var floatingOffsetYDp by remember { mutableFloatStateOf(96f) }

    LaunchedEffect(activeTab?.url, urlFocused) {
        if (!urlFocused) {
            urlDraft = activeTab?.url.orEmpty()
        }
    }

    LaunchedEffect(activeTab?.id) {
        if (findOpen) {
            findOpen = false
            findQuery = ""
            findActiveOrdinal = 0
            findTotalMatches = 0
        }
    }

    LaunchedEffect(uiState.sessions.size) {
        if (uiState.sessions.isEmpty()) tabStripExpanded = false
    }

    LaunchedEffect(clearedNotice) {
        if (clearedNotice) {
            delay(1_800L)
            clearedNotice = false
        }
    }

    LaunchedEffect(copiedNotice) {
        if (copiedNotice) {
            delay(1_500L)
            copiedNotice = false
        }
    }

    LaunchedEffect(uiState.latestDownload?.id, uiState.latestDownload?.status, uiState.latestDownload?.exportedToPublic) {
        val dl = uiState.latestDownload
        if (dl != null && dl.status != "downloading") {
            delay(if (dl.status == "completed") 8_500L else 5_500L)
            HeadlessBrowserEngine.dismissDownloadNotice()
        }
    }

    LaunchedEffect(activeTab?.id, pendingReq?.requestId) {
        if (activeTab != null) {
            focusManager.clearFocus(force = true)
        }
    }

    val closeFind = {
        activeTab?.let { HeadlessBrowserEngine.clearFindInPage(it.id) }
        findOpen = false
        findQuery = ""
        findActiveOrdinal = 0
        findTotalMatches = 0
    }

    val minimizeOverlay = {
        if (findOpen) closeFind()
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        HeadlessBrowserEngine.hideOverlay()
    }

    val dockToMini = {
        if (findOpen) closeFind()
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        HeadlessBrowserEngine.setOverlayMode(BrowserOverlayMode.MiniDock)
    }

    val submitUrl = { raw: String ->
        val trimmed = raw.trim()
        if (trimmed.isNotEmpty()) {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
            HeadlessBrowserEngine.navigateFromUser(context, trimmed, activeTab?.id)
        }
    }

    val wrappedAskPi: ((String, String) -> Unit)? = if (onAskPi != null) {
        { url, title ->
            dockToMini()
            onAskPi(url, title)
        }
    } else {
        null
    }

    // Intercept system Back only in Full-Screen so Chat remains fully responsive in Floating mode
    val browserBackState = rememberPiPredictiveBackState()
    PiPredictiveBackHandler(
        enabled = uiState.overlayMode == BrowserOverlayMode.FullScreen,
        state = browserBackState,
    ) {
        when {
            findOpen -> closeFind()
            urlFocused -> {
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
            }
            activeTab?.canGoBack == true -> HeadlessBrowserEngine.goBack(activeTab.id)
            uiState.blankTabActive && uiState.hasActiveSessions -> HeadlessBrowserEngine.openOverlay(fullScreen = true)
            else -> minimizeOverlay()
        }
    }

    val currentUiState by rememberUpdatedState(uiState)
    val currentOnWebTouch by rememberUpdatedState { sessionId: String ->
        if (urlFocused) {
            focusManager.clearFocus(force = true)
        } else {
            focusManager.clearFocus(force = false)
        }
        HeadlessBrowserEngine.onUserTouchWebView(sessionId)
    }

    // Single live WebView + Zero-DOM AI visual overlay moved intact across Floating <-> FullScreen
    val webViewSlot = remember(activeTab?.id, activity) {
        movableContentOf {
            if (activeTab != null) {
                Box(modifier = Modifier.fillMaxSize()) {
                    BrowserWebViewSlot(
                        sessionId = activeTab.id,
                        activity = activity,
                        onUserTouch = { currentOnWebTouch(activeTab.id) },
                    )
                    BrowserAgentVisualOverlay(
                        uiState = currentUiState,
                        sessionId = activeTab.id,
                    )
                }
            }
        }
    }

    when (uiState.overlayMode) {
        BrowserOverlayMode.FullScreen -> Box(
            modifier = Modifier
                .fillMaxSize()
                .piPredictiveBackTransform(browserBackState),
        ) {
            FullScreenBrowserOverlay(
                uiState = uiState,
                activeTab = activeTab,
                pendingReq = pendingReq,
                urlDraft = urlDraft,
                onUrlDraftChange = { urlDraft = it },
                urlFocused = urlFocused,
                onUrlFocusChange = { nowFocused ->
                    if (nowFocused && !urlFocused) {
                        urlDraft = activeTab?.url.orEmpty()
                    }
                    urlFocused = nowFocused
                },
                urlFocusRequester = urlFocusRequester,
                menuExpanded = menuExpanded,
                onMenuExpandedChange = { menuExpanded = it },
                tabStripExpanded = tabStripExpanded,
                onTabStripExpandedChange = { tabStripExpanded = it },
                timelineExpanded = timelineExpanded,
                onTimelineExpandedChange = { timelineExpanded = it },
                findOpen = findOpen,
                findQuery = findQuery,
                findActiveOrdinal = findActiveOrdinal,
                findTotalMatches = findTotalMatches,
                onFindQueryChange = { nextQ ->
                    findQuery = nextQ
                    activeTab?.let { tab ->
                        HeadlessBrowserEngine.findInPage(tab.id, nextQ) { ordinal, total ->
                            findActiveOrdinal = ordinal
                            findTotalMatches = total
                        }
                    }
                },
                onFindNext = { forward ->
                    activeTab?.let { HeadlessBrowserEngine.findNextInPage(it.id, forward) }
                },
                onCloseFind = closeFind,
                onOpenFind = { findOpen = true },
                onOpenDownloads = { downloadsSheetOpen = true },
                onOpenDevTools = { devToolsSheetOpen = true },
                onOpenSearchEngine = { searchEngineSheetOpen = true },
                onAskPi = wrappedAskPi,
                clearedNotice = clearedNotice,
                onClearedNotice = { clearedNotice = true },
                copiedNotice = copiedNotice,
                onCopiedNotice = { copiedNotice = true },
                onSubmitUrl = submitUrl,
                onShrinkToFloating = {
                    if (findOpen) closeFind()
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                    HeadlessBrowserEngine.setOverlayMode(BrowserOverlayMode.Floating)
                },
                onDockMini = dockToMini,
                onMinimize = minimizeOverlay,
                webViewSlot = webViewSlot,
            )
        }

        BrowserOverlayMode.Floating -> FloatingBrowserWindow(
            uiState = uiState,
            activeTab = activeTab,
            pendingReq = pendingReq,
            urlDraft = urlDraft,
            onUrlDraftChange = { urlDraft = it },
            urlFocused = urlFocused,
            onUrlFocusChange = { nowFocused ->
                if (nowFocused && !urlFocused) {
                    urlDraft = activeTab?.url.orEmpty()
                }
                urlFocused = nowFocused
            },
            urlFocusRequester = urlFocusRequester,
            menuExpanded = menuExpanded,
            onMenuExpandedChange = { menuExpanded = it },
            tabStripExpanded = tabStripExpanded,
            onTabStripExpandedChange = { tabStripExpanded = it },
            timelineExpanded = timelineExpanded,
            onTimelineExpandedChange = { timelineExpanded = it },
            clearedNotice = clearedNotice,
            onClearedNotice = { clearedNotice = true },
            copiedNotice = copiedNotice,
            onCopiedNotice = { copiedNotice = true },
            initialized = floatingInitialized,
            widthDp = floatingWidthDp,
            heightDp = floatingHeightDp,
            offsetXDp = floatingOffsetXDp,
            offsetYDp = floatingOffsetYDp,
            onInitGeometry = { w, h, x, y ->
                floatingWidthDp = w
                floatingHeightDp = h
                floatingOffsetXDp = x
                floatingOffsetYDp = y
                floatingInitialized = true
            },
            onMove = { x, y ->
                floatingOffsetXDp = x
                floatingOffsetYDp = y
            },
            onResize = { dw, dh ->
                floatingWidthDp = dw
                floatingHeightDp = dh
            },
            onSubmitUrl = submitUrl,
            onOpenFindFullScreen = {
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
                HeadlessBrowserEngine.setOverlayMode(BrowserOverlayMode.FullScreen)
                findOpen = true
            },
            onOpenDownloads = { downloadsSheetOpen = true },
            onOpenDevTools = { devToolsSheetOpen = true },
            onOpenSearchEngine = { searchEngineSheetOpen = true },
            onAskPi = wrappedAskPi,
            onDockMini = dockToMini,
            onExpandFullScreen = {
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
                HeadlessBrowserEngine.setOverlayMode(BrowserOverlayMode.FullScreen)
            },
            onMinimize = minimizeOverlay,
            webViewSlot = webViewSlot,
        )

        BrowserOverlayMode.MiniDock, BrowserOverlayMode.Hidden -> Unit
    }

    // Bottom sheets hosted via PiSheet
    if (downloadsSheetOpen) {
        BrowserDownloadsSheet(
            uiState = uiState,
            onDismiss = { downloadsSheetOpen = false },
        )
    }
    if (devToolsSheetOpen && activeTab != null) {
        BrowserDevToolsSheet(
            sessionId = activeTab.id,
            onDismiss = { devToolsSheetOpen = false },
        )
    }
    if (searchEngineSheetOpen) {
        BrowserSearchEngineSheet(
            current = uiState.searchEngine,
            onSelect = { chosen ->
                runCatching { DeviceCapabilityStore.get(context).setBrowserSearchEngine(chosen) }
                HeadlessBrowserEngine.syncPreferences(
                    mode = uiState.displayMode,
                    touchToTakeover = uiState.touchToTakeover,
                    searchEngine = chosen,
                )
            },
            onDismiss = { searchEngineSheetOpen = false },
        )
    }
}

@Composable
private fun BrowserWebViewSlot(
    sessionId: String,
    activity: Activity?,
    onUserTouch: () -> Unit,
) {
    val context = LocalContext.current
    val currentOnUserTouch by rememberUpdatedState(onUserTouch)
    key(sessionId) {
        val container = remember(sessionId) {
            FrameLayout(context).apply {
                isFocusable = true
                isFocusableInTouchMode = false
                descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            }
        }
        DisposableEffect(sessionId, activity) {
            if (activity != null) {
                HeadlessBrowserEngine.attachSessionToHeadedHost(
                    sessionId = sessionId,
                    host = container,
                    activity = activity,
                    onUserTouch = { currentOnUserTouch() },
                )
            }
            onDispose {
                HeadlessBrowserEngine.detachSessionFromHeadedHost(sessionId, container)
            }
        }
        AndroidView(
            factory = { container },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/**
 * Hosts HTML5 full-screen `<video>` custom views cleanly above the overlay with Back exit.
 */
@Composable
private fun FullScreenVideoOverlay() {
    val videoBackState = rememberPiPredictiveBackState()
    PiPredictiveBackHandler(
        enabled = true,
        state = videoBackState,
    ) {
        HeadlessBrowserEngine.exitFullScreenVideo()
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        AndroidView(
            factory = { ctx ->
                FrameLayout(ctx).apply {
                    val customView = HeadlessBrowserEngine.getFullScreenVideoView()
                    if (customView != null) {
                        (customView.parent as? ViewGroup)?.removeView(customView)
                        addView(
                            customView,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            ),
                        )
                    }
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .statusBarsPadding()
                .padding(14.dp)
                .size(36.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.56f))
                .piClickable(
                    pressedScale = PiMotion.pressScaleStrong,
                    haptic = PiHaptic.Tick,
                    onClick = { HeadlessBrowserEngine.exitFullScreenVideo() },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = PiIcons.Close,
                contentDescription = tr("退出全屏视频", "Exit full-screen video"),
                modifier = Modifier.size(18.dp),
                tint = Color.White,
            )
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
