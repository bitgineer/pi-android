package app.pi.ui.browser

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.widget.FrameLayout
import app.pi.ui.theme.PiPredictiveBackHandler
import app.pi.ui.theme.piPredictiveBackTransform
import app.pi.ui.theme.rememberPiPredictiveBackState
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
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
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
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pi.bridge.BrowserDisplayMode
import app.pi.bridge.BrowserDownloadNotice
import app.pi.bridge.BrowserOverlayMode
import app.pi.bridge.BrowserTabSummary
import app.pi.bridge.BrowserUiState
import app.pi.bridge.BrowserUserRequest
import app.pi.bridge.DeviceCapabilityStore
import app.pi.bridge.HeadlessBrowserEngine
import app.pi.bridge.extractBrowserDisplayHost
import app.pi.i18n.tr
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiHairline
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiType
import app.pi.ui.components.piCeramicSurface
import app.pi.ui.components.piClickable
import app.pi.ui.components.piFloatingCapsuleShadow
import app.pi.ui.components.piInteractiveSurface
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import kotlin.math.roundToInt

/**
 * Decoupled root-level host for Pi's built-in dual-mode browser:
 *  - Tracks whether the Chat screen is in the foreground so floating/auto-open browser windows
 *    never linger over Settings, Workbench, Terminal, or Sessions.
 *  - Shows a minimal floating ceramic pill on Chat when background tabs are alive (or anywhere
 *    only when AI is actively waiting for user login/CAPTCHA assistance).
 *  - Renders a single unified interactive browser window that defaults to a draggable, resizable
 *    Floating Window (PiP) and expands to/shrinks from Full-Screen in one tap with zero WebView reload.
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
            .getOrDefault(BrowserDisplayMode.Background)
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

        // Unified headed browser host: smoothly switches Floating <-> FullScreen with zero reload.
        AnimatedVisibility(
            visible = uiState.overlayVisible,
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
            ActiveBrowserOverlay(uiState = uiState)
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

/**
 * Unified container that owns the single live [movableContentOf] WebView host so switching between
 * [BrowserOverlayMode.Floating] and [BrowserOverlayMode.FullScreen] preserves scroll, form input,
 * login state, and WebGL GPU context with zero detach/reattach or reload.
 */
