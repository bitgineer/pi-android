package app.pi.ui

import app.pi.ui.components.piTrackRecess
import app.pi.ui.components.piThumbShadow
import app.pi.ui.components.piSurfaceSpecularRim
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.layout.layout
import androidx.compose.runtime.mutableStateMapOf
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.ReportDrawnWhen
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import app.pi.ui.components.PiIcon
import app.pi.ui.components.PiIconSize
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiType
import app.pi.ui.components.piPressScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import app.pi.R
import app.pi.i18n.piStr
import app.pi.i18n.tr
import app.pi.ui.components.PiDialog
import app.pi.ui.components.PiDialogAction
import app.pi.ui.components.PiDialogActions
import app.pi.ui.components.PiDialogBody
import app.pi.ui.components.PiDialogTitle
import app.pi.ui.components.PiTactile
import app.pi.ui.extension.ExtensionUiHost
import app.pi.ui.screens.ChatScreen
import app.pi.ui.screens.ProjectScreen
import app.pi.ui.screens.SessionsScreen
import app.pi.ui.screens.SessionsView
import app.pi.ui.screens.TerminalScreen
import app.pi.ui.settings.PiSettingsStack
import app.pi.ui.theme.LocalPiSharedKey
import app.pi.ui.theme.LocalPiSharedScope
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiPanes
import app.pi.ui.theme.PiSharedScope
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.PiWidthClass
import app.pi.ui.theme.piSharedBounds
import app.pi.ui.theme.piWidthClass
import app.pi.ui.theme.StateTone
import app.pi.ui.theme.engineStateTone
import app.pi.ui.theme.stateToneColor
import app.pi.ui.theme.PiNavTransition
import app.pi.ui.theme.piPredictiveBackTransform
import app.pi.ui.theme.rememberPiPredictiveBackState
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.scene.SinglePaneSceneStrategy
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import androidx.navigation3.ui.NavDisplay
import app.pi.ui.navigation.PiRoute
import app.pi.ui.navigation.ChatRouteViewModel
import app.pi.ui.navigation.PiTwoPaneSceneStrategy
import app.pi.ui.navigation.SettingsRouteViewModel
import app.pi.ui.navigation.WorkbenchRouteViewModel
import app.pi.ui.navigation.navigateSingleTop
import app.pi.ui.navigation.popToRoot
import app.pi.ui.navigation.rememberPiTwoPaneSceneStrategy

/**
 * Which of the two views the session overlay opens on.
 *
 * `NavRequest.SessionTree` (pi's `/tree`, and the branch-summary row's tap) has to
 * land on the tree rather than on the list — a command that says 树 must not make the
 * user tap a segmented control to reach it. It is a *preference* rather than a
 * separate overlay because there is only one overlay; see
 * [PiSessionViewModel.overlay] for the one owner of it.
 */

/**
 * `rememberSaveable` cannot persist an enum (it is neither a `Bundle` value nor
 * `Serializable`), so the shown overlay is stored as its ordinal and mapped back.
 * Out-of-range values land on `null` rather than throwing: a restored state from a
 * build whose overlay set was smaller must not crash the launch.
 */

/**
 * The bottom inset assumed while an overlay covers the screen, when the
 * `Scaffold` reports none.
 *
 * 底栏拆掉之后 `Scaffold` 的底距是系统导航条 inset（手势条约 24、三键约 48），
 * 覆盖层画在 scaffold 的内容盒里、不替换它，所以那个数永远不为零。这个常数只是
 * 「再也报告不出来」时的兜底：那一下 snackbar 会落到系统导航条下面，看不见。
 * 取 32 是手势条 inset 加同一处 8dp 的呼吸 —— 三键导航下略高一点，但看得见。
 */
private val OVERLAY_SNACKBAR_INSET = 32.dp

// ------------------------------------------------------------------ the top bar
//
// v2's `TopBar` (`design-demos/direction-b-v2.html:489`), value for value: 48 high
// on the dim surface with a 1px bottom rule, 14 horizontal, a 17/600 title with an
// optional 12 meta line under it, a 32x32 radius-8 press box for the back chevron
// (an 18 glyph), and 30x30 press boxes with 17 glyphs for the actions.
//
// Hand-drawn rather than `material3.TopAppBar` because none of the three values M3
// fixes can be reached through it without a fight: its height is
// `TopAppBarExpandedHeight` (64, and the `expandedHeight` parameter is the only way
// out), its container is `surface` rather than the board's `surfaceDim`, it draws no
// bottom rule at all, and its `navigationIcon`/`actions` slots wrap every child in a
// 48dp `IconButton` with a 24dp glyph — visibly larger than the board's 32/18 and
// 30/17 boxes. Every screen in this half goes through this one function instead, so
// the chrome cannot drift screen by screen.

/** 所有屏共用的统一顶栏规格：56dp 高，44dp 圆形热区 / 22dp 字形，与 ChatTopBar 完全一致。 */
private val TOP_BAR_HEIGHT = 56.dp
private val TOP_BAR_INSET_START_PLAIN = 14.dp
private val TOP_BAR_INSET_START_NAV = 6.dp
private val TOP_BAR_INSET_END = 8.dp
private val TOP_BAR_GAP = 6.dp
private val TOP_BAR_ACTION_GAP = 2.dp
private val TOP_BAR_ICON_BOX = 44.dp
private val TOP_BAR_ICON_SHAPE = CircleShape

/**
 * 共享引擎呼吸状态点（对话顶栏等处共用）。
 * 仅在 Warning（工作中 / 启动中）时启动动画，且只在 graphicsLayer 绘制阶段读取，零重组开销。
 */
