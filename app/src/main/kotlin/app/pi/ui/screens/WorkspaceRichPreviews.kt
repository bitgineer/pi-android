package app.pi.ui.screens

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


// ------------------------------------------------------------------ Markdown Preview ----

@Composable
internal fun MarkdownPreviewBody(
    opened: WorkspaceOpen.Text,
    loadingMore: Boolean,
    onLoadMoreLines: () -> Unit,
) {
    val source = remember(opened.lines) { opened.lines.joinToString("\n") }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(
                horizontal = PiSettingsMetrics.pageHorizontal + 2.dp,
                vertical = PiSettingsMetrics.cardPadding,
            ),
    ) {
        app.pi.ui.render.PiMarkdownText(
            markdown = source,
            modifier = Modifier.fillMaxWidth(),
            immediate = true,
        )
        if (opened.hasMore && opened.lines.size < WorkspaceFiles.MAX_TEXT_LINES) {
            Row(
                modifier = Modifier.padding(top = PiSettingsMetrics.cardPadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    tr("已显示前 ${opened.lines.size} 行", "Showing first ${opened.lines.size} lines"),
                    style = PiTheme.text.meta,
                    color = PiTheme.palette.muted,
                )
                WsChip(
                    text = if (loadingMore) tr("载入中…", "Loading…") else tr("继续载入", "Load more"),
                    solid = true,
                    onClick = if (loadingMore) null else onLoadMoreLines,
                )
            }
        }
        Spacer(Modifier.height(PiSpacing.scrollBottom))
    }
}

// ------------------------------------------------------------------ Native PDF Viewer ----

private class PdfSession(
    val pfd: ParcelFileDescriptor,
    val renderer: PdfRenderer,
    val mutex: Mutex = Mutex(),
) {
    val pageCount: Int = renderer.pageCount

    @Volatile
    var closed: Boolean = false
        private set

    /**
     * Marks the session closed and waits for any in-flight [PdfRenderer.Page] render holding
     * [mutex] to finish before closing the native [PdfRenderer] on [Dispatchers.IO].
     */
    suspend fun closeSafely() {
        closed = true
        withContext(Dispatchers.IO + NonCancellable) {
            mutex.withLock {
                runSuspendCatching { renderer.close() }
                runSuspendCatching { pfd.close() }
            }
        }
    }
}

