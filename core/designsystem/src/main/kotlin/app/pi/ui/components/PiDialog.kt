package app.pi.ui.components

import android.animation.ValueAnimator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.ProvidePiUiScale
import app.pi.ui.theme.contrastOn
import app.pi.ui.theme.piIsShortWindow
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The one dialog shell the app draws, to v2's `.b-dlg`
 * (`design-demos/direction-b-v2.html:152`, used by every dialog on the board:
 * `phone24`, `phone25`, `phone39`, `phone45`, `phone55`–`phone58`).
 *
 * ## Why this file exists
 *
 * Two dialog shells were in use and they disagreed on the one value that is
 * visible on every dialog: the background. The settings shell
 * (`PiSettingsDialog`, an M3 `AlertDialog`) painted `surfaceContainerLow`
 * (`--surf-low`), the extension shell (a hand-drawn `Dialog` + `Surface`) painted
 * `surfaceContainerHigh` (`--surf-high`). The board is unambiguous — `.b-dlg` is
 * `background:var(--surf-high)` with a `1px solid var(--border-muted)` border — so
 * the settings shell was the wrong one, and the two call sites now share this
 * shell instead of each carrying their own numbers.
 *
 * ## What it draws, and why it is not an `AlertDialog`
 *
 * `06-v2-construction-reference.md` §2 「对话框：最大宽 330、圆角 14、
 * `padding:18px 16px 12px`」plus `.b-dlgwrap`'s `padding:22px`, and §2's
 * 「scrim 一律 `rgba(0,0,0,.32)`」. An M3 `AlertDialog` cannot carry three of those:
 *
 *  - it has **no** border slot, and `Modifier.border` on its `modifier` is drawn
 *    under its own `surface` background (the background modifier comes later in
 *    the chain), so the 1px rule v2 draws on every dialog is unreachable;
 *  - its width is content-driven inside the 280–560 M3 range, while v2's shell is
 *    always `min(330, screen - 44)` — 330 on a 412-wide phone, whatever the copy
 *    inside;
 *  - its buttons are M3 `TextButton`s (40dp tall, ripple), while v2's are a plain
 *    `padding:7px 12px; border-radius:8` text ([PiDialogAction]).
 *
 * The scrim is drawn here too, rather than left to the platform. A Compose
 * `Dialog`'s window dim is whatever the theme's `backgroundDimAmount` happens to
 * be (the activity theme is `@android:style/Theme.Material.NoActionBar`, and
 * `androidx.compose.ui.R.style.DialogWindowTheme` declares no parent), so relying
 * on it means the app's scrim is a value nobody chose. Drawing it makes it v2's
 * 0.32 and lets [PiDialog] state that; the window's own dim is cleared so the two
 * cannot stack.
 *
 * ## What it does not change
 *
 * No colour is invented: the surface is `surfaceContainerHigh`, the border is
 * `borderMuted`, the scrim is `colorScheme.scrim` at the board's 0.32, and the
 * action colours come from [PiDialogAction]. No shadow, as v2 requires.
 *
 * @param onDismissRequest a tap on the scrim or the back gesture. Callers that
 *   answer a request (the extension dialogs) must treat it as a real answer, not
 *   as "close a window" — see `ExtensionDialogs.kt`.
 */
