package app.pi.ui.terminal

import android.content.Context
import android.app.Activity
import android.content.ContextWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.graphics.Typeface
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiSpinner
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.pi.i18n.tr
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiEmptyState
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIllustrationScene
import app.pi.ui.components.piClickable
import app.pi.ui.components.piInteractiveSurface
import app.pi.ui.components.piSurface
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiTheme
import com.termux.terminal.KeyHandler
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/**
 * 原生 60fps 终端核心画布 + 底部辅助键条：
 * - 直接承载 Termux 原生 `TerminalView`（硬件加速 Canvas + 完整中文 IME 组合 + 长按选字手柄 + 双指缩放）；
 * - `TerminalView` 尺寸变化（弹出软键盘、横竖屏、双指缩放字号）自动触发内核 `TIOCSWINSZ` + `SIGWINCH`，
 *   Shell / `vim` / `htop` / `pi` TUI 实时重排，字体永远保持清晰可读；
 * - 离开界面只解绑视图引用、**绝不杀死后台终端进程**。
 */
@Composable
fun TerminalPane(
    palette: TerminalPalette,
    viewHolder: TerminalViewRef,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val activeTab = PiTerminalManager.activeTab
    val fontSizeSp = PiTerminalManager.fontSizeSp
    val keepScreenOn = PiTerminalManager.keepScreenOn
    val spawning = PiTerminalManager.spawning
    val lastError = PiTerminalManager.lastError
    val toastMessage = PiTerminalManager.toastMessage
    val toastEpoch = PiTerminalManager.toastEpoch

    var ctrlState by remember { mutableStateOf(ModifierState.Off) }
    var altState by remember { mutableStateOf(ModifierState.Off) }

    val codeFontRes = PiTheme.typography.codeFontResRegular()
    val typeface = remember(context, codeFontRes) {
        runCatching { ResourcesCompat.getFont(context, codeFontRes) }.getOrNull()
            ?: Typeface.MONOSPACE
    }

    val settingsStore = remember(context) { terminalSettingsStore(context) }
    val keyBarRows = remember(settingsStore) {
        runCatching { TerminalPreferences.read(settingsStore).keyBar }
            .getOrDefault(TerminalBarKey.defaultRows)
    }

    val latestPalette by rememberUpdatedState(palette)

    LaunchedEffect(palette) {
        PiTerminalManager.applyPalette(palette)
    }

    LaunchedEffect(toastEpoch) {
        if (toastMessage != null) {
            delay(1800)
            PiTerminalManager.clearToast()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            PiTerminalManager.attachView(null, latestPalette)
            viewHolder.view = null
        }
    }

    val viewClient = remember(context) {
        object : TerminalViewClient {
            private var scaleAccumulator = 1.0f

            override fun onScale(scale: Float): Float {
                if (!scale.isFinite() || scale <= 0f) return scaleAccumulator
                scaleAccumulator = (scaleAccumulator * scale).coerceIn(0.5f, 2.0f)
                if (scaleAccumulator < 0.88f || scaleAccumulator > 1.12f) {
                    val isUp = scaleAccumulator > 1.0f
                    val next = (PiTerminalManager.fontSizeSp + if (isUp) 1f else -1f)
                        .coerceIn(TerminalPreferences.MIN_FONT_SP, TerminalPreferences.MAX_FONT_SP)
                    if (next != PiTerminalManager.fontSizeSp) {
                        PiTerminalManager.setFontSize(context, next, showToast = true)
                    }
                    scaleAccumulator = 1.0f
                    return 1.0f
                }
                return scaleAccumulator
            }

            override fun onSingleTapUp(e: MotionEvent) {
                val view = viewHolder.view ?: return
                showSoftKeyboard(context, view)
            }

            override fun shouldBackButtonBeMappedToEscape(): Boolean = false
            override fun shouldEnforceCharBasedInput(): Boolean = true
            override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
            override fun isTerminalViewSelected(): Boolean = true
            override fun copyModeChanged(copyMode: Boolean) = Unit

            override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean = false
            override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean = false
            override fun onLongPress(event: MotionEvent): Boolean = false

            override fun readControlKey(): Boolean {
                val active = ctrlState.isActive
                if (ctrlState == ModifierState.Armed) ctrlState = ModifierState.Off
                return active
            }

            override fun readAltKey(): Boolean {
                val active = altState.isActive
                if (altState == ModifierState.Armed) altState = ModifierState.Off
                return active
            }

            override fun readShiftKey(): Boolean = false
            override fun readFnKey(): Boolean = false

            override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession): Boolean = false

            override fun onEmulatorSet() {
                PiTerminalManager.applyPalette(latestPalette)
            }

            override fun logError(tag: String?, message: String?) {
                Log.e(tag ?: "PiTerminalView", message ?: "")
            }

            override fun logWarn(tag: String?, message: String?) {
                Log.w(tag ?: "PiTerminalView", message ?: "")
            }

            override fun logInfo(tag: String?, message: String?) {
                Log.i(tag ?: "PiTerminalView", message ?: "")
            }

            override fun logDebug(tag: String?, message: String?) {
                Log.d(tag ?: "PiTerminalView", message ?: "")
            }

            override fun logVerbose(tag: String?, message: String?) = Unit

            override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {
                Log.e(tag ?: "PiTerminalView", message ?: "", e)
            }

            override fun logStackTrace(tag: String?, e: Exception?) {
                Log.e(tag ?: "PiTerminalView", "view exception", e)
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.background),
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(palette.background),
        ) {
            if (activeTab != null) {
                val density = LocalDensity.current
                val textSizePx = remember(fontSizeSp, density) {
                    with(density) { fontSizeSp.sp.toPx() }.roundToInt().coerceAtLeast(12)
                }
                val bgArgb = palette.background.toArgb()
                var lastBgArgb by remember { mutableIntStateOf(0) }
                var lastAttachedSession by remember { mutableStateOf<TerminalSession?>(null) }
                var lastAttachedPalette by remember { mutableStateOf<TerminalPalette?>(null) }

                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        PiTerminalHostFrame(ctx).apply {
                            setBackgroundColor(bgArgb)
                            lastBgArgb = bgArgb
                            terminalView.apply {
                                setBackgroundColor(bgArgb)
                                isFocusable = true
                                isFocusableInTouchMode = true
                                setTerminalViewClient(viewClient)
                                // 必须先 setTextSize 再 setTypeface（Termux TerminalView.setTypeface 依赖 mRenderer 非空）
                                setTextSize(textSizePx)
                                setTypeface(typeface)
                                tag = Pair(textSizePx, codeFontRes)
                                setTerminalCursorBlinkerRate(550)
                                setTerminalCursorBlinkerState(true, true)
                                this.keepScreenOn = keepScreenOn
                                attachSession(activeTab.session)
                                viewHolder.view = this
                                lastAttachedSession = activeTab.session
                                lastAttachedPalette = palette
                                PiTerminalManager.attachView(this, palette)
                                post { requestFocus() }
                            }
                        }
                    },
                    update = { host ->
                        val view = host.terminalView
                        viewHolder.view = view
                        if (lastBgArgb != bgArgb) {
                            host.setBackgroundColor(bgArgb)
                            view.setBackgroundColor(bgArgb)
                            lastBgArgb = bgArgb
                        }
                        if (view.keepScreenOn != keepScreenOn) {
                            view.keepScreenOn = keepScreenOn
                        }
                        val sessionChanged = view.currentSession !== activeTab.session
                        if (sessionChanged) {
                            view.attachSession(activeTab.session)
                        }
                        val fontTag = Pair(textSizePx, codeFontRes)
                        if (view.tag != fontTag) {
                            view.setTextSize(textSizePx)
                            view.setTypeface(typeface)
                            view.tag = fontTag
                        }
                        // 仅在会话或主题真实变化时才重新绑定与刷新，避免吐司淡出 / Ctrl 切换 / 标题更新
                        // 触发 Compose 重组后无谓调用 onScreenUpdated() 导致终端画面闪烁乱跳。
                        if (sessionChanged || lastAttachedSession !== activeTab.session || lastAttachedPalette != palette) {
                            lastAttachedSession = activeTab.session
                            lastAttachedPalette = palette
                            PiTerminalManager.attachView(view, palette)
                        }
                    },
                )
            } else if (spawning) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    PiSpinner(
                        size = 24.dp,
                        strokeWidth = 2.dp,
                        color = palette.accent,
                    )
                    Text(
                        text = tr("正在启动终端…", "Starting terminal…"),
                        color = palette.foreground.copy(alpha = 0.75f),
                        fontSize = 13.sp,
                    )
                }
            } else {
                TerminalEmptyOrErrorState(
                    palette = palette,
                    error = lastError,
                    onLaunch = { PiTerminalManager.createTab(context) },
                    modifier = Modifier.align(Alignment.Center),
                )
            }

            // 悬浮轻提示胶囊（OSC 52 复制、缩放字号等反馈）
            androidx.compose.animation.AnimatedVisibility(
                visible = toastMessage != null,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 10.dp),
            ) {
                val msg = toastMessage ?: return@AnimatedVisibility
                Box(
                    modifier = Modifier
                        .piSurface(
                            depth = PiDepth.Floating,
                            shape = RoundedCornerShape(8.dp),
                            containerColor = palette.chromeBg.copy(alpha = 0.95f),
                            borderColor = palette.border,
                            borderWidth = 0.5.dp,
                        )
                        .padding(horizontal = 12.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = msg,
                        color = palette.foreground,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }

        // 进程已退出横幅（用户输 exit 或命令结束后一键重启或关闭标签）
        if (activeTab != null && !activeTab.running) {
            ExitedBanner(
                palette = palette,
                exitCode = activeTab.exitCode,
                onRestart = { PiTerminalManager.restartTab(context, activeTab.id) },
                onClose = { PiTerminalManager.closeTab(activeTab.id) },
            )
        }

        // 底部辅助键条（位于软键盘上方）
        TerminalKeyBar(
            palette = palette,
            ctrlState = ctrlState,
            altState = altState,
            rows = keyBarRows,
            onModifierTap = { mod ->
                when (mod) {
                    StickyModifier.Ctrl -> ctrlState = if (ctrlState == ModifierState.Off) ModifierState.Armed else ModifierState.Off
                    StickyModifier.Alt -> altState = if (altState == ModifierState.Off) ModifierState.Armed else ModifierState.Off
                }
            },
            onModifierDoubleTap = { mod ->
                when (mod) {
                    StickyModifier.Ctrl -> ctrlState = if (ctrlState == ModifierState.Locked) ModifierState.Off else ModifierState.Locked
                    StickyModifier.Alt -> altState = if (altState == ModifierState.Locked) ModifierState.Off else ModifierState.Locked
                }
            },
            onKey = { key ->
                val view = viewHolder.view ?: return@TerminalKeyBar
                val ctrlDown = ctrlState.isActive || (key.termuxKeyMod and KeyHandler.KEYMOD_CTRL) != 0
                val altDown = altState.isActive || (key.termuxKeyMod and KeyHandler.KEYMOD_ALT) != 0
                var mods = key.termuxKeyMod
                if (ctrlDown) mods = mods or KeyHandler.KEYMOD_CTRL
                if (altDown) mods = mods or KeyHandler.KEYMOD_ALT

                val ch = key.character
                if (ch != null) {
                    view.inputCodePoint(ch.code, ctrlDown, altDown)
                } else if (key.androidKeyCode != KeyEvent.KEYCODE_UNKNOWN) {
                    if (!view.handleKeyCode(key.androidKeyCode, mods)) {
                        view.onKeyDown(key.androidKeyCode, KeyEvent(KeyEvent.ACTION_DOWN, key.androidKeyCode))
                    }
                }

                if (ctrlState == ModifierState.Armed) ctrlState = ModifierState.Off
                if (altState == ModifierState.Armed) altState = ModifierState.Off
            },
            onPaste = { PiTerminalManager.pasteToActive(context) },
        )
    }
}