@Composable
internal fun PdfPreviewBody(
    file: File,
    onOpenWithApp: () -> Unit,
    onExport: () -> Unit,
    onShare: () -> Unit,
) {
    val palette = PiTheme.palette
    val screenWidthDp = app.pi.ui.theme.piWindowWidthDp()
    val density = LocalDensity.current
    val targetWidthPx = remember(screenWidthDp, density) {
        with(density) { (screenWidthDp.dp - 28.dp).roundToPx() }.coerceIn(480, 1440)
    }

    var session by remember(file.absolutePath) { mutableStateOf<PdfSession?>(null) }
    var openError by remember(file.absolutePath) { mutableStateOf<String?>(null) }

    DisposableEffect(file.absolutePath) {
        onDispose {
            val toClose = session
            session = null
            if (toClose != null) {
                CoroutineScope(Dispatchers.IO).launch {
                    toClose.closeSafely()
                }
            }
        }
    }

    LaunchedEffect(file.absolutePath) {
        openError = null
        val prev = session
        session = null
        prev?.closeSafely()
        val openedRes = withContext(Dispatchers.IO) {
            runSuspendCatching {
                val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                try {
                    val renderer = PdfRenderer(pfd)
                    PdfSession(pfd, renderer)
                } catch (t: Throwable) {
                    t.rethrowIfCancellation()
                    runSuspendCatching { pfd.close() }
                    throw t
                }
            }
        }
        openedRes.fold(
            onSuccess = { session = it },
            onFailure = { err ->
                openError = err.message ?: err::class.java.simpleName
            },
        )
    }

    val active = session
    if (openError != null) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Spacer(Modifier.height(PiSettingsMetrics.notePaddingVertical))
            WsErrBlock(
                title = tr("无法内嵌渲染此 PDF", "Unable to Render PDF"),
                message = tr("该 PDF 可能已加密或格式不受系统渲染器支持，可直接交给外部应用打开。", "This PDF may be password-protected or unsupported by the system renderer. Open it with another app."),
                detail = openError,
                actions = {
                    WsErrAction(tr("用其他应用打开", "Open with Another App"), onClick = onOpenWithApp)
                    WsErrAction(tr("分享", "Share"), tone = palette.muted, onClick = onShare)
                },
            )
        }
        return
    }
    if (active == null) {
        LoadingBody()
        return
    }
    if (active.pageCount <= 0) {
        EmptyFileBody(file.name)
        return
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .padding(horizontal = PiSettingsMetrics.pageHorizontal, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PiIcon(
                PiIcons.FileText,
                size = PiIconSize.Control,
                tint = palette.muted,
                contentDescription = null,
            )
            Text(
                tr("共 ${active.pageCount} 页", "${active.pageCount} ${if (active.pageCount == 1) "page" else "pages"}"),
                style = PiTheme.text.meta,
                color = palette.muted,
            )
            Spacer(Modifier.weight(1f))
            WsErrAction(tr("外部打开", "Open Externally"), onClick = onOpenWithApp)
            WsErrAction(tr("分享", "Share"), tone = palette.muted, onClick = onShare)
            WsErrAction(tr("导出", "Export"), tone = palette.muted, onClick = onExport)
        }
        HorizontalDivider(thickness = PiSpacing.hairlineThin, color = palette.borderMuted.copy(alpha = 0.45f))

        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(
                horizontal = PiSettingsMetrics.pageHorizontal,
                vertical = 12.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(active.pageCount, key = { idx -> "pdf-page:$idx" }, contentType = { "pdf_page" }) { pageIndex ->
                PdfPageCard(
                    session = active,
                    pageIndex = pageIndex,
                    totalPages = active.pageCount,
                    targetWidthPx = targetWidthPx,
                )
            }
        }
    }
}

@Composable
private fun PdfPageCard(
    session: PdfSession,
    pageIndex: Int,
    totalPages: Int,
    targetWidthPx: Int,
) {
    val palette = PiTheme.palette
    var rendered by remember(session, pageIndex, targetWidthPx) { mutableStateOf<Bitmap?>(null) }
    var aspect by remember(session, pageIndex) { mutableFloatStateOf(0.707f) }

    DisposableEffect(session, pageIndex, targetWidthPx) {
        onDispose {
            // Release reference without synchronous recycle(): RenderThread may still be drawing
            // this Bitmap on the current frame; ART NativeAllocationRegistry frees it safely.
            rendered = null
        }
    }

    LaunchedEffect(session, pageIndex, targetWidthPx) {
        val result = withContext(Dispatchers.IO) {
            session.mutex.withLock {
                if (session.closed) return@withLock null
                runSuspendCatching {
                    session.renderer.openPage(pageIndex).use { page ->
                        val pw = page.width.coerceAtLeast(1)
                        val ph = page.height.coerceAtLeast(1)
                        val ratio = pw.toFloat() / ph.toFloat()
                        val bmpW = targetWidthPx
                        val bmpH = (bmpW / ratio).toInt().coerceIn(1, 3200)
                        val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
                        Canvas(bmp).drawColor(AndroidColor.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bmp to ratio
                    }
                }.getOrNull()
            }
        }
        if (result != null) {
            aspect = result.second
            rendered = result.first
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(aspect.coerceIn(0.35f, 3.0f))
                .piSurface(
                    depth = PiDepth.Card,
                    shape = RoundedCornerShape(10.dp),
                    containerColor = Color.White,
                    borderColor = palette.borderMuted.copy(alpha = 0.55f),
                    borderWidth = PiSpacing.hairlineThin,
                ),
            propagateMinConstraints = true,
        ) {
            val bmp = rendered
            if (bmp != null && !bmp.isRecycled) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = tr("PDF 第 ${pageIndex + 1} 页", "PDF page ${pageIndex + 1}"),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    PiSpinner(
                        size = 20.dp,
                        strokeWidth = 2.dp,
                        color = palette.muted,
                    )
                }
            }
        }
        Text(
            text = "${pageIndex + 1} / $totalPages",
            modifier = Modifier.align(Alignment.CenterHorizontally),
            style = PiTheme.text.monoSmall,
            color = palette.muted,
        )
    }
}