@Composable
fun PiDialog(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val currentOnDismiss by rememberUpdatedState(onDismissRequest)
    val isDark = PiTheme.isDark
    var dismissTrigger by remember { mutableStateOf<(() -> Unit)?>(null) }
    Dialog(
        onDismissRequest = { dismissTrigger?.invoke() ?: currentOnDismiss() },
        // Spelled out because every flag is load-bearing: back and outside tap
        // dismiss, width is not constrained by platform defaults, and edge-to-edge
        // lets the scrim cover status and navigation bars seamlessly.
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
            // Start visibly above 0f and snap to 1f in finally so an interrupted animation
            // can never leave a transparent touch-blocking dialog window on screen.
            val enter = remember { Animatable(if (animEnabled) 0.15f else 1f) }
            var dismissing by remember { mutableStateOf(false) }
            var dismissJob by remember { mutableStateOf<Job?>(null) }

            fun runDismissAnimation() {
                if (dismissing) return
                dismissJob?.cancel()
                dismissJob = scope.launch {
                    dismissing = true
                    try {
                        if (animEnabled) {
                            enter.animateTo(
                                targetValue = 0f,
                                animationSpec = tween(durationMillis = PiMotion.durationFast, easing = PiMotion.accelerate),
                            )
                        }
                        currentOnDismiss()
                        delay(180L)
                        enter.animateTo(
                            targetValue = 1f,
                            animationSpec = PiMotion.standard(),
                        )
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

            LaunchedEffect(Unit) {
                if (animEnabled) {
                    try {
                        enter.animateTo(1f, PiMotion.standard())
                    } finally {
                        if (!dismissing) enter.snapTo(1f)
                    }
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        alpha = if (dismissing) {
                            enter.value.coerceIn(0f, 1f)
                        } else {
                            (0.35f + 0.65f * enter.value).coerceIn(0f, 1f)
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                // Backdrop scrim as lower sibling: outside taps run smooth exit; card taps
                // never leak through and never consume child pointer events.
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .background(MaterialTheme.colorScheme.scrim.copy(alpha = PiDialogScrimAlpha))
                        .clickable(
                            interactionSource = null,
                            indication = null,
                            onClick = animatedDismiss,
                        ),
                )
                val shortWindow = piIsShortWindow()
                Column(
                    modifier = modifier
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .imePadding()
                        .padding(
                            horizontal = PiDialogWrapPadding,
                            vertical = if (shortWindow) 8.dp else PiDialogWrapPadding,
                        )
                        .widthIn(max = PiDialogMaxWidth)
                        .fillMaxWidth()
                        .graphicsLayer {
                            val s = 0.96f + 0.04f * enter.value
                            scaleX = s
                            scaleY = s
                        }
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    awaitPointerEvent()
                                }
                            }
                        }
                        .piSurface(
                            depth = PiDepth.Overlay,
                            shape = PiDialogShape,
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            borderColor = PiTheme.palette.borderMuted.copy(alpha = 0.65f),
                            borderWidth = PiDialogHairline,
                        )
                        .padding(PiDialogContentPadding),
                    content = content,
                )
            }
        }
    }
}

/**
 * v2's dialog title: `t15 w6` (`direction-b-v2.html:692` — the `Dialog` heading
 * row), with the optional leading glyph the danger/approval dialogs carry at
 * `gap:7`.
 */