@Composable
private fun ActiveBrowserOverlay(uiState: BrowserUiState) {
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
    var clearedNotice by remember { mutableStateOf(false) }

    // Persist floating window position & size across Floating <-> FullScreen toggles.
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

    LaunchedEffect(uiState.sessions.size) {
        if (uiState.sessions.isEmpty()) tabStripExpanded = false
    }

    LaunchedEffect(clearedNotice) {
        if (clearedNotice) {
            kotlinx.coroutines.delay(1_800L)
            clearedNotice = false
        }
    }

    LaunchedEffect(uiState.latestDownload?.id, uiState.latestDownload?.status, uiState.latestDownload?.exportedToPublic) {
        val dl = uiState.latestDownload
        if (dl != null && dl.status != "downloading") {
            kotlinx.coroutines.delay(if (dl.status == "completed") 8_500L else 5_500L)
            HeadlessBrowserEngine.dismissDownloadNotice()
        }
    }

    LaunchedEffect(activeTab?.id, pendingReq?.requestId) {
        if (activeTab != null) {
            focusManager.clearFocus(force = true)
        }
    }

    val minimizeOverlay = {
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

    // Intercept system Back only in Full-Screen so Chat remains fully responsive in Floating mode.
    val browserBackState = rememberPiPredictiveBackState()
    PiPredictiveBackHandler(
        enabled = uiState.overlayMode == BrowserOverlayMode.FullScreen,
        state = browserBackState,
    ) {
        when {
            urlFocused -> {
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
            }
            activeTab?.canGoBack == true -> HeadlessBrowserEngine.goBack(activeTab.id)
            uiState.blankTabActive && uiState.hasActiveSessions -> HeadlessBrowserEngine.openOverlay(fullScreen = true)
            else -> minimizeOverlay()
        }
    }

    val currentOnWebTouch by rememberUpdatedState {
        if (urlFocused) {
            focusManager.clearFocus(force = true)
        } else {
            focusManager.clearFocus(force = false)
        }
    }

    val webViewSlot = remember(activeTab?.id, activity) {
        movableContentOf {
            if (activeTab != null) {
                BrowserWebViewSlot(
                    sessionId = activeTab.id,
                    activity = activity,
                    onUserTouch = { currentOnWebTouch() },
                )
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
                clearedNotice = clearedNotice,
                onClearedNotice = { clearedNotice = true },
                onSubmitUrl = submitUrl,
                onShrinkToFloating = {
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
            clearedNotice = clearedNotice,
            onClearedNotice = { clearedNotice = true },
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
                descendantFocusability = android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS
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
 * Draggable, resizable floating browser window (PiP).
 * Leaves the surrounding Chat area completely touch-through so the user can scroll or type in Chat
 * while watching AI browse or completing login/CAPTCHA inline, and expands to full-screen in one tap.
 */
@Composable
private fun FloatingBrowserWindow(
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
    clearedNotice: Boolean,
    onClearedNotice: () -> Unit,
    initialized: Boolean,
    widthDp: Float,
    heightDp: Float,
    offsetXDp: Float,
    offsetYDp: Float,
    onInitGeometry: (w: Float, h: Float, x: Float, y: Float) -> Unit,
    onMove: (newXDp: Float, newYDp: Float) -> Unit,
    onResize: (newWDp: Float, newHDp: Float) -> Unit,
    onSubmitUrl: (String) -> Unit,
    onExpandFullScreen: () -> Unit,
    onMinimize: () -> Unit,
    webViewSlot: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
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
        val minW = 228f.coerceAtMost((screenW - marginH * 2f).coerceAtLeast(180f))
        val maxW = (screenW - marginH * 2f).coerceAtLeast(minW)
        val minH = 220f.coerceAtMost((screenH - safeTop - safeBottom).coerceAtLeast(180f))
        val maxH = (screenH - safeTop - safeBottom).coerceAtLeast(minH)

        LaunchedEffect(initialized, screenW, screenH, statusTop) {
            if (!initialized && screenW > 0f && screenH > 0f) {
                val initW = (maxW * 0.92f).coerceIn(minW, minOf(388f, maxW))
                val initH = (screenH * 0.56f).coerceIn(minH, minOf(520f, (screenH - safeTop - navBottom - 16f).coerceAtLeast(minH)))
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

        val isBusy = pendingReq != null || uiState.agentActionLabel != null || activeTab?.loading == true
        val pulseTransition = rememberInfiniteTransition(label = "browser-float-pulse")
        val pulseAlpha by pulseTransition.animateFloat(
            initialValue = if (isBusy) 0.36f else 1f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 760),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "browser-float-dot",
        )
        val dotColor = when {
            pendingReq != null -> palette.warning
            uiState.userTakeover -> palette.warning
            isBusy -> palette.accent
            else -> palette.success
        }

        val cardShape = PiShapes.card
        val borderColor = when {
            pendingReq != null -> palette.warning.copy(alpha = if (isDark) 0.65f else 0.52f)
            uiState.agentActionLabel != null -> palette.accent.copy(alpha = if (isDark) 0.58f else 0.45f)
            else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.58f else 0.82f)
        }

        val displayHost = remember(activeTab?.url) { extractBrowserDisplayHost(activeTab?.url) }

        Box(
            modifier = Modifier
                .offset {
                    IntOffset(
                        x = with(density) { effX.dp.roundToPx() },
                        y = with(density) { effY.dp.roundToPx() },
                    )
                }
                .size(width = effW.dp, height = effH.dp)
                .shadow(
                    elevation = if (isDark) 18.dp else 14.dp,
                    shape = cardShape,
                    ambientColor = Color.Black.copy(alpha = if (isDark) 0.52f else 0.22f),
                    spotColor = Color.Black.copy(alpha = if (isDark) 0.62f else 0.28f),
                    clip = false,
                )
                .clip(cardShape)
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .border(width = 1.dp, color = borderColor, shape = cardShape),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // -------------------------------- Draggable Floating Title Bar ----
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .pointerInput(Unit) {
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                val nextX = (currentEffX + dragAmount.x / density.density)
                                    .coerceIn(marginH, currentMaxX)
                                val nextY = (currentEffY + dragAmount.y / density.density)
                                    .coerceIn(currentSafeTop, currentMaxY)
                                onMove(nextX, nextY)
                            }
                        },
                ) {
                    // Subtle center drag grip capsule (double-tap toggles compact/standard floating size).
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .pointerInput(Unit) {
                                detectTapGestures(
                                    onDoubleTap = {
                                        val stdW = (currentMaxW * 0.92f).coerceIn(currentMinW, minOf(388f, currentMaxW))
                                        val stdH = (screenH * 0.56f).coerceIn(currentMinH, minOf(520f, currentMaxH))
                                        val isCompactNow = currentEffW < stdW - 36f || currentEffH < stdH - 72f
                                        if (isCompactNow) {
                                            onResize(stdW, stdH)
                                        } else {
                                            val cmpW = minOf(272f, currentMaxW).coerceAtLeast(currentMinW)
                                            val cmpH = minOf(296f, currentMaxH).coerceAtLeast(currentMinH)
                                            onResize(cmpW, cmpH)
                                        }
                                    },
                                )
                            }
                            .padding(top = 6.dp, bottom = 2.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .width(32.dp)
                                .height(3.5.dp)
                                .clip(CircleShape)
                                .background(palette.dim.copy(alpha = 0.38f)),
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(36.dp)
                            .padding(start = 10.dp, end = 6.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .alpha(if (isBusy) pulseAlpha else 1f)
                                .clip(CircleShape)
                                .background(dotColor),
                        )

                        // Inline editable compact omnibox right inside the floating header.
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(28.dp)
                                .clip(PiShapes.field)
                                .background(
                                    if (urlFocused) MaterialTheme.colorScheme.surfaceContainerHighest
                                    else MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.8f),
                                )
                                .border(
                                    width = if (urlFocused) 1.dp else PiSpacing.hairlineThin,
                                    color = if (urlFocused) palette.accent.copy(alpha = 0.7f)
                                    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                                    shape = PiShapes.field,
                                )
                                .padding(horizontal = 9.dp),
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
                                textStyle = PiType.caption,
                                accentColor = palette.accent,
                                textColor = palette.text,
                                placeholderColor = palette.dim,
                            )
                        }

                        // Steady Human <-> AI takeover chip (stays visible across LLM think turns so users never chase a disappearing button).
                        val showTakeoverChip = pendingReq == null && activeTab != null && (
                            uiState.userTakeover ||
                                uiState.agentActionLabel != null ||
                                uiState.agentRecentlyActive ||
                                uiState.displayMode == BrowserDisplayMode.Floating
                            )
                        if (showTakeoverChip) {
                            val paused = uiState.userTakeover
                            Box(
                                modifier = Modifier
                                    .clip(PiShapes.tag)
                                    .background(
                                        (if (paused) palette.warning else palette.accent)
                                            .copy(alpha = if (isDark) 0.22f else 0.13f),
                                    )
                                    .piClickable(
                                        pressedScale = PiMotion.pressScale,
                                        haptic = PiHaptic.Tick,
                                        onClick = { HeadlessBrowserEngine.setUserTakeover(!paused) },
                                    )
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                            ) {
                                Text(
                                    text = if (paused) tr("交还 AI", "Hand back") else tr("接管", "Take over"),
                                    style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                                    color = if (paused) palette.warning else palette.accent,
                                    maxLines = 1,
                                )
                            }
                        }

                        // Expand to Full-Screen (zero reload).
                        FloatingHeaderIconButton(
                            icon = PiIcons.Fullscreen,
                            contentDescription = tr("全屏显示", "Expand full screen"),
                            onClick = onExpandFullScreen,
                        )

                        // Minimize to top pill.
                        FloatingHeaderIconButton(
                            icon = PiIcons.Remove,
                            contentDescription = tr("收起到顶栏", "Minimize"),
                            onClick = onMinimize,
                        )
                    }

                    // Thin load progress bar.
                    val animatedProgress by animateFloatAsState(
                        targetValue = if (activeTab?.loading == true) (activeTab.progress / 100f).coerceIn(0.08f, 1f) else 0f,
                        animationSpec = PiMotion.tweenQuick(),
                        label = "browser-float-progress",
                    )
                    Box(modifier = Modifier.fillMaxWidth().height(1.5.dp)) {
                        if (animatedProgress > 0.01f) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(animatedProgress)
                                    .height(1.5.dp)
                                    .background(palette.accent),
                            )
                        } else {
                            PiHairline()
                        }
                    }
                }

                // -------------------------------- Collapsible Floating Tab Strip ----
                AnimatedVisibility(
                    visible = tabStripExpanded && uiState.sessions.isNotEmpty(),
                    enter = expandVertically(PiMotion.quick()) + fadeIn(PiMotion.tweenFast()),
                    exit = shrinkVertically(PiMotion.quick()) + fadeOut(PiMotion.tweenFast()),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceContainer)
                            .padding(top = 5.dp),
                    ) {
                        BrowserTabStrip(
                            tabs = uiState.sessions,
                            activeTabId = activeTab?.id,
                            blankTabActive = uiState.blankTabActive,
                            onSelect = {
                                HeadlessBrowserEngine.selectOverlaySession(it)
                                onTabStripExpandedChange(false)
                            },
                            onClose = { HeadlessBrowserEngine.closeSessionFromUser(it) },
                            onNewTab = {
                                HeadlessBrowserEngine.startNewBlankTab()
                                onTabStripExpandedChange(false)
                                runCatching { urlFocusRequester.requestFocus() }
                            },
                        )
                    }
                }

                // -------------------------------- Contextual Mini Banner ----
                AnimatedVisibility(
                    visible = pendingReq != null || clearedNotice || uiState.userTakeover || (uiState.agentActionLabel != null && pendingReq == null),
                    enter = expandVertically(PiMotion.quick()) + fadeIn(PiMotion.tweenFast()),
                    exit = shrinkVertically(PiMotion.quick()) + fadeOut(PiMotion.tweenFast()),
                ) {
                    when {
                        pendingReq != null -> Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(palette.accent.copy(alpha = if (isDark) 0.16f else 0.09f))
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = PiIcons.Sparkles,
                                contentDescription = null,
                                modifier = Modifier.padding(top = 1.dp).size(13.dp),
                                tint = palette.accent,
                            )
                            Text(
                                text = pendingReq.reason,
                                style = PiType.label,
                                color = palette.text,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        clearedNotice -> Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(palette.success.copy(alpha = if (isDark) 0.16f else 0.10f))
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = PiIcons.Check,
                                contentDescription = null,
                                modifier = Modifier.size(12.dp),
                                tint = palette.success,
                            )
                            Text(
                                text = tr("已清除登录态与站点数据", "Cleared cookies & site data"),
                                style = PiType.label,
                                color = palette.success,
                                maxLines = 1,
                            )
                        }
                        uiState.userTakeover -> Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(palette.warning.copy(alpha = if (isDark) 0.16f else 0.09f))
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = PiIcons.Pause,
                                contentDescription = null,
                                modifier = Modifier.size(12.dp),
                                tint = palette.warning,
                            )
                            Text(
                                text = tr("你已接管页面 · AI 已暂停", "You're in control · AI paused"),
                                style = PiType.label,
                                color = palette.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        uiState.agentActionLabel != null -> Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(palette.accent.copy(alpha = if (isDark) 0.13f else 0.06f))
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = uiState.agentActionLabel,
                                style = PiType.label,
                                color = palette.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                // -------------------------------- Live WebView / Start Surface ----
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.background),
                ) {
                    if (activeTab != null) {
                        webViewSlot()
                    } else {
                        BrowserStartSurface(
                            compact = true,
                            onQuickNavigate = { url -> onSubmitUrl(url) },
                            onFocusUrl = { runCatching { urlFocusRequester.requestFocus() } },
                        )
                    }
                }

                // -------------------------------- Download Status Banner ----
                AnimatedVisibility(
                    visible = uiState.latestDownload != null,
                    enter = expandVertically(PiMotion.quick()) + fadeIn(PiMotion.tweenFast()),
                    exit = shrinkVertically(PiMotion.quick()) + fadeOut(PiMotion.tweenFast()),
                ) {
                    uiState.latestDownload?.let { notice ->
                        BrowserDownloadBanner(
                            notice = notice,
                            compact = true,
                            onOpen = { HeadlessBrowserEngine.openLatestDownload(context) },
                            onShare = { HeadlessBrowserEngine.shareLatestDownload(context) },
                            onCancel = { HeadlessBrowserEngine.cancelDownload(notice.id) },
                            onExportToPublic = {
                                scope.launch(Dispatchers.IO) {
                                    HeadlessBrowserEngine.exportDownloadToPublic(context, notice.id)
                                }
                            },
                            onDismiss = { HeadlessBrowserEngine.dismissDownloadNotice() },
                        )
                    }
                }

                // -------------------------------- Compact Floating Footer + Resize Grip ----
                PiHairline()
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceContainer),
                ) {
                    if (pendingReq != null) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 10.dp, end = 34.dp, top = 7.dp, bottom = 7.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(34.dp)
                                    .piInteractiveSurface(
                                        depth = PiDepth.Flat,
                                        shape = PiShapes.button,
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
                                    style = PiType.caption.copy(fontWeight = FontWeight.Medium),
                                    color = palette.muted,
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(34.dp)
                                    .piInteractiveSurface(
                                        depth = PiDepth.Card,
                                        shape = PiShapes.button,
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
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        imageVector = PiIcons.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp),
                                        tint = Color.White,
                                    )
                                    Text(
                                        text = tr("完成并交还", "Done"),
                                        style = PiType.caption.copy(fontWeight = FontWeight.SemiBold),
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
                                .height(36.dp)
                                .padding(start = 4.dp, end = 34.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceEvenly,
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
                                contentDescription = if (activeTab?.loading == true) tr("停止加载", "Stop") else tr("刷新", "Reload"),
                                enabled = activeTab != null,
                                onClick = { activeTab?.let { HeadlessBrowserEngine.reloadOrStop(it.id) } },
                            )
                            val isDesktop = activeTab?.desktopMode == true
                            Box(
                                modifier = Modifier
                                    .height(26.dp)
                                    .clip(PiShapes.tag)
                                    .background(
                                        if (activeTab != null && isDesktop) palette.accent.copy(alpha = if (isDark) 0.22f else 0.12f)
                                        else Color.Transparent,
                                    )
                                    .then(
                                        if (activeTab != null) {
                                            Modifier.piClickable(
                                                pressedScale = PiMotion.pressScaleStrong,
                                                haptic = PiHaptic.Tick,
                                                onClick = { HeadlessBrowserEngine.toggleDesktopMode(context, activeTab.id) },
                                            )
                                        } else {
                                            Modifier
                                        },
                                    )
                                    .padding(horizontal = 7.dp),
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
                            if (uiState.sessions.size > 1) {
                                Box(
                                    modifier = Modifier
                                        .size(22.dp)
                                        .clip(PiShapes.tag)
                                        .border(
                                            width = 1.4.dp,
                                            color = if (tabStripExpanded) palette.accent else palette.text.copy(alpha = 0.72f),
                                            shape = PiShapes.tag,
                                        )
                                        .piClickable(
                                            pressedScale = PiMotion.pressScaleStrong,
                                            haptic = PiHaptic.Tick,
                                            onClick = { onTabStripExpandedChange(!tabStripExpanded) },
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "${uiState.sessions.size}",
                                        style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                                        color = if (tabStripExpanded) palette.accent else palette.text.copy(alpha = 0.84f),
                                        maxLines = 1,
                                    )
                                }
                            }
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
                                    uiState = uiState,
                                    activeTab = activeTab,
                                    onCleared = onClearedNotice,
                                )
                            }
                        }
                    }

                    // Bottom-right diagonal resize corner grip (32×32dp touch target).
                    val gripColor = palette.dim.copy(alpha = if (isDark) 0.56f else 0.48f)
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .size(32.dp)
                            .pointerInput(Unit) {
                                detectDragGestures { change, dragAmount ->
                                    change.consume()
                                    val nextW = (currentEffW + dragAmount.x / density.density)
                                        .coerceIn(currentMinW, currentMaxW)
                                    val nextH = (currentEffH + dragAmount.y / density.density)
                                        .coerceIn(currentMinH, currentMaxH)
                                    onResize(nextW, nextH)
                                }
                            },
                        contentAlignment = Alignment.BottomEnd,
                    ) {
                        Canvas(
                            modifier = Modifier
                                .padding(end = 6.dp, bottom = 6.dp)
                                .size(12.dp),
                        ) {
                            val stroke = 1.6.dp.toPx()
                            drawLine(
                                color = gripColor,
                                start = Offset(size.width * 0.2f, size.height),
                                end = Offset(size.width, size.height * 0.2f),
                                strokeWidth = stroke,
                                cap = StrokeCap.Round,
                            )
                            drawLine(
                                color = gripColor,
                                start = Offset(size.width * 0.62f, size.height),
                                end = Offset(size.width, size.height * 0.62f),
                                strokeWidth = stroke,
                                cap = StrokeCap.Round,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FullScreenBrowserOverlay(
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
    clearedNotice: Boolean,
    onClearedNotice: () -> Unit,
    onSubmitUrl: (String) -> Unit,
    onShrinkToFloating: () -> Unit,
    onMinimize: () -> Unit,
    webViewSlot: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark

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
                            .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        val isHttps = activeTab?.url?.startsWith("https://", ignoreCase = true) == true
                        val displayHost = remember(activeTab?.url) { extractBrowserDisplayHost(activeTab?.url) }
                        val barShape = CircleShape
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
                                BrowserOmniboxField(
                                    urlDraft = urlDraft,
                                    displayHost = displayHost,
                                    urlFocused = urlFocused,
                                    onUrlDraftChange = onUrlDraftChange,
                                    onUrlFocusChange = onUrlFocusChange,
                                    onSubmitUrl = onSubmitUrl,
                                    focusRequester = urlFocusRequester,
                                    textStyle = PiType.body,
                                    accentColor = palette.accent,
                                    textColor = palette.text,
                                    placeholderColor = palette.dim,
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

                        // One-tap shrink back to draggable Floating Window (zero reload).
                        BrowserTopIconButton(
                            icon = PiIcons.Compress,
                            contentDescription = tr("缩成悬浮窗", "Shrink to floating window"),
                            onClick = onShrinkToFloating,
                        )

                        // Overflow actions menu.
                        Box {
                            BrowserTopIconButton(
                                icon = PiIcons.MoreHorizontal,
                                contentDescription = tr("更多选项", "More options"),
                                onClick = { onMenuExpandedChange(true) },
                            )
                            BrowserOverflowMenu(
                                expanded = menuExpanded,
                                onDismiss = { onMenuExpandedChange(false) },
                                uiState = uiState,
                                activeTab = activeTab,
                                onCleared = onClearedNotice,
                            )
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
                            onSelect = { HeadlessBrowserEngine.selectOverlaySession(it) },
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
                        animationSpec = PiMotion.tweenQuick(),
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
                            PiHairline()
                        }
                    }
                }
            }

            // ---------------------------------------- Contextual Status Bar ----
            AnimatedVisibility(
                visible = pendingReq != null || uiState.agentActionLabel != null || uiState.agentRecentlyActive || uiState.userTakeover || clearedNotice,
                enter = expandVertically(PiMotion.gentle()) + fadeIn(PiMotion.tweenQuick()),
                exit = shrinkVertically(PiMotion.quick()) + fadeOut(PiMotion.tweenFast()),
            ) {
                BrowserStatusStrip(
                    pendingReq = pendingReq,
                    agentActionLabel = uiState.agentActionLabel,
                    agentRecentlyActive = uiState.agentRecentlyActive,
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
                    webViewSlot()
                } else {
                    BrowserStartSurface(
                        compact = false,
                        onQuickNavigate = { url -> onSubmitUrl(url) },
                        onFocusUrl = { runCatching { urlFocusRequester.requestFocus() } },
                    )
                }
            }

            // ---------------------------------------- Download Status Banner ----
            AnimatedVisibility(
                visible = uiState.latestDownload != null,
                enter = expandVertically(PiMotion.quick()) + fadeIn(PiMotion.tweenFast()),
                exit = shrinkVertically(PiMotion.quick()) + fadeOut(PiMotion.tweenFast()),
            ) {
                uiState.latestDownload?.let { notice ->
                    BrowserDownloadBanner(
                        notice = notice,
                        compact = false,
                        onOpen = { HeadlessBrowserEngine.openLatestDownload(context) },
                        onShare = { HeadlessBrowserEngine.shareLatestDownload(context) },
                        onCancel = { HeadlessBrowserEngine.cancelDownload(notice.id) },
                        onExportToPublic = {
                            scope.launch(Dispatchers.IO) {
                                HeadlessBrowserEngine.exportDownloadToPublic(context, notice.id)
                            }
                        },
                        onDismiss = { HeadlessBrowserEngine.dismissDownloadNotice() },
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
                    PiHairline()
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
                                        shape = PiShapes.button,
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
                                        shape = PiShapes.button,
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
                                        text = tr("完成并交还 AI", "Done · Hand back"),
                                        style = PiType.rowTitle.copy(fontWeight = FontWeight.SemiBold),
                                        color = Color.White,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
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

                            val isDesktop = activeTab?.desktopMode == true
                            BrowserDockSlot(
                                modifier = Modifier.weight(1f),
                                enabled = activeTab != null,
                                onClick = { activeTab?.let { HeadlessBrowserEngine.toggleDesktopMode(context, it.id) } },
                            ) {
                                Box(
                                    modifier = Modifier
                                        .clip(PiShapes.tag)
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

                            val tabCount = uiState.sessions.size
                            BrowserDockSlot(
                                modifier = Modifier.weight(1f),
                                enabled = true,
                                onClick = {
                                    if (tabCount == 0) {
                                        runCatching { urlFocusRequester.requestFocus() }
                                    } else {
                                        onTabStripExpandedChange(!tabStripExpanded)
                                    }
                                },
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(22.dp)
                                        .clip(PiShapes.tag)
                                        .border(
                                            width = 1.5.dp,
                                            color = if (tabStripExpanded) palette.accent else palette.text.copy(alpha = 0.72f),
                                            shape = PiShapes.tag,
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

                            BrowserDockSlot(
                                modifier = Modifier.weight(1.25f),
                                enabled = true,
                                onClick = onMinimize,
                            ) {
                                Row(
                                    modifier = Modifier
                                        .height(34.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                        .border(
                                            width = PiSpacing.hairlineThin,
                                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.45f else 0.7f),
                                            shape = CircleShape,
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
private fun BrowserOverflowMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    uiState: BrowserUiState,
    activeTab: BrowserTabSummary?,
    onCleared: () -> Unit,
) {
    val context = LocalContext.current
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
    ) {
        if (uiState.sessions.size < HeadlessBrowserEngine.MAX_SESSIONS) {
            DropdownMenuItem(
                text = { Text(tr("新建标签页", "New tab"), style = PiType.body) },
                leadingIcon = {
                    Icon(PiIcons.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                },
                onClick = {
                    onDismiss()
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
                    onDismiss()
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
                        onDismiss()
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
                    onDismiss()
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
                onDismiss()
                HeadlessBrowserEngine.clearPersistentBrowsingData(context)
                onCleared()
            },
        )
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
            val shape = PiShapes.chip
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
        if (tabs.size < HeadlessBrowserEngine.MAX_SESSIONS) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(PiShapes.chip)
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
    agentRecentlyActive: Boolean,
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
                    text = tr("你已接管页面 · AI 已暂停", "You're in control · AI paused"),
                    modifier = Modifier.weight(1f),
                    style = PiType.caption,
                    color = palette.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    modifier = Modifier
                        .clip(PiShapes.tag)
                        .background(palette.warning.copy(alpha = if (isDark) 0.22f else 0.14f))
                        .piClickable(
                            pressedScale = PiMotion.pressScale,
                            haptic = PiHaptic.Tick,
                            onClick = { onToggleTakeover(false) },
                        )
                        .padding(horizontal = 9.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = tr("交还 AI", "Hand back"),
                        style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                        color = palette.warning,
                    )
                }
            }
        }
        agentActionLabel != null || agentRecentlyActive -> {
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
                        .background(if (agentActionLabel != null) palette.accent else palette.success),
                )
                Text(
                    text = agentActionLabel ?: tr("AI 正在操作会话中", "AI active in this session"),
                    modifier = Modifier.weight(1f),
                    style = PiType.caption.copy(fontWeight = FontWeight.Medium),
                    color = palette.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    modifier = Modifier
                        .clip(PiShapes.tag)
                        .background(palette.accent.copy(alpha = if (isDark) 0.22f else 0.12f))
                        .piClickable(
                            pressedScale = PiMotion.pressScale,
                            haptic = PiHaptic.Tick,
                            onClick = { onToggleTakeover(true) },
                        )
                        .padding(horizontal = 9.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = tr("接管页面", "Take over"),
                        style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                        color = palette.accent,
                    )
                }
            }
        }
    }
}

@Composable
private fun BrowserDownloadBanner(
    notice: BrowserDownloadNotice,
    compact: Boolean,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onCancel: () -> Unit,
    onExportToPublic: () -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = PiTheme.palette
    val isDark = PiTheme.isDark
    val isFailed = notice.status == "failed"
    val isCancelled = notice.status == "cancelled"
    val isDone = notice.status == "completed"
    val isDownloading = notice.status == "downloading"
    val accent = when {
        isFailed -> palette.error
        isCancelled -> palette.muted
        isDone -> palette.success
        else -> palette.accent
    }
    val sizeText = remember(notice.bytes) { formatBrowserDownloadBytes(notice.bytes) }
    val totalText = remember(notice.totalBytes) { formatBrowserDownloadBytes(notice.totalBytes) }
    val speedText = remember(notice.speedBytesPerSec) {
        if (notice.speedBytesPerSec > 0L) "${formatBrowserDownloadBytes(notice.speedBytesPerSec)}/s" else ""
    }
    val subtitle = when {
        isFailed -> notice.error?.take(72) ?: tr("下载失败", "Download failed")
        isCancelled -> tr("已取消下载", "Download cancelled")
        isDone -> listOfNotNull(
            sizeText.takeIf { it.isNotEmpty() },
            if (notice.exportedToPublic) tr("已存至系统下载", "Saved to Download") else notice.targetLabel.takeIf { it.isNotBlank() },
        ).joinToString(" · ")
        else -> {
            val progressPart = when {
                notice.progressPercent in 0..100 && sizeText.isNotEmpty() && totalText.isNotEmpty() ->
                    "$sizeText / $totalText (${notice.progressPercent}%)"
                sizeText.isNotEmpty() -> sizeText
                else -> tr("正在下载…", "Downloading…")
            }
            listOfNotNull(
                progressPart.takeIf { it.isNotEmpty() },
                speedText.takeIf { it.isNotEmpty() },
            ).joinToString(" · ")
        }
    }
    val animatedDlProgress by animateFloatAsState(
        targetValue = if (isDownloading && notice.progressPercent in 0..100) {
            (notice.progressPercent / 100f).coerceIn(0.03f, 1f)
        } else {
            0f
        },
        animationSpec = PiMotion.tweenQuick(),
        label = "browser-download-progress",
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(accent.copy(alpha = if (isDark) 0.14f else 0.08f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = if (compact) 10.dp else 14.dp, vertical = if (compact) 6.dp else 8.dp),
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
                modifier = Modifier.size(if (compact) 14.dp else 16.dp),
                tint = accent,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = notice.filename,
                    style = (if (compact) PiType.label else PiType.caption).copy(fontWeight = FontWeight.Medium),
                    color = palette.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotEmpty()) {
                    Text(
                        text = subtitle,
                        style = PiType.label,
                        color = if (isFailed) palette.error else palette.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (isDownloading) {
                Box(
                    modifier = Modifier
                        .clip(PiShapes.tag)
                        .background(palette.error.copy(alpha = if (isDark) 0.20f else 0.12f))
                        .piClickable(
                            pressedScale = PiMotion.pressScale,
                            haptic = PiHaptic.Tick,
                            onClick = onCancel,
                        )
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = tr("取消", "Cancel"),
                        style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                        color = palette.error,
                        maxLines = 1,
                    )
                }
            }
            if (isDone && (notice.contentUri != null || notice.hostPath != null)) {
                if (!notice.exportedToPublic && notice.hostPath != null) {
                    Box(
                        modifier = Modifier
                            .clip(PiShapes.tag)
                            .background(palette.accent.copy(alpha = if (isDark) 0.20f else 0.12f))
                            .piClickable(
                                pressedScale = PiMotion.pressScale,
                                haptic = PiHaptic.Tick,
                                onClick = onExportToPublic,
                            )
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = if (compact) tr("导出", "Save") else tr("存到下载", "Save"),
                            style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                            color = palette.accent,
                            maxLines = 1,
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .clip(PiShapes.tag)
                        .background(accent.copy(alpha = if (isDark) 0.22f else 0.14f))
                        .piClickable(
                            pressedScale = PiMotion.pressScale,
                            haptic = PiHaptic.Tick,
                            onClick = onOpen,
                        )
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = tr("打开", "Open"),
                        style = PiType.label.copy(fontWeight = FontWeight.SemiBold),
                        color = accent,
                        maxLines = 1,
                    )
                }
                if (!compact) {
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .piClickable(
                                pressedScale = PiMotion.pressScaleStrong,
                                haptic = PiHaptic.Tick,
                                onClick = onShare,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = PiIcons.Share,
                            contentDescription = tr("分享文件", "Share file"),
                            modifier = Modifier.size(14.dp),
                            tint = palette.muted,
                        )
                    }
                }
            }
            if (!isDownloading) {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .piClickable(
                            pressedScale = PiMotion.pressScaleStrong,
                            haptic = PiHaptic.Tick,
                            onClick = onDismiss,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = PiIcons.Close,
                        contentDescription = tr("关闭提示", "Dismiss"),
                        modifier = Modifier.size(13.dp),
                        tint = palette.dim,
                    )
                }
            }
        }
        if (isDownloading && animatedDlProgress > 0.01f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp)
                    .background(accent.copy(alpha = 0.16f)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(animatedDlProgress)
                        .height(2.dp)
                        .background(accent),
                )
            }
        }
    }
}

private fun formatBrowserDownloadBytes(bytes: Long): String = when {
    bytes <= 0L -> ""
    bytes < 1024L -> "${bytes} B"
    bytes < 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    else -> String.format(java.util.Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
}

private data class BrowserQuickSite(
    val title: String,
    val monogram: String,
    val url: String,
)

@Composable
private fun BrowserStartSurface(
    compact: Boolean,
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
            .padding(horizontal = if (compact) 16.dp else 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (!compact) {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(PiShapes.fab)
                    .background(palette.accent.copy(alpha = if (isDark) 0.18f else 0.10f))
                    .border(
                        width = PiSpacing.hairlineThin,
                        color = palette.accent.copy(alpha = if (isDark) 0.34f else 0.24f),
                        shape = PiShapes.fab,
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
        }
        Text(
            text = tr("内置浏览器", "Built-in Browser"),
            style = (if (compact) PiType.rowTitle else PiType.title).copy(fontWeight = FontWeight.SemiBold),
            color = palette.text,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = tr(
                "直接访问或登录网站，AI 可接着操作当前页面",
                "Browse or sign in here; AI can continue on this page",
            ),
            style = PiType.label,
            color = palette.muted,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(if (compact) 14.dp else 22.dp))

        val searchShape = if (compact) PiShapes.control else PiShapes.field
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(if (compact) 38.dp else 46.dp)
                .clip(searchShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .border(
                    width = PiSpacing.hairlineThin,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.5f else 0.72f),
                    shape = searchShape,
                )
                .piClickable(
                    pressedScale = PiMotion.pressScaleSubtle,
                    haptic = PiHaptic.Tick,
                    onClick = onFocusUrl,
                )
                .padding(horizontal = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = PiIcons.Search,
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                tint = palette.dim,
            )
            Text(
                text = tr("搜索或输入网址…", "Search or enter URL…"),
                style = if (compact) PiType.caption else PiType.body,
                color = palette.dim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(Modifier.height(if (compact) 14.dp else 20.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 10.dp),
        ) {
            for (site in quickSites) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(PiShapes.cardInner)
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .border(
                            width = PiSpacing.hairlineThin,
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.42f else 0.6f),
                            shape = PiShapes.cardInner,
                        )
                        .piClickable(
                            pressedScale = PiMotion.pressScale,
                            haptic = PiHaptic.Tick,
                            onClick = { onQuickNavigate(site.url) },
                        )
                        .padding(vertical = if (compact) 9.dp else 12.dp, horizontal = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(if (compact) 28.dp else 34.dp)
                            .clip(PiShapes.tag)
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
private fun FloatingHeaderIconButton(
    icon: ImageVector,
    contentDescription: String,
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
            tint = palette.text.copy(alpha = 0.82f),
        )
    }
}

@Composable
private fun FloatingFooterIconButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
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
            tint = if (enabled) palette.text.copy(alpha = 0.82f) else palette.dim.copy(alpha = 0.34f),
        )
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

@Composable
private fun BrowserOmniboxField(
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
    LaunchedEffect(shownText) {
        if (fieldState.text.toString() != shownText) {
            fieldState.setTextAndPlaceCursorAtEnd(shownText)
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

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
