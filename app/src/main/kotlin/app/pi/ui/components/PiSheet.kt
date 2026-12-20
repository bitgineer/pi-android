package app.pi.ui.components

import android.animation.ValueAnimator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.ProvidePiUiScale
import app.pi.ui.theme.piIsShortWindow
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 全 App 统一的 Studio 底部弹层外壳（完全自管状态，不再依赖 Material3 `ModalBottomSheet`）。
 *
 * ## 为什么彻底替换 Material3 `ModalBottomSheet`
 *
 * Material3 `1.3.x` 的 `ModalBottomSheet` 依赖内部 `SheetValue.Hidden` 状态机与异步
 * `sheetState.show()`：在扩展多级菜单（如 `/rp` 面板连续调用 `ctx.ui.select()`）快速销毁
 * 并重建弹窗、或叠加软键盘与预测性返回手势时，极易卡在「全屏 `Dialog` 窗口已挂在顶层吃掉
 * 全部触摸、但内容与遮罩停在 `Hidden` 透明不可见」的幽灵态。
 *
 * 本实现基于原生全屏 `Dialog` + [PiSheetChromeFrame]，具备三项硬保障：
 *  1. **零幽灵窗口保证**：面板始终位于正常布局位，首帧即非零可见（不依赖 `Hidden -> Expanded`
 *     异步状态机），入场动画在 `finally` 中强制对齐 `1f`，即使被打断也不会滞留透明层；
 *  2. **双路径跟手下拉 + 自愈防卡**：顶部把手区直拖（兼容终端画布等吞滚动内容）与列表区
 *     `NestedScrollConnection` 到达顶后下拉关闭协同工作；松手触发关闭后若调用方拦截未卸载，
 *     180ms 后自动弹回 `0f`，绝不滞留屏外；
 *  3. **Edge-to-Edge 与软键盘一次到位**：[ConfigurePiDialogWindow] 铺满状态栏与手势条（消除
 *     HyperOS 浅色底部白条与首帧双暗幕），底部统一通过 `navigationBars.union(ime)` +
 *     `consumeWindowInsets` 避让手势条与软键盘，内部调用方叠加 `imePadding()` 也不会双倍留白。
 */
/**
 * Animated dismissal hook provided inside [PiSheet] so close `×` buttons trigger the same
 * smooth slide-down exit animation as scrim taps and back gestures.
 */
val LocalPiSheetDismiss = staticCompositionLocalOf<(() -> Unit)?> { null }