// ------------------------------------------------------------------ Native SVG Preview ----

@Composable
internal fun SvgPreviewBody(file: File) {
    val palette = PiTheme.palette
    val screenWidthDp = app.pi.ui.theme.piWindowWidthDp()
    val density = LocalDensity.current
    val targetWidthPx = remember(screenWidthDp, density) {
        with(density) { (screenWidthDp.dp * 2f).roundToPx() }.coerceIn(600, 2048)
    }
    var darkCanvas by remember(file.absolutePath) { mutableStateOf(false) }
    var scale by remember(file.absolutePath) { mutableFloatStateOf(1f) }
    var offsetX by remember(file.absolutePath) { mutableFloatStateOf(0f) }
    var offsetY by remember(file.absolutePath) { mutableFloatStateOf(0f) }

    val bitmapState by produceState<Pair<Bitmap?, Boolean>>(null to true, file.absolutePath, targetWidthPx) {
        val bmp = withContext(Dispatchers.IO) {
            runSuspendCatching { rasterizeSvg(file.readBytes(), targetWidthPx, allowUpscaleFactor = 4f) }.getOrNull()
        }
        value = bmp to false
    }

    val (bmp, loading) = bitmapState
    if (loading) {
        LoadingBody()
        return
    }
    if (bmp == null) {
        WsErrBlock(
            title = tr("SVG 预览失败", "Unable to Render SVG"),
            message = tr("可点击顶栏「源码」查看或编辑该 SVG 文件。", "Tap \"Source\" in the top bar to inspect or edit this SVG file."),
        )
        return
    }

    val canvasBg = if (darkCanvas) Color(0xFF16181D) else Color(0xFFF8F9FA)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(canvasBg)
            .pointerInput(file.absolutePath) {
                detectTransformGestures { _, pan, zoom, _ ->
                    val nextScale = (scale * zoom).coerceIn(0.75f, 6f)
                    scale = nextScale
                    if (nextScale > 1f) {
                        offsetX += pan.x
                        offsetY += pan.y
                    } else {
                        offsetX = 0f
                        offsetY = 0f
                    }
                }
            }
            .pointerInput(file.absolutePath) {
                detectTapGestures(
                    onDoubleTap = {
                        if (scale > 1.1f) {
                            scale = 1f
                            offsetX = 0f
                            offsetY = 0f
                        } else {
                            scale = 2.5f
                        }
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = file.name,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp)
                .graphicsLayer(
                    scaleX = scale,
                    scaleY = scale,
                    translationX = offsetX,
                    translationY = offsetY,
                ),
        )
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp)
                .piInteractiveSurface(
                    depth = PiDepth.Floating,
                    shape = RoundedCornerShape(999.dp),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f),
                    borderColor = palette.borderMuted.copy(alpha = 0.6f),
                    borderWidth = PiSpacing.hairlineThin,
                    pressedScale = PiMotion.pressScale,
                    haptic = PiHaptic.Tick,
                
                ) { darkCanvas = !darkCanvas },
            propagateMinConstraints = true,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                PiIcon(
                    icon = if (darkCanvas) PiIcons.LightMode else PiIcons.DarkMode,
                    size = PiIconSize.Inline,
                    tint = MaterialTheme.colorScheme.onSurface,
                    contentDescription = null,
                )
                Text(
                    text = if (darkCanvas) tr("浅底", "Light bg") else tr("深底", "Dark bg"),
                    style = PiTheme.text.meta,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

// ------------------------------------------------------------------ Native Archive Preview ----

@Composable
internal fun ArchivePreviewBody(
    opened: WorkspaceOpen.Archive,
    extracting: Boolean,
    onExtractZip: () -> Unit,
    onOpenWithApp: () -> Unit,
    onExport: () -> Unit,
    onShare: () -> Unit,
) {
    val palette = PiTheme.palette
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .padding(horizontal = PiSettingsMetrics.pageHorizontal, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            PiIcon(
                PiIcons.FolderZip,
                size = PiIconSize.Row,
                tint = palette.muted,
                contentDescription = null,
            )
            Column(Modifier.weight(1f)) {
                Text(
                    tr("压缩包内容 · ${opened.totalEntries} 项", "Archive contents · ${opened.totalEntries} items"),
                    style = PiType.rowTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                )
                Text(
                    buildString {
                        append(WorkspaceFiles.formatSize(opened.sizeBytes))
                        if (opened.truncated) append(tr(" · 仅预览前 ${opened.entries.size} 项", " · showing first ${opened.entries.size}"))
                    },
                    style = PiTheme.text.meta,
                    color = palette.muted,
                    maxLines = 1,
                )
            }
            if (opened.canExtract) {
                WsChip(
                    text = if (extracting) tr("解压中…", "Extracting…") else tr("解压到此", "Extract here"),
                    glyphIcon = PiIcons.Unarchive,
                    solid = true,
                    onClick = if (extracting) null else onExtractZip,
                )
            } else {
                WsErrAction(tr("外部打开", "Open Externally"), onClick = onOpenWithApp)
            }
        }
        HorizontalDivider(thickness = PiSpacing.hairlineThin, color = palette.borderMuted.copy(alpha = 0.45f))

        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(vertical = 10.dp),
        ) {
            itemsIndexed(opened.entries, key = { idx, item -> "zip:$idx:${item.path}" }, contentType = { _, _ -> "archive_entry" }) { idx, item ->
                PiCardGroupRow(
                    position = PiCardGroupPosition.of(idx, (opened.entries.lastIndex) + 1),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PiSettingsMetrics.pageHorizontal)
                        .padding(top = if (idx > 0) PiCardGroupMetrics.itemGap else 0.dp),
                    containerColor = if (LocalInsideWsSheet.current) PiSheetChromeMetrics.sheetCardBg else MaterialTheme.colorScheme.surfaceContainerLow,
                    lightweight = true,
                    contentPadding = PaddingValues(0.dp),
                ) {
                    val leaf = item.path.trimEnd('/').substringAfterLast('/').ifEmpty { item.path }
                    val kind = if (item.isDirectory) {
                        WorkspaceEntryKind.Directory
                    } else {
                        WorkspaceFiles.kindOf(File(leaf), sniffContent = false)
                    }
                    WsRow(
                        title = item.path,
                        mono = true,
                        lead = { EntryGlyph(kind, leaf) },
                        value = if (item.isDirectory) null else {
                            {
                                Text(
                                    WorkspaceFiles.formatSize(item.sizeBytes),
                                    style = PiTheme.text.monoSmall,
                                    color = palette.muted,
                                    maxLines = 1,
                                )
                            }
                        },
                    )
                }
            }
            item(key = "archive-footer-actions", contentType = "archive_footer") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PiSettingsMetrics.pageHorizontal, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    WsErrAction(tr("用其他应用打开", "Open with Another App"), onClick = onOpenWithApp)
                    WsErrAction(tr("导出到 Download", "Export to Downloads"), tone = palette.muted, onClick = onExport)
                    WsErrAction(tr("分享", "Share"), tone = palette.muted, onClick = onShare)
                }
            }
        }
    }
}