@Composable
fun PiDialogTitle(
    title: String,
    modifier: Modifier = Modifier,
    glyph: String? = null,
    glyphTone: Color = PiTheme.palette.muted,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(PiDialogTitleGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (glyph != null) {
            Text(
                text = glyph,
                style = PiTheme.text.mono,
                color = glyphTone,
            )
        }
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/**
 * v2's dialog body paragraph: `t14 c-text`, `margin-top:10`, `line-height:1.62`
 * (`direction-b-v2.html:694`).
 *
 * [mono] switches the paragraph to the machine face, for the bodies that *are* machine
 * output rather than a sentence — a path being deleted, the workspace being removed
 * (`rule #7`, `docs/pi-android-ui-spec.md` §1: 人写给人的用系统字体；机器输出的用等宽).
 * The board draws exactly that split in its own sheets: the file menu's subtitle is
 * `<span className="mono">{menu.path}</span>` while its footer is plain copy
 * (`design-demos/workspace-final.html:1622-1623`).
 *
 * It is one flag rather than a `TextStyle` parameter on purpose: the two states differ in
 * *family* only, and every caller's choice is "is this a path or a sentence".
 */
@Composable
fun PiDialogBody(text: String, modifier: Modifier = Modifier, mono: Boolean = false) {
    Spacer(Modifier.height(PiDialogControlGap))
    Text(
        text = text,
        modifier = modifier,
        style = if (mono) PiTheme.text.mono else MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurface,
    )
}

/**
 * The row of dialog actions: right-aligned, `gap:6`, `margin-top:14`
 * (`direction-b-v2.html:695`).
 */
@Composable
fun PiDialogActions(content: @Composable () -> Unit) {
    Spacer(Modifier.height(PiDialogActionGap))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(PiDialogActionGapInner, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        content()
    }
}

/**
 * One dialog action: v2's `.press` (`direction-b-v2.html:700-702`) —
 * `padding:7px 12px`, `border-radius:8`, `t14`, `font-weight:600` and `accent` for
 * the primary one, `400` and the text colour for the secondary.
 *
 * [tone] is v2's own escape hatch for a primary that is not accent: the delete
 * confirmation paints 删除 `var(--error)` (`direction-b-v2.html:1964`), and its
 * refused (current-session) twin paints it `var(--muted)` (`:1963`).
 *
 * A **disabled** action is `muted`: `phone25` draws the refused delete that way
 * (the current session cannot be deleted), and muting it says "present, not
 * available" without turning it into a failure.
 *
 * The secondary action is deliberately not `error` for the same reason
 * `ExtensionDialogs` records: 拒绝 / 取消 is a legal answer.
 */
@Composable
fun PiDialogAction(
    label: String,
    onClick: () -> Unit,
    primary: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tone: Color? = null,
) {
    val palette = PiTheme.palette
    val accentColor = tone ?: palette.accent
    val bg = when {
        !primary -> PiSheetChromeMetrics.sheetControlBg
        !enabled -> palette.muted.copy(alpha = 0.22f)
        else -> accentColor
    }
    val fg = when {
        !enabled -> palette.muted
        primary -> palette.contrastOn(accentColor)
        tone != null -> tone
        else -> MaterialTheme.colorScheme.onSurface
    }
    val view = LocalView.current
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .piPressScale(interactionSource, pressedScale = PiMotion.pressScale, enabled = enabled)
            .height(PiDialogActionHeight)
            .graphicsLayer { alpha = if (enabled) 1f else 0.48f }
            .piSurface(
                depth = if (primary && enabled) PiDepth.Raised else PiDepth.Flat,
                shape = PiDialogActionShape,
                containerColor = bg,
                shadowColor = if (primary) accentColor else null,
                borderColor = if (primary) {
                    androidx.compose.ui.graphics.lerp(accentColor, Color.Black, 0.16f).copy(alpha = 0.26f)
                } else {
                    tone?.copy(alpha = 0.32f)
                },
            )
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                enabled = enabled,
                role = androidx.compose.ui.semantics.Role.Button,
                onClick = {
                    if (tone == palette.error) PiTactile.reject(view) else if (primary) PiTactile.confirm(view) else PiTactile.tick(view)
                    onClick()
                },
            )
            .padding(horizontal = PiDialogActionPaddingHorizontal),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge.copy(
                fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = fg,
            maxLines = 1,
        )
    }
}

@Composable
fun PiAutoFocus(requester: FocusRequester) {
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(requester) {
        withFrameNanos { }
        runCatching { requester.requestFocus() }
        keyboard?.show()
    }
}

/** Design System 3.0 modal dialog: harmonized 24dp ceramic shell matching PiSheet. */
private val PiDialogMaxWidth = 348.dp

private val PiDialogShape = PiShapes.dialog

private val PiDialogWrapPadding = 22.dp

private val PiDialogPaddingTop = 22.dp
private val PiDialogPaddingHorizontal = 20.dp
private val PiDialogPaddingBottom = 18.dp
private val PiDialogContentPadding = PaddingValues(
    start = PiDialogPaddingHorizontal,
    end = PiDialogPaddingHorizontal,
    top = PiDialogPaddingTop,
    bottom = PiDialogPaddingBottom,
)

private const val PiDialogScrimAlpha = 0.36f

private val PiDialogHairline = PiSpacing.hairlineThin

private val PiDialogTitleGap = 8.dp

private val PiDialogControlGap = 10.dp
private val PiDialogActionGap = 20.dp
private val PiDialogActionGapInner = 8.dp

private val PiDialogActionHeight = 40.dp
private val PiDialogActionPaddingHorizontal = 16.dp
private val PiDialogActionShape = PiShapes.button
