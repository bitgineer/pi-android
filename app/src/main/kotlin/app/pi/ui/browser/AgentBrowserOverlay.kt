package app.pi.ui.browser

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pi.bridge.BrowserDisplayMode
import app.pi.bridge.BrowserOverlayMode
import app.pi.bridge.BrowserSearchEngine
import app.pi.bridge.BrowserUiState
import app.pi.bridge.DeviceCapabilityStore
import app.pi.bridge.HeadlessBrowserEngine
import app.pi.i18n.tr
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcons
import app.pi.ui.components.piClickable
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiPredictiveBackHandler
import app.pi.ui.theme.piPredictiveBackTransform
import app.pi.ui.theme.rememberPiPredictiveBackState
import kotlinx.coroutines.delay

/**
 * Decoupled root-level host for Pi's built-in dual-mode Agent Browser:
 *  - Syncs persisted display mode, Touch-to-Takeover, and default search engine on start.
 *  - Shows a single magnetic edge-docked bubble when background/minimized tabs are alive on Chat
 *    (or anywhere when AI requests user login/CAPTCHA assistance).
 *  - Switches cleanly between `Floating` (draggable/resizable PiP) and `FullScreen` via a single
 *    `movableContentOf` WebView slot with zero page reload.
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

    var bubbleDockRight by remember { mutableStateOf(true) }
    var bubbleYFraction by remember { mutableFloatStateOf(0.36f) }

    val showEdgeBubble = uiState.overlayMode == BrowserOverlayMode.Hidden && (
        uiState.pendingUserRequest != null || (isChatForeground && uiState.hasActiveSessions)
        )
    val showWindow = uiState.overlayMode == BrowserOverlayMode.Floating ||
        uiState.overlayMode == BrowserOverlayMode.FullScreen

    Box(modifier = modifier.fillMaxSize()) {
        // Unified magnetic edge-docked bubble for minimized/background sessions & pending assist
        AnimatedVisibility(
            visible = showEdgeBubble,
            modifier = Modifier.fillMaxSize(),
            enter = fadeIn(PiMotion.tweenQuick()),
            exit = fadeOut(PiMotion.tweenFast()),
            label = "browser-edge-bubble",
        ) {
            BrowserMiniDockBubble(
                uiState = uiState,
                dockRight = bubbleDockRight,
                onDockRightChange = { bubbleDockRight = it },
                yFraction = bubbleYFraction,
                onYFractionChange = { bubbleYFraction = it },
                onExpand = { HeadlessBrowserEngine.openOverlay() },
                onCloseAll = { HeadlessBrowserEngine.closeAllSessions() },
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

    // Persist floating window geometry across Floating <-> FullScreen toggles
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
            minimizeOverlay()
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
            onExpandFullScreen = {
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
                HeadlessBrowserEngine.setOverlayMode(BrowserOverlayMode.FullScreen)
            },
            onMinimize = minimizeOverlay,
            webViewSlot = webViewSlot,
        )

        BrowserOverlayMode.Hidden -> Unit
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