// ------------------------------------------------------------------ Binary Fallback ----

@Composable
internal fun BinaryBody(
    opened: WorkspaceOpen.Binary,
    fileName: String,
    onOpenWithApp: () -> Unit,
    onExport: () -> Unit,
    onShare: () -> Unit,
) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier.padding(horizontal = 30.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = WsBinaryFileGlyph,
                contentDescription = null,
                modifier = Modifier.size(32.dp),
                tint = PiTheme.palette.muted,
            )
            Text(
                tr("二进制文件", "Binary File"),
                modifier = Modifier.padding(top = PiSettingsMetrics.rowGap),
                style = PiType.title,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                tr(
                    "「$fileName」是${opened.typeLabel}（${WorkspaceFiles.formatSize(opened.sizeBytes)}），可交给系统应用打开、导出或分享。",
                    "\"$fileName\" is a ${opened.typeLabel} (${WorkspaceFiles.formatSize(opened.sizeBytes)}). Open it with another app, export, or share.",
                ),
                modifier = Modifier.padding(top = PiSpacing.inline),
                style = PiTheme.text.prose,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Row(
                modifier = Modifier.padding(top = PiSettingsMetrics.cardPaddingLoose),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                WsChip(text = tr("用其他应用打开", "Open with App"), solid = true, onClick = onOpenWithApp)
            }
            Row(
                modifier = Modifier.padding(top = PiSettingsMetrics.cardPadding),
                horizontalArrangement = Arrangement.spacedBy(PiSettingsMetrics.pageHorizontal),
            ) {
                WsErrAction(tr("导出到 Download", "Export to Downloads"), tone = PiTheme.palette.muted, onClick = onExport)
                WsErrAction(tr("分享", "Share"), tone = PiTheme.palette.muted, onClick = onShare)
            }
        }
    }
}


