package app.pi.ui.screens

import app.pi.ui.components.PiStateBasicTextField

import app.pi.concurrency.runSuspendCatching
import app.pi.concurrency.rethrowIfCancellation
import app.pi.ui.theme.PiPredictiveBackHandler
import app.pi.ui.theme.piPredictiveBackTransform
import app.pi.ui.theme.rememberPiPredictiveBackState

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.print.PrintAttributes
import android.print.PrintManager
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import app.pi.ui.components.PiIcons
import app.pi.ui.components.PiSpinner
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.webkit.WebViewAssetLoader
import app.pi.bridge.AppFileExport
import app.pi.bridge.DeviceActionException
import app.pi.bridge.rasterizeSvg
import app.pi.i18n.tr
import app.pi.ui.blocks.PiImageViewerSource
import app.pi.ui.blocks.PiImageViewerSurface
import app.pi.ui.blocks.PiMediaPlayerSurface
import app.pi.ui.components.ConfigurePiDialogWindow
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiDialog
import app.pi.ui.components.PiDialogAction
import app.pi.ui.components.PiDialogActions
import app.pi.ui.components.PiDialogBody
import app.pi.ui.components.PiDialogTitle
import app.pi.ui.components.PiEmptyState
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiIcon
import app.pi.ui.components.PiIconSize
import app.pi.ui.components.PiIllustrationScene
import app.pi.ui.components.PiType
import app.pi.ui.components.piClickable
import app.pi.ui.components.piInteractiveSurface
import app.pi.ui.components.piSurface
import app.pi.ui.components.piInteractiveBackground
import app.pi.ui.render.PiCodeLanguage
import app.pi.ui.render.PiCodeSpan
import app.pi.ui.render.PiFastCodeHighlighter
import app.pi.ui.render.PiSyntaxToken
import app.pi.ui.render.color
import app.pi.ui.theme.PiPalette
import app.pi.ui.render.rich.svg.PiWebViewBootstrap
import app.pi.ui.settings.PiSettingsMetrics
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.ProvidePiUiScale
import app.pi.ui.theme.StateChip
import app.pi.ui.theme.StateTone
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import app.pi.ui.components.PiCardGroupMetrics
import app.pi.ui.components.PiCardGroupPosition
import app.pi.ui.components.PiCardGroupRow
import app.pi.ui.components.PiSheetChromeMetrics


// ------------------------------------------------------------------ Editor ----