@Composable
fun PiEngineStatusDot(statusLabel: String, modifier: Modifier = Modifier) {
    val palette = PiTheme.palette
    val tone = engineStateTone(statusLabel)
    val dotColor = stateToneColor(tone, palette)
    val isActiveWork = tone == StateTone.Warning
    val dotAlpha: androidx.compose.runtime.State<Float>? = if (isActiveWork) {
        rememberInfiniteTransition(label = "engine-dot").animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(750), RepeatMode.Reverse),
            label = "engine-dot-alpha",
        )
    } else {
        null
    }
    val engineDesc = tr("引擎：$statusLabel", "Engine: $statusLabel")
    Box(
        modifier = modifier
            .size(PiSpacing.chatTopBarStatusDot)
            .graphicsLayer { alpha = dotAlpha?.value ?: 1f }
            .clip(CircleShape)
            .background(dotColor)
            .semantics { contentDescription = engineDesc },
    )
}

/**
 * 全 App 统一顶栏：56dp 高、页面同色背景、44dp/22dp 圆形图标按钮、可选副标题 / 自定义标题槽、
 * 可选滚动底部分隔发丝线（与 [app.pi.ui.screens.ChatTopBar] 几何完全一致）。
 */
@Composable
fun PiTopBar(
    title: String = "",
    modifier: Modifier = Modifier,
    statusLabel: String? = null,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    navigationIcon: ImageVector = PiIcons.ArrowBack,
    navigationContentDescription: String? = null,
    scrolled: Boolean = false,
    titleContent: (@Composable RowScope.() -> Unit)? = null,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    val palette = PiTheme.palette
    val hairlineAlpha = androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (scrolled) 0.55f else 0f,
        animationSpec = PiMotion.tweenQuick(),
        label = "topbar-hairline",
    )
    Column(
        modifier
            .fillMaxWidth()
            .background(palette.pageBg)
            .drawBehind {
                val a = hairlineAlpha.value
                if (a > 0.005f) {
                    val strokePx = PiSpacing.hairlineThin.toPx()
                    drawLine(
                        color = palette.borderMuted.copy(alpha = a),
                        start = Offset(0f, size.height - strokePx / 2f),
                        end = Offset(size.width, size.height - strokePx / 2f),
                        strokeWidth = strokePx,
                    )
                }
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(TOP_BAR_HEIGHT)
                .padding(
                    start = if (onBack != null) TOP_BAR_INSET_START_NAV else TOP_BAR_INSET_START_PLAIN,
                    end = if (actions != null) TOP_BAR_INSET_END else TOP_BAR_INSET_START_PLAIN,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(TOP_BAR_GAP),
        ) {
            if (onBack != null) {
                val backLabel = navigationContentDescription ?: piStr(R.string.nav_back)
                PiTopBarIcon(
                    onClick = onBack,
                    contentDescription = backLabel,
                    icon = navigationIcon,
                )
            }
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (titleContent != null) {
                    titleContent()
                } else {
                    if (statusLabel != null) {
                        PiEngineStatusDot(statusLabel = statusLabel)
                        Spacer(Modifier.width(8.dp))
                    }
                    Column(modifier = Modifier.weight(1f, fill = false)) {
                        // The top bar's title is the natural shared element: it is the one
                        // thing that exists in both states of a list → detail transition, and
                        // it is what the eye is tracking. The scopes and the key come from the
                        // navigation layer, so every screen gets this without being told which
                        // route it is; a layout that cannot host a shared element (a wide
                        // two-pane window, a sheet, a dialog) provides `null` and the title is
                        // simply drawn.
                        val sharedScope = LocalPiSharedScope.current
                        val sharedKey = LocalPiSharedKey.current
                        Text(
                            title,
                            modifier = (if (sharedScope != null && sharedKey != null) {
                                with(sharedScope.shared) {
                                    piSharedBounds(sharedKey, sharedScope.visibility)
                                }
                            } else {
                                Modifier
                            }).semantics { heading() },
                            style = PiType.topBarTitle,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!subtitle.isNullOrBlank()) {
                            Text(
                                subtitle,
                                style = PiTheme.text.meta,
                                color = palette.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            if (actions != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(TOP_BAR_ACTION_GAP),
                    content = actions,
                )
            }
        }
    }
}

/**
 * 统一顶栏图标按钮：44dp 圆形热区 / 22dp 字形，支持高亮态（搜索打开等场景）。
 */
@Composable
fun PiTopBarIcon(
    onClick: () -> Unit,
    contentDescription: String,
    icon: ImageVector,
    highlighted: Boolean = false,
) {
    val accent = PiTheme.palette.accent
    val bg by animateColorAsState(
        targetValue = if (highlighted) accent.copy(alpha = 0.14f) else Color.Transparent,
        animationSpec = PiMotion.tweenQuick(),
        label = "topbar-icon-bg",
    )
    val view = LocalView.current
    val iconInteraction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .piPressScale(iconInteraction, pressedScale = 0.90f)
            .size(TOP_BAR_ICON_BOX)
            .clip(TOP_BAR_ICON_SHAPE)
            .background(bg)
            .clickable(
                interactionSource = iconInteraction,
                indication = LocalIndication.current,
                onClickLabel = contentDescription,
                onClick = {
                    PiTactile.tick(view)
                    onClick()
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        PiIcon(
            icon,
            size = PiIconSize.Tile,
            tint = if (highlighted) accent else MaterialTheme.colorScheme.onSurface,
            contentDescription = contentDescription,
        )
    }
}

/**
 * 统一分段切换控件：支持等宽铺满（`fillWidth`）、平滑色变与真正的禁用态（`disabledIndices`）。
 */
@Composable
fun PiSeg(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    disabledIndices: Set<Int> = emptySet(),
    fillWidth: Boolean = false,
) {
    val view = LocalView.current
    val isDark = PiTheme.isDark
    val segSpring = PiMotion.quick<Color>()
    val trackBg = if (isDark) {
        MaterialTheme.colorScheme.surfaceContainerLow
    } else {
        MaterialTheme.colorScheme.surfaceContainer
    }
    val activeBg = if (isDark) {
        MaterialTheme.colorScheme.surfaceContainerHighest
    } else {
        Color.White
    }
    val trackBorder = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.55f else 0.72f)
    val activeBorder = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.72f else 0.85f)

    // Keyed by index so out-of-order layout callbacks never corrupt bounds,
    // snap on first measurement so the thumb never flies in from (0, 0), and
    // place purely in the layout phase so animation causes zero recomposition.
    val itemBounds = remember(options.size) { mutableStateMapOf<Int, SegBounds>() }
    val target = itemBounds[selectedIndex]
    val thumbX = remember(options.size) { Animatable(0f) }
    val thumbY = remember(options.size) { Animatable(0f) }
    val thumbW = remember(options.size) { Animatable(0f) }
    val thumbH = remember(options.size) { Animatable(0f) }
    var thumbReady by remember(options.size) { mutableStateOf(false) }

    LaunchedEffect(target) {
        val t = target ?: return@LaunchedEffect
        if (!thumbReady) {
            thumbX.snapTo(t.x)
            thumbY.snapTo(t.y)
            thumbW.snapTo(t.width)
            thumbH.snapTo(t.height)
            thumbReady = true
        } else {
            val spec = PiMotion.snap<Float>()
            launch { thumbX.animateTo(t.x, spec) }
            launch { thumbY.animateTo(t.y, spec) }
            launch { thumbW.animateTo(t.width, spec) }
            launch { thumbH.animateTo(t.height, spec) }
        }
    }

    Box(
        modifier = modifier
            .then(if (fillWidth) Modifier.fillMaxWidth() else Modifier)
            .background(trackBg, SEG_SHAPE)
            .piTrackRecess(SEG_SHAPE, isDark)
            .border(PiSpacing.hairlineThin, trackBorder, SEG_SHAPE)
            .padding(SEG_PADDING),
    ) {
        if (thumbReady) {
            Box(
                Modifier
                    .layout { measurable, _ ->
                        val w = thumbW.value.roundToInt().coerceAtLeast(0)
                        val h = thumbH.value.roundToInt().coerceAtLeast(0)
                        val placeable = measurable.measure(Constraints.fixed(w, h))
                        layout(0, 0) {
                            placeable.place(
                                x = thumbX.value.roundToInt(),
                                y = thumbY.value.roundToInt(),
                            )
                        }
                    }
                    .piThumbShadow(SEG_ITEM_SHAPE, isDark)
                    .clip(SEG_ITEM_SHAPE)
                    .background(activeBg)
                    .piSurfaceSpecularRim(SEG_ITEM_SHAPE, isDark)
                    .border(PiSpacing.hairlineThin, activeBorder, SEG_ITEM_SHAPE),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(SEG_ITEM_GAP)) {
            options.forEachIndexed { index, label ->
                val selected = index == selectedIndex
                val enabled = index !in disabledIndices
                val interactionSource = remember { MutableInteractionSource() }
                val fg by animateColorAsState(
                    targetValue = when {
                        !enabled -> PiTheme.palette.dim
                        selected -> MaterialTheme.colorScheme.onSurface
                        else -> PiTheme.palette.muted
                    },
                    animationSpec = segSpring,
                    label = "seg-fg-$index",
                )
                Box(
                    modifier = Modifier
                        .then(if (fillWidth) Modifier.weight(1f) else Modifier)
                        .heightIn(min = SEG_ITEM_HEIGHT)
                        .graphicsLayer { alpha = if (enabled) 1f else 0.48f }
                        .onGloballyPositioned { coords ->
                            val bounds = SegBounds(
                                x = coords.positionInParent().x,
                                y = coords.positionInParent().y,
                                width = coords.size.width.toFloat(),
                                height = coords.size.height.toFloat(),
                            )
                            if (itemBounds[index] != bounds) {
                                itemBounds[index] = bounds
                            }
                        }
                        .clip(SEG_ITEM_SHAPE)
                        .clickable(
                            interactionSource = interactionSource,
                            indication = null,
                            enabled = enabled,
                            role = Role.Tab,
                        ) {
                            if (!selected) {
                                PiTactile.tick(view)
                                onSelect(index)
                            }
                        }
                        .padding(horizontal = SEG_ITEM_PADDING),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = PiType.chipLabel.copy(
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** One segmented item's measured box, in the track's coordinate space. */
private data class SegBounds(val x: Float, val y: Float, val width: Float, val height: Float)

private val SEG_SHAPE = app.pi.ui.theme.PiShapes.control
private val SEG_ITEM_SHAPE = app.pi.ui.theme.PiShapes.controlInner
private val SEG_PADDING = 3.dp
private val SEG_ITEM_GAP = 3.dp
private val SEG_ITEM_HEIGHT = 32.dp
private val SEG_ITEM_PADDING = 10.dp

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun PiRoot() {
    // The destination is saved by **name**, not by ordinal. The ordinal was safe
    // while the enum only grew, but this refactor removed values from the front
    // of it, and a restored `0` would then land on a different destination than
    // the one the user left (`会话` is gone, so an old `0` must not become `对话`
    // silently — it must become the start destination). A name that no longer
    // exists falls back to the start destination on its own.
    val backStack = rememberNavBackStack(PiRoute.Chat)
    val current = backStack.lastOrNull() as? PiRoute ?: PiRoute.Chat

    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val rootView = LocalView.current
    val density = LocalDensity.current
    // Compose 1.13 computedStateOf: zero-cache boolean predicate so 60/120Hz keyboard slide
    // frames never recompose the PiRoot tree or restart LaunchedEffect on every pixel delta.
    val imeInsets = WindowInsets.ime
    val imeVisible by remember(density) {
        computedStateOf { imeInsets.getBottom(density) > 0 }
    }
    var suppressStaleImePadding by remember { mutableStateOf(false) }
    LaunchedEffect(imeVisible) {
        if (!imeVisible && suppressStaleImePadding) {
            suppressStaleImePadding = false
        }
    }
    LaunchedEffect(suppressStaleImePadding) {
        if (suppressStaleImePadding) {
            delay(450L)
            suppressStaleImePadding = false
        }
    }
    val dismissIme: () -> Unit = {
        if (imeVisible) suppressStaleImePadding = true
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        rootView.windowToken?.let { token ->
            val imm = rootView.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(token, 0)
        }
    }
    val latestDismissIme by rememberUpdatedState(dismissIme)

    // 目的地之间的跳转 lambda，`remember` 一次定死 identity。
    //
    // 底栏拆掉之后，工作区/设置只剩两条门：会话页顶栏的图标，和对话页「⋯」菜单。
    // 两条门都要能跳，所以这两个 lambda 在这里定义、往里传，而不是在各个屏里现写 ——
    // 这些屏的参数按 `===` 比较（strong skipping），而这个组合每收到一次 `UiState`
    // 发布就重组一次（流式期间约 200ms），字面量 lambda 会让整屏跟着重算。
    val openChat: () -> Unit = remember(backStack) {
        {
            latestDismissIme()
            backStack.popToRoot(PiRoute.Chat)
        }
    }

    // The one overlay (the session list — with pi's `/tree` as its second view — and
    // the terminal) is **not** a destination: it belongs to whatever session is on
    // screen. It is owned by the ViewModel
    // (`PiSessionViewModel.overlay`), not by a value remembered here: `closeOverlay()`
    // must be final — "点叉就必须退出，不管你打断还是怎么的" — and a request that lands
    // a frame late must not be able to raise it again. 返回键也在这里处理：下面两条
    // handler（覆盖层 / 工作区）加上设置栈自己那条，三条**按条件互斥**，不靠组合顺序抢。


    // The per-destination state that has to survive a destination switch.
    //
    // `when (current)` below *removes* the other destinations from the
    // composition, so everything they remembered goes with them: the transcript's
    // `rememberLazyListState` (the scroll offset), the follow machine (`tail`),
    // the render window, the in-chat search term and cursor. Coming back to 对话
    // used to land at the top of the stream with the follow paused — the reported
    // "切回来不会停在最底下".
    //
    // `SaveableStateHolder` is exactly the mechanism a navigation library uses for
    // this: each destination's `rememberSaveable` values are saved under its own
    // key when its branch leaves the composition and restored when it returns.
    // Plain `remember` is **not** covered (it is not saveable by definition), so
    // this preserves what was already `rememberSaveable` — which in `ChatScreen` is
    // the scroll state, the follow machine, the window, the search term/cursor, the
    // expansion flag and the paused/armed counters; the composer draft, `sheet` and
    // `overflow` stay plain `remember` and still reset on a switch.

    // A settings key a command asked to open (pi's `/scoped-models` — see
    // `NavRequest.SettingsFocus`). It lives here rather than inside the stack
    // because the stack is composed only while 设置 is the current destination,
    // so the request has to survive that switch.
    var settingsFocus by rememberSaveable { mutableStateOf<String?>(null) }

    // One engine for the whole app. Owned by the ViewModel rather than an
    // Activity so that a running turn survives the user leaving the screen, and
    // started here because the app has no "connect" concept: opening it starts
    // the local engine.
    val session: PiSessionViewModel = viewModel()
    LaunchedEffect(Unit) { session.boot() }
    val firstMeaningfulFrameReady by remember(session) {
        session.state.map {
            it.boot is Boot.Ready ||
                it.boot is Boot.ChooseSystem ||
                it.boot is Boot.Failed ||
                it.transcript.isNotEmpty()
        }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = false)
    // Reports real Time-To-Full-Display (TTFD) to Android / Macrobenchmark once PiRoot
    // reaches an interactive chat or boot-progress state rather than an empty first frame.
    ReportDrawnWhen { firstMeaningfulFrameReady || current != PiRoute.Chat }

    /**
     * 关掉覆盖层 —— **不管打断还是怎么的，关掉之后不许它自己回来。**
     *
     * 两件事一起做，而且都由 ViewModel 拥有（见 [PiSessionViewModel.closeOverlay]）：
     * 「覆盖层开着」这一条状态**不在组合层**，所以晚到的状态写、过期快照、restored
     * state 都碰不到它；同时作废排队中的导航请求（请求的效果体要等下一帧才跑，一条已
     * 经点下去的 `SessionTree` 会在 ✕ 之后才轮到 —— 那正是用户看到的"点出去 1 秒内又
     * 被拉回来"）。之后只有**新的**手势能再把它举起来。
     */
    val closeOverlay: () -> Unit = remember {
        {
            latestDismissIme()
            session.closeOverlay()
        }
    }

    // 会话列表是覆盖层，不是目的地：从它的顶栏点工作区/设置时，只换目的地会把新屏
    // 盖在覆盖层下面，用户得先返回一次才看得到（「点设置划两下返回才进去」）。
    // 所以这两个门先关覆盖层，再换目的地 —— `closeOverlay` 对没有覆盖层的调用是
    // 幂等的，对话页顶栏那两枚图标也走同一个 lambda。
    val openWorkspace: () -> Unit = remember(backStack) {
        {
            latestDismissIme()
            closeOverlay()
            backStack.popToRoot(PiRoute.Chat)
            backStack.navigateSingleTop(PiRoute.Workbench)
        }
    }
    val openSettings: () -> Unit = remember(backStack) {
        {
            latestDismissIme()
            closeOverlay()
            backStack.popToRoot(PiRoute.Chat)
            backStack.navigateSingleTop(PiRoute.Settings)
        }
    }

    // 会话列表选中一行 / 新建会话之后走这一支：`SessionsScreen.onOpenChat` 的约定就是
    // 「关掉覆盖层，并落在对话页」（`SessionsScreen.kt:136`），而列表本身是覆盖层，所以
    // 只换目的地会把对话页盖在它下面 —— 与上面两个门同一套动作，`closeOverlay` 幂等。
    // 必须 `remember`：父级每收到一次 `UiState` 发布就重组（流式期间约 200 ms 一次），
    // 字面量 lambda 每次都换新实例，`SessionsScreen` 的参数按 `===` 比较，整屏（含列表行）
    // 都得跟着重算。
    val openChatFromOverlay: () -> Unit = remember(backStack) {
        {
            latestDismissIme()
            closeOverlay()
            backStack.popToRoot(PiRoute.Chat)
        }
    }

    // The theme picker lists what pi would load, not only what the `themes`
    // setting names, and the active theme's caveats are shown with it. Both come
    // from the ViewModel, which is the one place that reads pi's theme files.

    // Commands that need a destination are requested by the ViewModel through
    // state, because they finish inside a coroutine after an RPC answer — by then
    // there is no composable left to call back into. Consuming the request here
    // keeps the ViewModel free of Compose navigation knowledge.
    //
    // Consuming it *inside* the effect is what lets the effect be keyed on the
    // request: the handler writes the request back to `null`, so the effect runs
    // once for the request and once for the `null`, and the second run is how the
    // same request can be made again (two `/tree` commands in a row).
    // 按需切片订阅 session.state，彻底避免流式输出每 token / 1Hz 工具计时引发整个 PiRoot 重组。
    val navEvent by remember(session) {
        session.state.map { it.navRequest to it.navSeq }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = session.state.value.navRequest to session.state.value.navSeq)
    val availableModels by remember(session) {
        session.state.map { it.models }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = session.state.value.models)
    val overlayState by session.overlay.collectAsStateWithLifecycle()
    val pendingShare by session.pendingShare.collectAsStateWithLifecycle()
    LaunchedEffect(pendingShare?.id) {
        if (pendingShare != null) {
            closeOverlay()
            backStack.popToRoot(PiRoute.Chat)
        }
    }
    var pendingTerminalCwd by remember { mutableStateOf<String?>(null) }
    var navImeInitialized by remember { mutableStateOf(false) }
    LaunchedEffect(current, overlayState?.slot) {
        if (navImeInitialized) {
            latestDismissIme()
        } else {
            navImeInitialized = true
        }
    }
    val (navRequest, navSeq) = navEvent
    LaunchedEffect(navRequest, navSeq) {
        // **先领处理权，再执行。** 请求的身份是 navSeq：关掉覆盖层时
        // discardPendingNav() 已把高水位推过去，排队到现在才跑到的请求在这里被拒。
        if (navRequest == null || !session.claimNav(navSeq)) return@LaunchedEffect
        latestDismissIme()
        when (navRequest) {
            // The session list is an overlay, so the request only raises the
            // layer; it must not also move the destination. Landing on 对话
            // happens when a row is picked, which is what the user asked for by
            // picking it.
            //
            // This is what `/resume` does too: the palette row is typed in the
            // composer, so the user is already on 对话 with the session they want to
            // leave in front of them. Switching destinations first would rebuild the
            // transcript and move the ground under the list they are about to read,
            // for no gain. If they pick a row, the pick moves them then.
            NavRequest.SessionList -> {
                session.raiseOverlay(OverlaySlot.SessionList, OverlayView.List)
            }
            NavRequest.Chat -> {
                closeOverlay()
                backStack.popToRoot(PiRoute.Chat)
            }
            NavRequest.Settings -> {
                closeOverlay()
                backStack.popToRoot(PiRoute.Chat)
                backStack.navigateSingleTop(PiRoute.Settings)
            }
            is NavRequest.SettingsFocus -> {
                closeOverlay()
                settingsFocus = navRequest.key
                backStack.popToRoot(PiRoute.Chat)
                backStack.navigateSingleTop(PiRoute.Settings)
            }
            // pi's `/tree`: the *same* overlay as the session list, opened on its
            // second view. There is no separate tree overlay — one slot — so
            // this both raises the layer and picks the view.
            NavRequest.SessionTree -> {
                session.raiseOverlay(OverlaySlot.SessionList, OverlayView.Tree)
                session.refreshTree()
            }
            // The terminal raises the overlay layer for the same reason the list
            // does: it is not a place. This is the *only* way in now — the chat
            // composer's chip and the overflow entry are gone (the user retired
            // the terminal), so the settings home's row is the one door.
            NavRequest.Terminal -> {
                pendingTerminalCwd = null
                session.raiseOverlay(OverlaySlot.Terminal, OverlayView.List)
            }
            is NavRequest.TerminalAt -> {
                pendingTerminalCwd = navRequest.guestCwd
                session.raiseOverlay(OverlaySlot.Terminal, OverlayView.List)
            }
            null -> Unit
        }
    }

    // 底栏已经拆掉，所以这里不再有「开机页也留着底栏」那条取舍。覆盖层（会话列表 /
    // 会话树 / 终端）仍然画在 Scaffold 的内容盒里、不替换目的地，因此 `padding` 的底边
    // 就是系统导航条 inset；首装解包那几分钟由 `ChatScreen` 自己决定画 `BootScreen`，
    // 与这里的目的地切换无关。

    // 对话页的 IME 由输入框自己接管：输入框悬浮在键盘上方，列表要铺到键盘后面，
    // 所以 Scaffold 不能再整体缩一次（缩了列表就跟着短，键盘前面就没有"满屏"了）。
    // 其它目的地和覆盖层（会话列表 / 会话树 / 终端）仍按原来的方式在 Scaffold 上抬升，
    // 它们没有悬浮输入框，也不该为了对话页的布局改自己的 inset。
    // 对话页与全屏终端页各自接管 IME ∪ navigationBars，避免 Scaffold 的 imePadding() 与
    // contentPadding.calculateBottomPadding() 叠加在软键盘上方留出多余空白带。
    // 切屏瞬间若上一页软键盘尚在收起动画中（suppressStaleImePadding），暂缓挂载 Scaffold.imePadding()，
    // 彻底避免目标页（如设置页）先被退场中的输入法顶起、再猛地落回原位。
    val ownIme = (current == PiRoute.Chat && overlayState == null) ||
        overlayState?.slot == OverlaySlot.Terminal
    Scaffold(
        modifier = if (ownIme || suppressStaleImePadding) Modifier else Modifier.imePadding(),
    ) { padding ->
        Box(Modifier.fillMaxSize()) {
            val rootTwoPaneStrategy = rememberPiTwoPaneSceneStrategy<NavKey>(
                minWidthClass = PiWidthClass.Expanded,
                useFixedListWidth = false,
                listWeight = 0.50f,
            )
            SharedTransitionLayout {
                val rootSharedScope = this
                NavDisplay(
                    backStack = backStack,
                    onBack = {
                        if (backStack.size > 1) {
                            latestDismissIme()
                            backStack.removeLastOrNull()
                        }
                    },
                    sharedTransitionScope = rootSharedScope,
                    entryDecorators = listOf(
                        rememberSaveableStateHolderNavEntryDecorator(),
                        rememberViewModelStoreNavEntryDecorator(),
                    ),
                    sceneStrategies = listOf(rootTwoPaneStrategy, SinglePaneSceneStrategy()),
                    transitionSpec = { PiNavTransition.horizontal(forward = true) },
                    popTransitionSpec = { PiNavTransition.horizontal(forward = false) },
                    predictivePopTransitionSpec = { PiNavTransition.predictivePop() },
                    entryProvider = entryProvider {
                    entry<PiRoute.Chat>(
                        metadata = PiTwoPaneSceneStrategy.listPane(),
                    ) {
                        val chatVm: ChatRouteViewModel = viewModel()
                        val chatChrome by chatVm.uiState.collectAsStateWithLifecycle()
                        val expandedLayout = piWidthClass() == PiWidthClass.Expanded
                        val inDualPaneWithDetail = expandedLayout && backStack.size > 1
                        val showSessionsRail = expandedLayout && !inDualPaneWithDetail && chatChrome.wideSidebarOpen
                        val navAnimScope = LocalNavAnimatedContentScope.current
                        CompositionLocalProvider(
                            LocalPiSharedScope provides if (!inDualPaneWithDetail) {
                                PiSharedScope(rootSharedScope, navAnimScope)
                            } else {
                                null
                            },
                        ) {
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                            if (expandedLayout && !inDualPaneWithDetail) {
                                Row(Modifier.fillMaxSize()) {
                                    AnimatedVisibility(
                                        visible = showSessionsRail,
                                        enter = expandHorizontally(PiMotion.standard()) + fadeIn(PiMotion.quick()),
                                        exit = shrinkHorizontally(PiMotion.standard()) + fadeOut(PiMotion.quick()),
                                    ) {
                                        Row(Modifier.fillMaxHeight()) {
                                            Box(Modifier.width(PiPanes.listMedium).fillMaxHeight()) {
                                                SessionsScreen(
                                                    contentPadding = padding,
                                                    session = session,
                                                    onOpenChat = { latestDismissIme() },
                                                    onBack = { chatVm.setWideSidebarOpen(false) },
                                                    initialView = SessionsView.List,
                                                )
                                            }
                                            Box(
                                                Modifier
                                                    .width(PiSpacing.hairlineThin)
                                                    .fillMaxHeight()
                                                    .background(PiTheme.palette.borderMuted.copy(alpha = 0.55f)),
                                            )
                                        }
                                    }
                                    Box(Modifier.weight(1f).fillMaxHeight()) {
                                        ChatScreen(
                                            contentPadding = padding,
                                            session = session,
                                            onOpenSessions = {
                                                latestDismissIme()
                                                chatVm.toggleWideSidebar()
                                            },
                                            onOpenWorkspace = openWorkspace,
                                            onOpenSettings = openSettings,
                                        )
                                    }
                                }
                            } else {
                                ChatScreen(
                                    contentPadding = padding,
                                    session = session,
                                    onOpenSessions = {
                                        latestDismissIme()
                                        chatVm.openSessionsOverlay()
                                    },
                                    onOpenWorkspace = openWorkspace,
                                    onOpenSettings = openSettings,
                                )
                            }
                        }
                        }
                    }
                    entry<PiRoute.Workbench>(
                        metadata = PiTwoPaneSceneStrategy.detailPane(),
                    ) {
                        val workbenchVm: WorkbenchRouteViewModel = viewModel()
                        val expandedLayout = piWidthClass() == PiWidthClass.Expanded
                        val inDualPaneWithDetail = expandedLayout && backStack.size > 1
                        val navAnimScope = LocalNavAnimatedContentScope.current
                        CompositionLocalProvider(
                            LocalPiSharedScope provides if (!inDualPaneWithDetail) {
                                PiSharedScope(rootSharedScope, navAnimScope)
                            } else {
                                null
                            },
                        ) {
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                        ProjectScreen(
                            contentPadding = padding,
                            session = session,
                            onBack = {
                                workbenchVm.discardPendingNav()
                                openChat()
                            },
                        )
                        }
                        }

                    }
                    entry<PiRoute.Settings>(
                        metadata = PiTwoPaneSceneStrategy.detailPane(),
                    ) {
                        val settingsVm: SettingsRouteViewModel = viewModel()
                        val scopedTheme by settingsVm.theme.collectAsStateWithLifecycle()
                        val scopedThemeEntries by settingsVm.themeEntries.collectAsStateWithLifecycle()
                        val scopedStoreVersion by settingsVm.storeVersion.collectAsStateWithLifecycle()
                        val scopedRuntimeSwitch by settingsVm.runtimeSwitch.collectAsStateWithLifecycle()
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                        val liveCompaction by remember(session) {
                            session.state.map { s ->
                                val modelLabel = s.meta.model?.let { m ->
                                    listOfNotNull(m.provider?.takeIf { it.isNotBlank() }, m.id.takeIf { it.isNotBlank() })
                                        .joinToString(" / ")
                                        .takeIf { it.isNotBlank() }
                                }
                                Triple(s.stats?.contextUsage, modelLabel, s.meta.compacting)
                            }.distinctUntilChanged()
                        }.collectAsStateWithLifecycle(initialValue = Triple(null, null, false))
                        val runtimeDiagnostics by remember(session) {
                            session.state.map { it.runtimeDiagnostics }.distinctUntilChanged()
                        }.collectAsStateWithLifecycle(initialValue = emptyList())
                        PiSettingsStack(
                            contentPadding = padding,
                            onBack = openChat,
                            settingsVm = settingsVm,
                            extensionsAccess = session::extensionsAccess,
                            store = remember(session, scopedStoreVersion) { session.settingsStoreForSettingsUi() },
                            knownThemes = scopedThemeEntries,
                            themeNotes = scopedTheme.notes,
                            themeError = scopedTheme.error,
                            onSettingWritten = { key -> session.onSettingWritten(key) },
                            onRunAction = { setting ->
                                when (setting.key) {
                                    "app.compaction.runNow" -> session.compact()
                                    else -> session.notifyUser(
                                        tr(
                                            "「${setting.title}」当前不可用，请把这一步报告给我们。",
                                            "\"${setting.title}\" is currently unavailable. Please report this step.",
                                        ),
                                        warning = true,
                                    )
                                }
                            },
                            restartEngine = { reason, allowInterrupt ->
                                session.restartEngine(reason, allowInterrupt)
                            },
                            isTurnRunning = { session.isTurnRunning() },
                            engineDiagnostics = { session.engineDiagnostics() },
                            engineEntry = { session.engineEntryLabel() },
                            recentFailures = { session.recentFailures() },
                            availableModels = availableModels,
                            onLoadAvailableModels = { session.refreshModels() },
                            advanced = { session.advanced() },
                            modelsHost = { session.modelsHost() },
                            focusKey = settingsFocus,
                            onFocusConsumed = { settingsFocus = null },
                            runtimeSwitch = scopedRuntimeSwitch,
                            activeRuntimeEngine = { session.activeRuntimeEngine() },
                            liveEngineState = { session.liveEngineState() },
                            activeGuestSystem = { session.activeGuestSystem() },
                            onSelectGuestSystem = { sys ->
                                backStack.popToRoot(PiRoute.Chat)
                                session.selectGuestSystem(sys)
                            },
                            onUninstallTermux = {
                                if (session.activeGuestSystem() == app.pi.runtime.termux.GuestSystem.Termux) {
                                    backStack.popToRoot(PiRoute.Chat)
                                }
                                session.uninstallTermux()
                            },
                            onSelectRuntimeEngine = { engine -> session.selectRuntimeEngine(engine) },
                            onStartEngine = { session.boot() },
                            onRepairRuntime = {
                                backStack.popToRoot(PiRoute.Chat)
                                session.repairRuntime()
                            },
                            onRebuildRuntime = {
                                backStack.popToRoot(PiRoute.Chat)
                                session.boot(rebuild = true)
                            },
                            onExternalSettingsWrite = { session.invalidateSettingsCache() },
                            onOpenTerminal = { session.requestNav(NavRequest.Terminal) },
                            liveContextUsage = liveCompaction.first,
                            liveModelLabel = liveCompaction.second,
                            isCompacting = liveCompaction.third,
                            onRunCompaction = { session.compact() },
                            runtimeDiagnostics = runtimeDiagnostics,
                            onDismissRuntimeDiagnostics = { session.dismissRuntimeDiagnostics() },
                        )
                        }
                    }
                    },
                )
            }

            // 覆盖层平滑过渡：保留离场帧的 lastOverlay 播放退场动效，同时 closeOverlay() 保持立即终结。
            var lastOverlay by remember { mutableStateOf(overlayState) }
            if (overlayState != null) lastOverlay = overlayState
            val renderOverlay = overlayState ?: lastOverlay
            val isSessionDrawer = renderOverlay?.slot == OverlaySlot.SessionList
            val overlayBack = rememberPiPredictiveBackState()
            val overlayScope = rememberCoroutineScope()
            LaunchedEffect(overlayState) {
                if (overlayState != null) {
                    overlayBack.resetImmediate()
                }
            }
            val ovSlideSpec = PiMotion.standard<IntOffset>()
            val ovFadeSpec = PiMotion.quick<Float>()
            AnimatedVisibility(
                visible = overlayState != null,
                enter = if (isSessionDrawer) {
                    slideInHorizontally(ovSlideSpec) { -(it * 0.22f).toInt() } + fadeIn(ovFadeSpec)
                } else {
                    slideInVertically(ovSlideSpec) { (it * 0.14f).toInt() } + fadeIn(ovFadeSpec)
                },
                exit = if (isSessionDrawer) {
                    slideOutHorizontally(ovSlideSpec) { -(it * 0.24f).toInt() } + fadeOut(ovFadeSpec)
                } else {
                    slideOutVertically(ovSlideSpec) { (it * 0.18f).toInt() } + fadeOut(ovFadeSpec)
                },
                label = "root-overlay",
            ) {
                val active = renderOverlay ?: return@AnimatedVisibility
                Box(Modifier.fillMaxSize()) {
                    val scrimAlpha = (1f - overlayBack.progress) * 0.24f
                    if (overlayBack.progress > 0.001f) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = scrimAlpha.coerceIn(0f, 0.24f))),
                        )
                    }
                    Surface(
                        modifier = Modifier
                            .fillMaxSize()
                            .piPredictiveBackTransform(
                                state = overlayBack,
                                vertical = !isSessionDrawer,
                            ),
                        color = MaterialTheme.colorScheme.background,
                    ) {
                    when (active.slot) {
                        OverlaySlot.SessionList -> {
                            val onCloseSessionList: () -> Unit = remember { closeOverlay }
                            SessionsScreen(
                                contentPadding = padding,
                                session = session,
                                onOpenChat = openChatFromOverlay,
                                onBack = onCloseSessionList,
                                initialView = if (active.view == OverlayView.Tree) {
                                    SessionsView.Tree
                                } else {
                                    SessionsView.List
                                },
                            )
                        }

                        OverlaySlot.Terminal -> TerminalScreen(
                            contentPadding = padding,
                            onBack = closeOverlay,
                            initialGuestCwd = pendingTerminalCwd,
                        )
                    }
                    }
                }
            }

            // The app's **only** overlay-back handler, and the reason it exists:
            // before it, the back key left the app while an overlay was open —
            // the handler the overlay would otherwise need did not exist
            // (`00-screen-inventory.md` §1.4).
            //
            // It is one call site by construction. Compose keeps every
            // `BackHandler` alive at once and hands the press to the
            // **most recently composed** one, so a second handler inside an
            // overlay would silently shadow this one, and two handlers that both
            // claim to close "the overlay" are the exact defect this batch is
            // told to avoid: the press goes to the wrong one and the app exits.
            // It is placed after the overlay in composition order for that same
            // reason — if the destination under an overlay ever registers a
            // handler of its own (the settings stack already has one, for its
            // internal levels), this one still gets the press.
            //
            // `PiSettingsStack.kt:269` keeps its own handler: it is a
            // *navigation* back (search → group → out), not an overlay back, and
            // it is enabled only while an inner level is open, which the overlay
            // covers anyway.
            // 工作区与设置页都自带内部返回栈：
            // - `ProjectScreen`：关闭筛选 → 回到上一层目录 → 已在项目根时退回对话；
            // - `PiSettingsStack`：内层 → 上一级 → 首页 → 对话；
            // 两者都在 `when (dest)` 分支里组合得更早，覆盖层开着时下面这条 handler
            // 会因组合顺序在后（`OnBackPressedDispatcher` LIFO）优先接管返回键。
            PredictiveBackHandler(enabled = overlayState != null) { progress ->
                try {
                    overlayBack.handle(progress, onCommit = closeOverlay)
                } catch (_: CancellationException) {
                    overlayScope.launch { overlayBack.animateBackToRest() }
                }
            }

            // Mounted once, above the destination switch, because an extension
            // dialog is not chat-specific: `notify` and `extension_error` arrive
            // wherever the user happens to be, and a dialog nobody can see is a
            // blocked engine — `editor` has no timer on pi's side at all
            // (packages/coding-agent/src/modes/rpc-mode.ts:254-271).
            //
            // It must not also be mounted by a screen. Two hosts would render
            // two dialogs for one request, and two snackbar hosts would race for
            // the same notice queue; the screens' KDocs say so for that reason.
            //
            // 底距必须活过 `calculateBottomPadding()` 返回 0 的情况：正常时它等于
            // 系统导航条 inset（底栏拆掉之后不再有 56dp），再加 8dp 的呼吸；
            // `maxOf` 兜住「再也报告不出来」那一下，否则 snackbar 落到手势条下面。
            app.pi.ui.resources.ProjectTrustHost(session)
            CwdMissingHost(session)
            app.pi.ui.browser.AgentBrowserHost(
                isChatForeground = current == PiRoute.Chat && overlayState == null,
                onAskPi = { url, title ->
                    closeOverlay()
                    backStack.popToRoot(PiRoute.Chat)
                    val prefix = if (title.isNotBlank()) {
                        tr("关于当前网页「$title」($url)：", "About this page \"$title\" ($url): ")
                    } else {
                        tr("关于当前网页 ($url)：", "About this page ($url): ")
                    }
                    val existing = session.composerDraft.text.value.trim()
                    session.composerDraft.text.value = when {
                        existing.isEmpty() -> prefix
                        existing.contains(url) -> existing
                        else -> "$prefix\n$existing"
                    }
                },
            )
            ExtensionUiHost(
                session = session,
                snackbarBottomPadding = maxOf(
                    padding.calculateBottomPadding() + 8.dp,
                    OVERLAY_SNACKBAR_INSET,
                ),
            )
        }
    }
}

/**
 * 全局「原工作目录不可用」弹窗宿主：
 * 同时服务会话列表切换与对话页 `/import`，不再依赖某单一覆盖层处于挂载状态。
 */
@Composable
private fun CwdMissingHost(session: PiSessionViewModel) {
    val missingPrompt by session.cwdMissing.collectAsStateWithLifecycle()
    val prompt = missingPrompt
    if (prompt != null) {
        PiDialog(onDismissRequest = { session.dismissCwdMissing() }) {
            PiDialogTitle(
                title = tr("原工作目录不可用", "Original Directory Unavailable"),
                glyph = "!",
                glyphTone = PiTheme.palette.warning,
            )
            PiDialogBody(
                buildString {
                    append(prompt.reason)
                    prompt.issue?.takeIf { it.isNotBlank() }?.let { append("\n\n").append(it) }
                    append(tr("\n\n可在当前项目继续打开，或分支一份新会话到当前项目。", "\n\nYou can resume it in the current project, or fork a new session here."))
                },
            )
            PiDialogActions {
                PiDialogAction(label = tr("取消", "Cancel"), primary = false, onClick = { session.dismissCwdMissing() })
                PiDialogAction(label = tr("继续打开", "Resume"), primary = false, onClick = { session.resolveCwdMissingContinue() })
                PiDialogAction(label = tr("分支到此", "Fork here"), primary = true, onClick = { session.resolveCwdMissingFork() })
            }
        }
    }
}