// ------------------------------------------------------------------ HTML Preview (WebViewAssetLoader) ----

private const val WORKSPACE_ASSET_HOST = "appassets.androidplatform.net"
private const val WORKSPACE_ASSET_PREFIX = "/workspace/"

/**
 * Serves local HTML files over a same-origin HTTPS origin via official `WebViewAssetLoader`
 * so modern ES modules (`<script type="module">`), relative `fetch()`, CSS, and assets work
 * cleanly in both sandbox and external device folders while strictly blocking path traversal.
 */
@Composable
internal fun HtmlPreview(
    file: File,
    relativePath: String,
    reloadTick: Int,
    onRetry: () -> Unit,
    onMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    var state by remember(file.absolutePath) { mutableStateOf<HtmlState>(HtmlState.Loading) }
    var webViewGeneration by remember(file.absolutePath) { mutableIntStateOf(0) }
    var renderProcessGone by remember(file.absolutePath) { mutableStateOf(false) }
    var lastLoaded by remember(file.absolutePath, webViewGeneration) { mutableIntStateOf(-1) }

    val resolvedMount by produceState<Pair<File, String>?>(null, file.absolutePath, relativePath) {
        value = withContext(Dispatchers.IO) {
            val rootDir = workspaceRootFor(file, relativePath)
            val rootCanonical = runSuspendCatching { rootDir.canonicalFile }.getOrDefault(rootDir.absoluteFile)
            val fileCanonical = runSuspendCatching { file.canonicalFile }.getOrDefault(file.absoluteFile)
            val rootPath = rootCanonical.path.trimEnd('/')
            val relUnderRoot = if (fileCanonical.path.startsWith("$rootPath/")) {
                fileCanonical.path.removePrefix("$rootPath/")
            } else {
                file.name
            }
            val mountDir = if (fileCanonical.path.startsWith("$rootPath/")) rootCanonical else (fileCanonical.parentFile ?: rootCanonical)
            mountDir to relUnderRoot
        }
    }

    val mount = resolvedMount
    if (mount == null) {
        LoadingBody()
        return
    }
    val (mountDir, entryRelPath) = mount
    val mountCanonical = mountDir.path.trimEnd('/')
    val assetLoader = remember(mountCanonical) {
        WebViewAssetLoader.Builder()
            .setDomain(WORKSPACE_ASSET_HOST)
            .addPathHandler(
                WORKSPACE_ASSET_PREFIX,
                WebViewAssetLoader.PathHandler { path ->
                    val clean = path.trimStart('/')
                    val candidate = runSuspendCatching { File(mountDir, clean).canonicalFile }.getOrNull()
                        ?: return@PathHandler WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                    val allowed = candidate.path == mountCanonical || candidate.path.startsWith("$mountCanonical/")
                    if (!allowed || !candidate.isFile) {
                        return@PathHandler WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                    }
                    val mime = htmlAssetMime(candidate)
                    val encoding = if (mime.startsWith("text/") || mime.contains("javascript") || mime.contains("json") || mime.contains("xml")) "utf-8" else null
                    runSuspendCatching {
                        WebResourceResponse(
                            mime,
                            encoding,
                            200,
                            "OK",
                            mapOf("Cache-Control" to "no-store"),
                            FileInputStream(candidate),
                        )
                    }.getOrNull()
                },
            )
            .build()
    }

    val entryUrl = remember(entryRelPath) {
        val encodedPath = entryRelPath.split('/').joinToString("/") { Uri.encode(it) }
        "https://$WORKSPACE_ASSET_HOST$WORKSPACE_ASSET_PREFIX$encodedPath"
    }

    var activeWebView by remember(file.absolutePath, webViewGeneration) { mutableStateOf<WebView?>(null) }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .padding(horizontal = PiSettingsMetrics.pageHorizontal, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = tr("HTML 实时预览", "Live HTML Preview"),
                style = PiTheme.text.monoSmall,
                color = PiTheme.palette.muted,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            ViewerStripButton(
                icon = PiIcons.Refresh,
                label = tr("刷新", "Reload"),
                active = false,
                onClick = { onRetry() },
            )
            ViewerStripButton(
                icon = PiIcons.Print,
                label = tr("打印 / PDF", "Print / PDF"),
                active = false,
                onClick = {
                    val wvInstance = activeWebView
                    val printManager = context.getSystemService(Context.PRINT_SERVICE) as? PrintManager
                    if (wvInstance == null || printManager == null) {
                        onMessage(tr("当前页面尚未就绪，暂无法打印", "Page not ready for printing yet"))
                    } else {
                        runSuspendCatching {
                            val jobName = file.nameWithoutExtension.ifBlank { "pi-document" }
                            val adapter = wvInstance.createPrintDocumentAdapter(jobName)
                            printManager.print(jobName, adapter, PrintAttributes.Builder().build())
                        }.onFailure { err ->
                            onMessage(tr("系统打印调起失败：", "Print failed: ") + (err.message ?: err::class.java.simpleName))
                        }
                    }
                },
            )
        }
        HorizontalDivider(
            thickness = PiSpacing.hairlineThin,
            color = PiTheme.palette.borderMuted.copy(alpha = 0.45f),
        )
        when (val current = state) {
            is HtmlState.Loading -> WsNotice(
                text = tr("正在渲染 HTML 页面…", "Rendering HTML page…"),
                tone = StateTone.Muted,
            )

            is HtmlState.Done -> Unit
            is HtmlState.Failed -> WsErrBlock(
                title = tr("WebView 没能渲染这个页面", "WebView Failed to Render Page"),
                message = current.reason,
                actions = {
                    WsErrAction(tr("重试", "Retry")) {
                        if (renderProcessGone) {
                            renderProcessGone = false
                            webViewGeneration++
                        }
                        onRetry()
                    }
                },
            )
        }
        if (!renderProcessGone) {
            val surfaceArgb = MaterialTheme.colorScheme.surface.toArgb()
            key(file.absolutePath, webViewGeneration) {
                val destroyed = remember { booleanArrayOf(false) }
                var webViewRef by remember { mutableStateOf<WebView?>(null) }
                LaunchedEffect(webViewRef, entryUrl, reloadTick) {
                    val view = webViewRef ?: return@LaunchedEffect
                    if (!destroyed[0] && lastLoaded != reloadTick) {
                        lastLoaded = reloadTick
                        state = HtmlState.Loading
                        view.loadUrl(entryUrl)
                    }
                }
                AndroidView(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    factory = { context ->
                        PiWebViewBootstrap.ensureWholeDocumentDraw()
                        WebView(context).apply {
                            webViewRef = this
                            activeWebView = this
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                            setBackgroundColor(surfaceArgb)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.useWideViewPort = true
                            settings.loadWithOverviewMode = true
                            settings.layoutAlgorithm = WebSettings.LayoutAlgorithm.TEXT_AUTOSIZING
                            settings.builtInZoomControls = true
                            settings.displayZoomControls = false
                            webViewClient = object : WebViewClient() {
                                override fun shouldInterceptRequest(
                                    view: WebView,
                                    request: WebResourceRequest,
                                ): WebResourceResponse? {
                                    val uri = request.url
                                    if (uri.host == WORKSPACE_ASSET_HOST) {
                                        return assetLoader.shouldInterceptRequest(uri)
                                    }
                                    return super.shouldInterceptRequest(view, request)
                                }

                                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                    if (!request.isForMainFrame) return false
                                    val uri = request.url
                                    if (uri.scheme.equals("https", ignoreCase = true) && uri.host == WORKSPACE_ASSET_HOST) {
                                        return false
                                    }
                                    return when (uri.scheme?.lowercase()) {
                                        "about" -> uri.toString() != "about:blank"
                                        "http", "https", "mailto", "tel" -> {
                                            runSuspendCatching {
                                                context.startActivity(
                                                    Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                                )
                                            }
                                            true
                                        }
                                        else -> true
                                    }
                                }

                                override fun onPageFinished(view: WebView, url: String) {
                                    view.scrollTo(0, 0)
                                    state = HtmlState.Done
                                }

                                override fun onReceivedError(
                                    view: WebView,
                                    request: WebResourceRequest,
                                    error: WebResourceError,
                                ) {
                                    if (!request.isForMainFrame) return
                                    state = HtmlState.Failed(
                                        tr("WebView 报错 ${error.errorCode}：${error.description}", "WebView error ${error.errorCode}: ${error.description}"),
                                    )
                                }

                                override fun onRenderProcessGone(
                                    view: WebView,
                                    detail: RenderProcessGoneDetail,
                                ): Boolean {
                                    if (!destroyed[0]) {
                                        destroyed[0] = true
                                        runSuspendCatching {
                                            (view.parent as? ViewGroup)?.removeView(view)
                                            view.destroy()
                                        }
                                    }
                                    renderProcessGone = true
                                    state = HtmlState.Failed(
                                        if (detail.didCrash()) {
                                            tr("WebView 渲染进程意外崩溃，请点击重试。", "WebView render process crashed. Tap Retry.")
                                        } else {
                                            tr("系统内存紧张，已回收 WebView 渲染进程，请点击重试。", "WebView render process was reclaimed by the system. Tap Retry.")
                                        },
                                    )
                                    return true
                                }
                            }
                        }
                    },
                    onRelease = { view ->
                        if (webViewRef === view) webViewRef = null
                        if (!destroyed[0]) {
                            destroyed[0] = true
                            runSuspendCatching {
                                view.stopLoading()
                                view.loadUrl("about:blank")
                                view.destroy()
                            }
                        }
                    },
                    update = { view ->
                        if (webViewRef !== view && !destroyed[0]) {
                            webViewRef = view
                        }
                    },
                )
            }
        }
    }
}