@Composable
internal fun EditorBody(
    draft: String,
    onDraftChange: (String) -> Unit,
    saving: Boolean,
) {
    var value by remember { mutableStateOf(TextFieldValue(draft)) }
    val history = remember { EditorHistory() }
    var showLines by remember { mutableStateOf(false) }
    var wrap by remember { mutableStateOf(true) }
    var findOpen by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var layout by remember { mutableStateOf<androidx.compose.ui.text.TextLayoutResult?>(null) }
    val pageScroll = rememberScrollState()
    val editorFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    val uiScope = rememberCoroutineScope()

    val matches = remember(findOpen, query, value.text) {
        if (!findOpen || query.isEmpty()) {
            0
        } else {
            var n = 0
            var at = value.text.indexOf(query, 0, ignoreCase = true)
            while (at >= 0 && n < 9_999) {
                n++
                at = value.text.indexOf(query, at + query.length, ignoreCase = true)
            }
            n
        }
    }

    fun findStep(forward: Boolean) {
        if (query.isEmpty()) return
        val t = value.text
        var at = if (forward) {
            t.indexOf(query, value.selection.max, ignoreCase = true)
        } else {
            val from = value.selection.min - 1
            if (from < 0) -1 else t.lastIndexOf(query, from, ignoreCase = true)
        }
        if (at < 0) {
            at = if (forward) t.indexOf(query, 0, ignoreCase = true) else t.lastIndexOf(query, ignoreCase = true)
        }
        if (at < 0) return
        value = value.copy(selection = androidx.compose.ui.text.TextRange(at, at + query.length))
        val lr = layout
        if (lr != null && at <= lr.layoutInput.text.length) {
            val top = lr.getLineTop(lr.getLineForOffset(at))
            uiScope.launch { pageScroll.animateScrollTo((top - 160f).coerceAtLeast(0f).toInt()) }
        }
        runSuspendCatching { editorFocus.requestFocus() }
    }

    LaunchedEffect(draft) {
        if (draft != value.text) {
            value = TextFieldValue(draft)
            history.clear()
        }
    }

    fun apply(next: TextFieldValue) {
        val old = value
        if (next.text == old.text) {
            value = next
            return
        }
        var out = next
        val c = next.selection.start
        if (next.selection.collapsed && next.text.length == old.text.length + 1 &&
            c > 0 && next.text[c - 1] == '\n'
        ) {
            var ls = c - 1
            while (ls > 0 && next.text[ls - 1] != '\n') ls--
            var e = ls
            while (e < c - 1 && (next.text[e] == ' ' || next.text[e] == '\t')) e++
            if (e > ls) {
                val indent = next.text.substring(ls, e)
                out = TextFieldValue(
                    next.text.substring(0, c) + indent + next.text.substring(c),
                    androidx.compose.ui.text.TextRange(c + indent.length),
                )
            }
        }
        history.record(old, android.os.SystemClock.uptimeMillis())
        value = out
        onDraftChange(out.text)
    }

    fun insert(open: String, close: String = "") {
        if (saving) return
        val t = value.text
        val s = value.selection.min
        val e = value.selection.max
        val picked = t.substring(s, e)
        val text = t.substring(0, s) + open + picked + close + t.substring(e)
        val caret = if (picked.isEmpty()) s + open.length else s + open.length + picked.length + close.length
        apply(TextFieldValue(text, androidx.compose.ui.text.TextRange(caret)))
    }

    fun applyHistory(next: TextFieldValue?) {
        if (next != null) {
            value = next
            onDraftChange(next.text)
        }
    }

    Column(Modifier.fillMaxSize()) {
        BoxWithConstraints(
            Modifier.weight(1f).fillMaxWidth(),
        ) {
            val minCard = maxHeight * 0.9f
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(pageScroll)
                    .padding(
                        horizontal = PiSettingsMetrics.pageHorizontal,
                        vertical = PiSettingsMetrics.cardPadding,
                    ),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = minCard)
                        .piInteractiveSurface(
                            depth = PiDepth.Flat,
                            shape = RoundedCornerShape(WsShape.medium),
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            borderColor = PiTheme.palette.borderAccent,
                            borderWidth = PiSettingsMetrics.hairline,
                            enabled = !saving,
                            pressedScale = PiMotion.pressScaleSubtle,
                            haptic = PiHaptic.None,
                            indication = null,
                        
                        ) { runSuspendCatching { editorFocus.requestFocus() } }
                        .padding(PiSettingsMetrics.cardPadding),
                ) {
                    if (showLines) {
                        val lr = layout
                        val gutter = remember(lr) {
                            if (lr == null) {
                                "1"
                            } else {
                                val src = lr.layoutInput.text.text
                                buildString {
                                    var n = 0
                                    for (i in 0 until lr.lineCount) {
                                        val st = lr.getLineStart(i)
                                        if (i == 0 || (st > 0 && st <= src.length && src[st - 1] == '\n')) {
                                            n++
                                            append(n)
                                        }
                                        if (i < lr.lineCount - 1) append('\n')
                                    }
                                }
                            }
                        }
                        Text(
                            gutter,
                            modifier = Modifier.padding(end = 10.dp),
                            style = PiTheme.text.code.copy(
                                color = PiTheme.palette.muted,
                                textAlign = TextAlign.End,
                            ),
                        )
                    }
                    Box(
                        Modifier
                            .weight(1f)
                            .then(if (wrap) Modifier else Modifier.horizontalScroll(rememberScrollState())),
                    ) {
                        PiStateBasicTextField(
                            value = value,
                            onValueChange = { apply(it) },
                            modifier = (if (wrap) Modifier.fillMaxWidth() else Modifier)
                                .focusRequester(editorFocus),
                            enabled = !saving,
                            onTextLayout = { layout = it },
                            textStyle = PiTheme.text.code.copy(color = MaterialTheme.colorScheme.onSurface),
                            cursorBrush = androidx.compose.ui.graphics.SolidColor(PiTheme.palette.accent),
                        )
                    }
                }
                Text(
                    if (saving) tr("正在保存文件…", "Saving file…") else tr("未保存离开时会先提醒确认。", "You'll be prompted before leaving with unsaved changes."),
                    modifier = Modifier.padding(top = PiSpacing.inline),
                    style = PiTheme.text.meta,
                    color = PiTheme.palette.muted,
                )
            }
        }
        if (findOpen) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceDim)
                    .padding(horizontal = PiSettingsMetrics.pageHorizontal),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PiStateBasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                        .wrapContentHeight(Alignment.CenterVertically),
                    singleLine = true,
                    textStyle = PiTheme.text.mono.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(PiTheme.palette.accent),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        imeAction = androidx.compose.ui.text.input.ImeAction.Search,
                    ),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                        onSearch = { findStep(true) },
                    ),
                    decorationBox = { inner ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (query.isEmpty()) {
                                Text(tr("查找", "Find"), style = PiTheme.text.mono, color = PiTheme.palette.muted)
                            }
                            inner()
                        }
                    },
                )
                Text(
                    if (query.isEmpty()) "" else if (matches == 0) tr("无结果", "No matches") else tr("$matches 处", if (matches == 1) "1 match" else "$matches matches"),
                    style = PiTheme.text.meta,
                    color = PiTheme.palette.muted,
                    maxLines = 1,
                )
                EditorKey("↑", enabled = matches > 0) { findStep(false) }
                EditorKey("↓", enabled = matches > 0) { findStep(true) }
            }
        }
        Row(
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceDim)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val canUndo = history.canUndo
            val canRedo = history.canRedo
            EditorKey(tr("查找", "Find"), enabled = true, active = findOpen) { findOpen = !findOpen }
            EditorKey(tr("行号", "Lines"), enabled = true, active = showLines) { showLines = !showLines }
            EditorKey(tr("换行", "Wrap"), enabled = true, active = wrap) { wrap = !wrap }
            EditorKey(tr("撤销", "Undo"), enabled = canUndo && !saving) { applyHistory(history.undo(value)) }
            EditorKey(tr("重做", "Redo"), enabled = canRedo && !saving) { applyHistory(history.redo(value)) }
            EditorKey("Tab", enabled = !saving) { insert("  ") }
            for ((o, c) in EDITOR_PAIRS) {
                EditorKey(o + c, enabled = !saving) { insert(o, c) }
            }
            for (ch in EDITOR_SYMBOLS) {
                EditorKey(ch, enabled = !saving) { insert(ch) }
            }
        }
    }
}