@Composable
fun PiSheet(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    /** 列表/表单类需要占满可用视口高度的弹层，直接展开至状态栏下方留白位。 */
    fullHeight: Boolean = false,
    /** 内容切换键（如排队扩展弹窗切换 `dialog.id`）：变化时立刻归零拖拽位移。 */
    resetKey: Any? = Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val isDark = PiTheme.isDark
    var dismissTrigger by remember { mutableStateOf<(() -> Unit)?>(null) }

    Dialog(
        onDismissRequest = { dismissTrigger?.invoke() ?: currentOnDismiss() },
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        ProvidePiUiScale {
            ConfigurePiDialogWindow(isDark = isDark, blurBehind = true)

            val animEnabled = remember { ValueAnimator.areAnimatorsEnabled() }
            val scope = rememberCoroutineScope()
            val density = LocalDensity.current
            // 首帧即从 0.15f 起步（非 0f），杜绝任何极端情况下出现 0 透明度全屏吃触控窗口。
            val enter = remember { Animatable(if (animEnabled) 0.15f else 1f) }
            var dragOffsetPx by remember { mutableFloatStateOf(0f) }
            var sheetHeightPx by remember { mutableFloatStateOf(0f) }
            var dismissing by remember { mutableStateOf(false) }
            var settleJob by remember { mutableStateOf<Job?>(null) }

            val enterSlidePx = with(density) { PiSheetEnterSlide.toPx() }
            val dismissThresholdMaxPx = with(density) { PiSheetDismissThresholdMax.toPx() }
            val flingVelocityThresholdPx = with(density) { PiSheetDismissFlingVelocity.toPx() }

            LaunchedEffect(Unit) {
                if (animEnabled) {
                    try {
                        enter.animateTo(
                            targetValue = 1f,
                            animationSpec = PiMotion.standard(),
                        )
                    } finally {
                        enter.snapTo(1f)
                    }
                }
            }

            LaunchedEffect(resetKey) {
                settleJob?.cancel()
                settleJob = null
                dismissing = false
                dragOffsetPx = 0f
            }

            fun runDismissAnimation() {
                if (dismissing) return
                settleJob?.cancel()
                settleJob = scope.launch {
                    dismissing = true
                    try {
                        if (animEnabled) {
                            val target = if (sheetHeightPx > 0f) sheetHeightPx else enterSlidePx * 2.5f
                            animate(
                                initialValue = dragOffsetPx,
                                targetValue = target,
                                animationSpec = tween(
                                    durationMillis = PiMotion.durationFast,
                                    easing = PiMotion.accelerate,
                                ),
                            ) { value, _ ->
                                dragOffsetPx = value
                            }
                        }
                        currentOnDismiss()
                        // 自愈兜底：正常情况下调用方会在下一帧卸载 PiSheet 并取消此协程；
                        // 若调用方因未保存校验等原因阻止关闭，180ms 后平滑回位，绝不滞留屏外。
                        delay(180L)
                        animate(
                            initialValue = dragOffsetPx,
                            targetValue = 0f,
                            animationSpec = PiMotion.gentle(),
                        ) { value, _ ->
                            dragOffsetPx = value
                        }
                    } finally {
                        dismissing = false
                    }
                }
            }

            val animatedDismiss = remember { { runDismissAnimation() } }
            DisposableEffect(Unit) {
                dismissTrigger = animatedDismiss
                onDispose { dismissTrigger = null }
            }

            fun settleDrag(velocityY: Float) {
                if (dismissing) return
                if (dragOffsetPx <= 0f && velocityY <= 0f) return
                val threshold = if (sheetHeightPx > 0f) {
                    minOf(sheetHeightPx * 0.28f, dismissThresholdMaxPx)
                } else {
                    dismissThresholdMaxPx
                }
                val shouldDismiss = velocityY > flingVelocityThresholdPx || dragOffsetPx > threshold
                if (shouldDismiss) {
                    runDismissAnimation()
                } else {
                    settleJob?.cancel()
                    settleJob = scope.launch {
                        animate(
                            initialValue = dragOffsetPx,
                            targetValue = 0f,
                            animationSpec = PiMotion.gentle(),
                        ) { value, _ ->
                            dragOffsetPx = value
                        }
                    }
                }
            }

            val sheetNestedScroll = remember {
                object : NestedScrollConnection {
                    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                        if (dismissing) return Offset.Zero
                        val dy = available.y
                        if (dy < 0f && dragOffsetPx > 0f) {
                            settleJob?.cancel()
                            val next = (dragOffsetPx + dy).coerceAtLeast(0f)
                            val consumedY = next - dragOffsetPx
                            dragOffsetPx = next
                            return Offset(0f, consumedY)
                        }
                        return Offset.Zero
                    }

                    override fun onPostScroll(
                        consumed: Offset,
                        available: Offset,
                        source: NestedScrollSource,
                    ): Offset {
                        if (dismissing) return Offset.Zero
                        if (source == NestedScrollSource.UserInput && available.y > 0f) {
                            settleJob?.cancel()
                            dragOffsetPx = (dragOffsetPx + available.y).coerceAtLeast(0f)
                            return Offset(0f, available.y)
                        }
                        return Offset.Zero
                    }

                    override suspend fun onPreFling(available: Velocity): Velocity {
                        if (dragOffsetPx > 0f) {
                            settleDrag(available.y)
                            return available
                        }
                        return Velocity.Zero
                    }

                    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                        if (dragOffsetPx > 0f && !dismissing && settleJob?.isActive != true) {
                            settleDrag(available.y)
                            return available
                        }
                        return Velocity.Zero
                    }
                }
            }

            val bottomInsets = WindowInsets.navigationBars
                .union(WindowInsets.ime)
                .only(WindowInsetsSides.Bottom)
            val scrimBase = PiSheetChromeMetrics.scrim

            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.BottomCenter,
            ) {
                // Backdrop scrim sits as a lower sibling: taps outside the sheet dismiss immediately,
                // while taps inside the sheet are hit-blocked without consuming child touch events.
                // Read enter.value & dragOffsetPx strictly inside drawBehind for zero per-frame recomposition.
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .drawBehind {
                            val dragFraction = if (sheetHeightPx > 0f) {
                                (1f - dragOffsetPx / sheetHeightPx).coerceIn(0f, 1f)
                            } else {
                                1f
                            }
                            val scrimAlpha = (scrimBase.alpha * enter.value * dragFraction)
                                .coerceIn(0f, scrimBase.alpha)
                            drawRect(scrimBase.copy(alpha = scrimAlpha))
                        }
                        .clickable(
                            interactionSource = null,
                            indication = null,
                            onClick = animatedDismiss,
                        ),
                )
                val shortWindow = piIsShortWindow()
                PiSheetChromeFrame(
                    modifier = modifier
                        .statusBarsPadding()
                        .padding(top = if (shortWindow) 12.dp else PiSheetTopClearance)
                        .widthIn(max = PiSheetMaxWidth)
                        .fillMaxWidth()
                        .then(if (fullHeight) Modifier.fillMaxHeight() else Modifier)
                        .onSizeChanged { sheetHeightPx = it.height.toFloat() }
                        .graphicsLayer {
                            val entrySlide = enterSlidePx * (1f - enter.value)
                            translationY = (entrySlide + dragOffsetPx).coerceAtLeast(0f)
                            alpha = (0.45f + 0.55f * enter.value).coerceIn(0f, 1f)
                        }
                        .nestedScroll(sheetNestedScroll)
                        .draggable(
                            orientation = Orientation.Vertical,
                            state = rememberDraggableState { delta ->
                                if (dismissing) return@rememberDraggableState
                                if (dragOffsetPx <= 0f && delta < 0f) return@rememberDraggableState
                                settleJob?.cancel()
                                dragOffsetPx = (dragOffsetPx + delta).coerceAtLeast(0f)
                            },
                            onDragStopped = { velocity -> settleDrag(velocity) },
                        )
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    awaitPointerEvent()
                                }
                            }
                        },
                ) {
                    PiSheetHandle()
                    CompositionLocalProvider(LocalPiSheetDismiss provides animatedDismiss) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(if (fullHeight) Modifier.weight(1f) else Modifier)
                                .windowInsetsPadding(bottomInsets)
                                .consumeWindowInsets(bottomInsets),
                            content = content,
                        )
                    }
                }
            }
        }
    }
}

private val PiSheetMaxWidth = 640.dp
private val PiSheetTopClearance = 12.dp
private val PiSheetEnterSlide = 52.dp
private val PiSheetDismissThresholdMax = 116.dp
private val PiSheetDismissFlingVelocity = 880.dp