private fun htmlAssetMime(file: File): String = when (file.name.substringAfterLast('.', "").lowercase()) {
    "html", "htm" -> "text/html"
    "js", "mjs" -> "application/javascript"
    "css" -> "text/css"
    "json" -> "application/json"
    "svg" -> "image/svg+xml"
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "webp" -> "image/webp"
    "gif" -> "image/gif"
    "woff2" -> "font/woff2"
    "woff" -> "font/woff"
    "ttf" -> "font/ttf"
    "wasm" -> "application/wasm"
    else -> AppFileExport.mimeTypeForFileName(file.name)
}

/**
 * Safely derives the asset root for an HTML file without ever walking all the way up to `/`
 * when [relativePath] is an absolute path outside the project.
 */
private fun workspaceRootFor(file: File, relativePath: String): File {
    val parent = file.parentFile ?: file
    if (relativePath.startsWith("/") || relativePath.startsWith("~")) {
        return parent
    }
    val normalized = relativePath.replace('\\', '/').trim('/')
    val segments = normalized.split('/').filter { it.isNotEmpty() && it != "." }
    if (segments.isEmpty() || segments.any { it == ".." }) {
        return parent
    }
    var cur: File? = file
    repeat(segments.size) {
        val next = cur?.parentFile ?: return parent
        if (next.path == "/") return parent
        cur = next
    }
    return cur ?: parent
}