class TerminalViewRef {
    var view: TerminalView? = null
}

@Composable
private fun ExitedBanner(
    palette: TerminalPalette,
    exitCode: Int?,
    onRestart: () -> Unit,
    onClose: () -> Unit,
) {
    val label = if (exitCode != null) {
        tr("进程已退出 (退出码 $exitCode)", "Process exited (code $exitCode)")
    } else {
        tr("进程已结束", "Process ended")
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.chromeBg)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            color = palette.foreground.copy(alpha = 0.78f),
            fontSize = 12.sp,
            modifier = Modifier.weight(1f),
        )
        SmallBannerButton(
            label = tr("重启", "Restart"),
            icon = PiIcons.Refresh,
            accent = true,
            palette = palette,
            onClick = onRestart,
        )
        SmallBannerButton(
            label = tr("关闭", "Close"),
            icon = PiIcons.Close,
            accent = false,
            palette = palette,
            onClick = onClose,
        )
    }
}

@Composable
private fun SmallBannerButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    accent: Boolean,
    palette: TerminalPalette,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(7.dp)
    val bg = if (accent) palette.accent.copy(alpha = 0.18f) else palette.chip
    val fg = if (accent) palette.accent else palette.foreground.copy(alpha = 0.85f)
    Row(
        modifier = Modifier
            .piInteractiveSurface(
                depth = PiDepth.Flat,
                shape = shape,
                containerColor = bg,
                borderColor = if (accent) palette.accent.copy(alpha = 0.4f) else palette.border,
                borderWidth = 0.5.dp,
                pressedScale = PiMotion.pressScale,
                haptic = PiHaptic.Tick,
                onClick = onClick,
            
            )
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(14.dp))
        Text(label, color = fg, fontSize = 12.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun TerminalEmptyOrErrorState(
    palette: TerminalPalette,
    error: String?,
    onLaunch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    PiEmptyState(
        illustration = PiIllustrationScene.Terminal,
        title = if (error != null) {
            tr("终端启动失败", "Failed to start terminal")
        } else {
            tr("暂无活动终端", "No active terminal")
        },
        body = error.orEmpty(),
        modifier = modifier,
        action = {
            val shape = RoundedCornerShape(10.dp)
            Row(
                modifier = Modifier
                    .piInteractiveSurface(
                        depth = PiDepth.Flat,
                        shape = shape,
                        containerColor = palette.accent.copy(alpha = 0.18f),
                        borderColor = palette.accent.copy(alpha = 0.5f),
                        borderWidth = 0.5.dp,
                        pressedScale = PiMotion.pressScale,
                        haptic = PiHaptic.Confirm,
                        onClick = onLaunch,
                    
                    )
                    .padding(horizontal = 16.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(PiIcons.Refresh, contentDescription = null, tint = palette.accent, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    text = tr("新建终端会话", "New Terminal Session"),
                    color = palette.accent,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        },
    )
}

/**
 * 承载 Termux `final class TerminalView` 的防抖容器：
 * `WindowInsets.ime` 弹出/收起动画期间每帧都会改变容器高度，若每帧直接把新高度传给
 * `TerminalView`，会连发二三十次 `TIOCSWINSZ + SIGWINCH`，导致 Shell 提示符重复、TUI 乱跳。
 * 首次布局或宽度变化（横竖屏/分屏）立即提交尺寸；连续纯高度变化先保持已提交高度并做
 * 110ms 防抖合并，等键盘动画停稳后一次性重排 `TerminalView`。
 */
private class PiTerminalHostFrame(context: Context) : FrameLayout(context) {
    val terminalView = TerminalView(context, null)

    private var committedWidth = 0
    private var committedHeight = 0
    private var latestHeight = 0
    private var pendingCommit: Runnable? = null

    init {
        addView(
            terminalView,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        if (w <= 0 || h <= 0) return

        val immediate = committedWidth <= 0 || committedHeight <= 0 || w != committedWidth
        if (immediate) {
            pendingCommit?.let { removeCallbacks(it) }
            pendingCommit = null
            committedWidth = w
            committedHeight = h
            latestHeight = h
        } else if (h != committedHeight) {
            latestHeight = h
            pendingCommit?.let { removeCallbacks(it) }
            val task = Runnable {
                pendingCommit = null
                if (isAttachedToWindow && latestHeight > 0 && committedHeight != latestHeight) {
                    committedHeight = latestHeight
                    requestLayout()
                }
            }
            pendingCommit = task
            postDelayed(task, 110L)
        } else {
            // 回弹回已提交高度时取消待定重排
            pendingCommit?.let { removeCallbacks(it) }
            pendingCommit = null
            latestHeight = h
        }

        terminalView.measure(
            MeasureSpec.makeMeasureSpec(committedWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(committedHeight, MeasureSpec.EXACTLY),
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        if (committedWidth > 0 && committedHeight > 0) {
            terminalView.layout(0, 0, committedWidth, committedHeight)
        }
    }

    override fun onDetachedFromWindow() {
        pendingCommit?.let { removeCallbacks(it) }
        pendingCommit = null
        super.onDetachedFromWindow()
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

internal fun isSoftKeyboardVisible(view: View?): Boolean {
    if (view == null) return false
    return ViewCompat.getRootWindowInsets(view)
        ?.isVisible(WindowInsetsCompat.Type.ime()) == true
}

internal fun showSoftKeyboard(context: Context, view: TerminalView) {
    view.requestFocus()
    val window = context.findActivity()?.window
    if (window != null) {
        WindowInsetsControllerCompat(window, view).show(WindowInsetsCompat.Type.ime())
    }
    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
    imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
}

internal fun hideSoftKeyboard(context: Context, view: TerminalView?) {
    val activity = context.findActivity()
    val target = view ?: activity?.currentFocus ?: activity?.window?.decorView ?: return
    target.clearFocus()
    val window = activity?.window
    if (window != null) {
        WindowInsetsControllerCompat(window, target).hide(WindowInsetsCompat.Type.ime())
    }
    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
    imm?.hideSoftInputFromWindow(target.windowToken, 0)
}

internal fun toggleSoftKeyboard(context: Context, view: TerminalView?, fromMenu: Boolean = false) {
    val target = view ?: return
    val visibleNow = isSoftKeyboardVisible(target)
    val runToggle = Runnable {
        if (visibleNow) {
            hideSoftKeyboard(context, target)
        } else {
            showSoftKeyboard(context, target)
        }
    }
    if (fromMenu) {
        // 等待弹出菜单窗口完成销毁，避免焦点回流抢占收起软键盘的调用。
        target.postDelayed(runToggle, 80L)
    } else {
        runToggle.run()
    }
}