private val EDITOR_PAIRS = listOf("(" to ")", "{" to "}", "[" to "]", "\"" to "\"", "'" to "'", "`" to "`")
private val EDITOR_SYMBOLS = listOf(":", ";", "=", "<", ">", "/", "#", "-", "_", "$")

@Composable
private fun EditorKey(label: String, enabled: Boolean, active: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier
            .height(44.dp)
            .widthIn(min = 44.dp)
            .piClickable(
                enabled = enabled,
                pressedScale = PiMotion.pressScale,
                haptic = PiHaptic.Tick,
                onClick = onClick,
            )
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = PiTheme.text.mono,
            color = when {
                !enabled -> PiTheme.palette.muted
                active -> PiTheme.palette.accent
                else -> MaterialTheme.colorScheme.onSurface
            },
            maxLines = 1,
        )
    }
}

private class EditorHistory {
    private val undoStack = ArrayDeque<TextFieldValue>()
    private val redoStack = ArrayDeque<TextFieldValue>()
    private var chars = 0L
    private var lastAt = 0L
    private var version by mutableIntStateOf(0)

    val canUndo: Boolean get() = version >= 0 && undoStack.isNotEmpty()
    val canRedo: Boolean get() = version >= 0 && redoStack.isNotEmpty()

    fun record(before: TextFieldValue, now: Long) {
        if (undoStack.isEmpty() || now - lastAt > 700L) {
            undoStack.addLast(before)
            chars += before.text.length
        }
        lastAt = now
        redoStack.clear()
        while (chars > 6_000_000L && undoStack.size > 1) {
            chars -= undoStack.removeFirst().text.length
        }
        version++
    }

    fun undo(current: TextFieldValue): TextFieldValue? {
        val prev = undoStack.removeLastOrNull() ?: return null
        chars -= prev.text.length
        redoStack.addLast(current)
        lastAt = 0L
        version++
        return prev
    }

    fun redo(current: TextFieldValue): TextFieldValue? {
        val next = redoStack.removeLastOrNull() ?: return null
        undoStack.addLast(current)
        chars += current.text.length
        lastAt = 0L
        version++
        return next
    }

    fun clear() {
        undoStack.clear()
        redoStack.clear()
        chars = 0L
        lastAt = 0L
        version++
    }
}

