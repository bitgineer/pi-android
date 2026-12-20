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


// ------------------------------------------------------------------ Code / Text Viewer ----

@Composable
internal fun CodeBody(
    opened: WorkspaceOpen.Text,
    path: String,
    initialLine: Int?,
    loadingMore: Boolean,
    onLoadMoreLines: () -> Unit,
    onMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val palette = PiTheme.palette
    val scope = rememberCoroutineScope()
    val lines = opened.lines

    var wrapLines by remember(path) { mutableStateOf(true) }
    var searchOpen by remember(path) { mutableStateOf(false) }
    var searchQuery by remember(path) { mutableStateOf("") }
    var activeHitIdx by remember(path) { mutableIntStateOf(0) }
    val listState = rememberLazyListState()

    val matchingLineIndices = remember(searchOpen, searchQuery, lines) {
        val q = searchQuery.trim()
        if (!searchOpen || q.isEmpty()) emptyList()
        else lines.indices.filter { lines[it].contains(q, ignoreCase = true) }
    }
    val activeMatchedLineIndex = matchingLineIndices.getOrNull(activeHitIdx)

    LaunchedEffect(path, initialLine, lines.size) {
        val targetLine = initialLine ?: return@LaunchedEffect
        val idx = (targetLine - 1).coerceIn(0, (lines.size - 1).coerceAtLeast(0))
        if (lines.isNotEmpty()) {
            listState.scrollToItem((idx - 2).coerceAtLeast(0))
        }
    }

    LaunchedEffect(matchingLineIndices) {
        if (activeHitIdx >= matchingLineIndices.size) activeHitIdx = 0
    }

    fun stepSearch(delta: Int) {
        if (matchingLineIndices.isEmpty()) return
        val next = (activeHitIdx + delta + matchingLineIndices.size) % matchingLineIndices.size
        activeHitIdx = next
        val lineIdx = matchingLineIndices[next]
        scope.launch { listState.animateScrollToItem((lineIdx - 2).coerceAtLeast(0)) }
    }

    val lang = remember(path) { PiCodeLanguage.forPath(path) }
    val plainLines = remember(lines) { lines.map { AnnotatedString(it) } }
    val langSupported = remember(lang) { lang != null && PiFastCodeHighlighter.supports(lang) }
    val highlightedLines by produceState(
        initialValue = HighlightedCodeLines(
            lines = plainLines,
            languageKnown = langSupported,
        ),
        key1 = path,
        key2 = lines,
        key3 = palette,
    ) {
        if (lang == null || lines.isEmpty() || !langSupported) {
            value = HighlightedCodeLines(
                lines = plainLines,
                languageKnown = false,
            )
            return@produceState
        }
        value = withContext(Dispatchers.Default) {
            buildHighlightedCodeLines(lines, lang, palette)
        }
    }
    val baseColor = if (highlightedLines.languageKnown) palette.text else MaterialTheme.colorScheme.onSurface
    val maxDigits = remember(lines.size) { lines.size.coerceAtLeast(1).toString().length }
    val gutterWidth = remember(maxDigits) { (maxOf(3, maxDigits) * 9 + 12).dp }
    val horizontalScroll = rememberScrollState()

    Column(Modifier.fillMaxSize()) {
        // Compact viewer utility strip: line count, encoding, Find, Wrap, Copy
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .padding(horizontal = PiSettingsMetrics.pageHorizontal, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val lineStat = buildString {
                append(lines.size)
                if (opened.hasMore) {
                    if (opened.totalLines != null) append(" / ").append(opened.totalLines) else append("+")
                }
                append(tr(" 行", " lines"))
            }
            Text(
                text = lineStat,
                style = PiTheme.text.monoSmall,
                color = palette.muted,
                maxLines = 1,
            )
            if (!opened.charsetName.equals("UTF-8", ignoreCase = true)) {
                Text(
                    text = opened.charsetName,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    style = PiTheme.text.monoSmall,
                    color = palette.warning,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.weight(1f))
            ViewerStripButton(
                icon = PiIcons.Search,
                label = tr("查找", "Find"),
                active = searchOpen,
                onClick = {
                    searchOpen = !searchOpen
                    if (!searchOpen) searchQuery = ""
                },
            )
            ViewerStripButton(
                icon = PiIcons.WrapText,
                label = if (wrapLines) tr("折行", "Wrap") else tr("横滚", "Scroll"),
                active = !wrapLines,
                onClick = { wrapLines = !wrapLines },
            )
            ViewerStripButton(
                icon = PiIcons.Copy,
                label = tr("复制", "Copy"),
                active = false,
                onClick = {
                    val copied = copyToClipboard(context, lines.joinToString("\n"))
                    onMessage(if (copied) tr("已复制当前文本", "Copied loaded text") else tr("剪贴板不可用", "Clipboard unavailable"))
                },
            )
        }
        HorizontalDivider(thickness = PiSpacing.hairlineThin, color = palette.borderMuted.copy(alpha = 0.4f))

        if (opened.longLinesClipped) {
            WsNotice(
                text = tr(
                    "检测到超长单行（如压缩 JSON），已自动折叠超长部分以保证流畅浏览。",
                    "Long lines (e.g. minified JSON) were clipped for smooth scrolling.",
                ),
                tone = StateTone.Muted,
            )
        }

        AnimatedVisibility(
            visible = searchOpen,
            enter = expandVertically(
                animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
            ) + fadeIn(tween(150)),
            exit = shrinkVertically(
                animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
            ) + fadeOut(tween(120)),
        ) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .padding(horizontal = PiSettingsMetrics.pageHorizontal, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PiStateBasicTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        modifier = Modifier
                            .weight(1f)
                            .height(36.dp)
                            .wrapContentHeight(Alignment.CenterVertically),
                        singleLine = true,
                        textStyle = PiTheme.text.mono.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = androidx.compose.ui.graphics.SolidColor(palette.accent),
                        decorationBox = { inner ->
                            Box(contentAlignment = Alignment.CenterStart) {
                                if (searchQuery.isEmpty()) {
                                    Text(tr("在文件中查找…", "Find in file…"), style = PiTheme.text.mono, color = palette.muted)
                                }
                                inner()
                            }
                        },
                    )
                    if (searchQuery.isNotBlank()) {
                        Text(
                            text = if (matchingLineIndices.isEmpty()) tr("无命中", "0") else "${activeHitIdx + 1}/${matchingLineIndices.size}",
                            style = PiTheme.text.monoSmall,
                            color = palette.muted,
                            maxLines = 1,
                        )
                    }
                    Box(
                        Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .piClickable(
                                enabled = matchingLineIndices.isNotEmpty(),
                                pressedScale = PiMotion.pressScaleStrong,
                                haptic = PiHaptic.Tick,
                            ) { stepSearch(-1) },
                        contentAlignment = Alignment.Center,
                    ) {
                        PiIcon(PiIcons.ChevronUp, size = PiIconSize.Control, tint = palette.muted, contentDescription = tr("上一处", "Previous"))
                    }
                    Box(
                        Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .piClickable(
                                enabled = matchingLineIndices.isNotEmpty(),
                                pressedScale = PiMotion.pressScaleStrong,
                                haptic = PiHaptic.Tick,
                            ) { stepSearch(1) },
                        contentAlignment = Alignment.Center,
                    ) {
                        PiIcon(PiIcons.ChevronDown, size = PiIconSize.Control, tint = palette.muted, contentDescription = tr("下一处", "Next"))
                    }
                    Box(
                        Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .piClickable(
                                pressedScale = PiMotion.pressScaleStrong,
                                haptic = PiHaptic.Tick,
                            ) {
                                searchOpen = false
                                searchQuery = ""
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        PiIcon(PiIcons.Close, size = PiIconSize.Control, tint = palette.muted, contentDescription = tr("关闭查找", "Close find"))
                    }
                }
                HorizontalDivider(thickness = PiSpacing.hairlineThin, color = palette.borderMuted.copy(alpha = 0.4f))
            }
        }

        // Never wrap LazyColumn in SelectionContainer or apply horizontalScroll to LazyColumn itself:
        // both cause severe layout thrashing / ANRs on large JSON & source files.
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentPadding = PaddingValues(
                start = PiSettingsMetrics.pageHorizontal,
                end = PiSettingsMetrics.pageHorizontal,
                top = PiSettingsMetrics.rowPaddingVertical,
                bottom = PiSpacing.scrollBottom,
            ),
        ) {
            itemsIndexed(lines, key = { index, _ -> index }, contentType = { _, _ -> "code_line" }) { index, line ->
                val isInitialHighlight = initialLine != null && index == initialLine - 1
                val isSearchHighlight = activeMatchedLineIndex == index
                val rowHighlight = when {
                    isSearchHighlight -> palette.accent.copy(alpha = 0.18f)
                    isInitialHighlight -> palette.accent.copy(alpha = 0.12f)
                    else -> Color.Transparent
                }
                val displayLine = highlightedLines.lines.getOrNull(index) ?: AnnotatedString(line)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(rowHighlight)
                        .pointerInput(line) {
                            detectTapGestures(
                                onLongPress = {
                                    val copied = copyToClipboard(context, line)
                                    onMessage(
                                        if (copied) tr("已复制第 ${index + 1} 行", "Copied line ${index + 1}")
                                        else tr("剪贴板不可用", "Clipboard unavailable"),
                                    )
                                },
                            )
                        }
                        .padding(vertical = 1.dp),
                ) {
                    Text(
                        text = "${index + 1}",
                        modifier = Modifier
                            .width(gutterWidth)
                            .padding(end = 10.dp),
                        style = PiTheme.text.monoSmall,
                        color = if (isSearchHighlight || isInitialHighlight) palette.accent else palette.bodyOnTool,
                        textAlign = TextAlign.End,
                        maxLines = 1,
                    )
                    Text(
                        text = displayLine,
                        modifier = if (wrapLines) {
                            Modifier.weight(1f)
                        } else {
                            Modifier
                                .weight(1f)
                                .horizontalScroll(horizontalScroll)
                        },
                        style = PiTheme.text.code,
                        color = baseColor,
                        softWrap = wrapLines,
                    )
                }
            }
                if (opened.hasMore) {
                    item(key = "load-more-lines", contentType = "load_more") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 14.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            val remaining = opened.totalLines?.let { (it - lines.size).coerceAtLeast(0) }
                            val label = if (lines.size >= WorkspaceFiles.MAX_TEXT_LINES) {
                                tr("已达查看器上限（${WorkspaceFiles.MAX_TEXT_LINES} 行）", "Viewer limit reached (${WorkspaceFiles.MAX_TEXT_LINES} lines)")
                            } else if (remaining != null) {
                                tr("还有 $remaining 行未载入", "$remaining more lines remaining")
                            } else {
                                tr("大文件已流式载入前 ${lines.size} 行", "Streamed first ${lines.size} lines")
                            }
                            Text(
                                text = label,
                                modifier = Modifier.weight(1f),
                                style = PiTheme.text.meta,
                                color = palette.muted,
                            )
                            if (lines.size < WorkspaceFiles.MAX_TEXT_LINES) {
                                WsChip(
                                    text = if (loadingMore) tr("载入中…", "Loading…") else tr("再载入 ${WorkspaceFiles.TEXT_CHUNK_STEP} 行", "Load ${WorkspaceFiles.TEXT_CHUNK_STEP} more"),
                                    solid = true,
                                    onClick = if (loadingMore) null else onLoadMoreLines,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

private data class HighlightedCodeLines(
    val lines: List<AnnotatedString>,
    val languageKnown: Boolean,
)

/**
 * Lexes [lines] once off the Main thread and slices syntax spans into per-line [AnnotatedString]s
 * in a single O(lines + spans) sweep — avoiding the O(lines * totalSpans) cost of
 * `AnnotatedString.subSequence()` that freezes large JSON/source files.
 */
private fun buildHighlightedCodeLines(
    lines: List<String>,
    language: String,
    palette: PiPalette,
): HighlightedCodeLines {
    val code = lines.joinToString("\n")
    val highlight = PiFastCodeHighlighter.highlight(code, language)
    if (highlight.spans.isEmpty()) {
        return HighlightedCodeLines(
            lines = lines.map { AnnotatedString(it) },
            languageKnown = highlight.languageKnown,
        )
    }
    val spans = highlight.spans
    val result = ArrayList<AnnotatedString>(lines.size)
    var spanIdx = 0
    var lineStart = 0
    for (line in lines) {
        val lineEnd = lineStart + line.length
        while (spanIdx < spans.size && spans[spanIdx].end <= lineStart) {
            spanIdx++
        }
        var probe = spanIdx
        if (probe >= spans.size || spans[probe].start >= lineEnd) {
            result.add(AnnotatedString(line))
        } else {
            val annotated = buildAnnotatedString {
                append(line)
                while (probe < spans.size) {
                    val span = spans[probe]
                    if (span.start >= lineEnd) break
                    val localStart = (span.start - lineStart).coerceIn(0, line.length)
                    val localEnd = (span.end - lineStart).coerceIn(localStart, line.length)
                    if (localStart < localEnd) {
                        addStyle(viewerSpanStyle(span, palette), localStart, localEnd)
                    }
                    if (span.end <= lineEnd) {
                        probe++
                    } else {
                        break
                    }
                }
            }
            result.add(annotated)
            spanIdx = probe
        }
        lineStart = lineEnd + 1
    }
    return HighlightedCodeLines(lines = result, languageKnown = highlight.languageKnown)
}

private fun viewerSpanStyle(span: PiCodeSpan, palette: PiPalette): SpanStyle = when (span.token) {
    PiSyntaxToken.Emphasis -> SpanStyle(fontStyle = FontStyle.Italic)
    PiSyntaxToken.Strong -> SpanStyle(fontWeight = FontWeight.Bold)
    PiSyntaxToken.Link -> SpanStyle(color = palette.mdLink, textDecoration = TextDecoration.Underline)
    PiSyntaxToken.Comment -> SpanStyle(color = palette.syntaxComment, fontStyle = FontStyle.Italic)
    PiSyntaxToken.Keyword -> SpanStyle(color = palette.syntaxKeyword, fontWeight = FontWeight.Medium)
    else -> span.token.color(palette)?.let { SpanStyle(color = it) } ?: SpanStyle()
}

@Composable
internal fun ViewerStripButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val palette = PiTheme.palette
    Row(
        modifier = Modifier
            .piInteractiveBackground(
                color = if (active) palette.accent.copy(alpha = 0.14f) else Color.Transparent,
                shape = RoundedCornerShape(8.dp),
                pressedScale = PiMotion.pressScale,
                haptic = PiHaptic.Tick,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 7.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        PiIcon(
            icon = icon,
            size = PiIconSize.Inline,
            tint = if (active) palette.accent else palette.muted,
            contentDescription = label,
        )
        Text(
            text = label,
            style = PiTheme.text.meta,
            color = if (active) palette.accent else palette.muted,
            maxLines = 1,
        )
    }
}

