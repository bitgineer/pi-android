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

/** Target file to open in [WorkspaceViewer]. */
internal data class WorkspaceViewerTarget(
    val relativePath: String,
    val file: File,
    val kind: WorkspaceEntryKind,
    val sizeBytes: Long,
    val modifiedAt: Long,
    val editable: Boolean = true,
    val startInEdit: Boolean = false,
    /** Optional 1-based line number to scroll to and highlight (e.g. from content search). */
    val initialLine: Int? = null,
)

internal sealed interface HtmlState {
    data object Loading : HtmlState
    data object Done : HtmlState
    data class Failed(val reason: String) : HtmlState
}

private enum class ViewerMode { View, Edit }

/**
 * Unified full-screen native file viewer & editor:
 *  - Text / Code (chunked streaming, syntax highlight, selection, in-file search, wrap toggle, line jump, UTF-8/UTF-16/GB18030)
 *  - Markdown (live preview / source / edit)
 *  - HTML (same-origin HTTPS `WebViewAssetLoader` preview / source / edit)
 *  - SVG (AndroidSVG zoomable vector preview / source / edit)
 *  - PDF (native `android.graphics.pdf.PdfRenderer` multi-page viewer)
 *  - Image (`PiImageViewerSurface` without duplicate floating bar)
 *  - Video / Audio (Media3 `ExoPlayer`)
 *  - ZIP / JAR / APK / AAR (archive file-tree preview + one-tap Extract here)
 *  - Binary fallback (Open with App / Export / Share)
 */
@Composable
internal fun WorkspaceViewer(
    target: WorkspaceViewerTarget,
    onClose: () -> Unit,
    onMessage: (String) -> Unit,
    onSaved: (String) -> Unit,
    onMore: () -> Unit,
    onMention: (() -> Unit)? = null,
    onExtracted: (() -> Unit)? = null,
    /**
     * 内嵌进宽屏两栏的详情 pane（`PiTwoPane`）：不建 Dialog，顶栏不再自己吃状态栏 inset，
     * 那一截由外层页面按 `contentPadding` 给。Compact 下它仍是原来那个全屏 Dialog。
     */
    embedded: Boolean = false,
    onDirtyChange: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val fileKey = target.file.absolutePath

    var reloadTick by remember(fileKey) { mutableIntStateOf(0) }
    var textLineLimit by remember(fileKey) {
        mutableIntStateOf(
            maxOf(
                WorkspaceFiles.INITIAL_TEXT_LINES,
                ((target.initialLine ?: 0) + 120).coerceAtMost(WorkspaceFiles.MAX_TEXT_LINES),
            ),
        )
    }
    var liveSizeBytes by remember(fileKey) { mutableStateOf(target.sizeBytes) }
    var liveModifiedAt by remember(fileKey) { mutableStateOf(target.modifiedAt) }
    var opened by remember(fileKey) { mutableStateOf<WorkspaceOpen?>(null) }
    var loadingMore by remember(fileKey) { mutableStateOf(false) }
    var mode by remember(fileKey) { mutableStateOf(ViewerMode.View) }
    var draft by remember(fileKey) { mutableStateOf("") }
    var dirty by remember(fileKey) { mutableStateOf(false) }
    var saving by remember(fileKey) { mutableStateOf(false) }
    var saveError by remember(fileKey) { mutableStateOf<WorkspaceOpen.Failed?>(null) }
    var openedStamp by remember(fileKey) { mutableStateOf<String?>(null) }
    var eolCrlf by remember(fileKey) { mutableStateOf(false) }
    var editLoading by remember(fileKey) { mutableStateOf(false) }
    var askUnsaved by remember(fileKey) { mutableStateOf(false) }
    var htmlReload by remember(fileKey) { mutableIntStateOf(0) }
    var exporting by remember(fileKey) { mutableStateOf(false) }
    var extracting by remember(fileKey) { mutableStateOf(false) }

    val isHtml = target.kind == WorkspaceEntryKind.Html
    val isSvg = target.kind == WorkspaceEntryKind.Svg
    val isMarkdown = remember(target.file.name, target.kind) {
        target.kind == WorkspaceEntryKind.Text && WorkspaceFiles.isMarkdown(target.file)
    }
    val hasRichPreviewToggle = isMarkdown || isHtml || isSvg
    var richPreview by remember(fileKey) { mutableStateOf(true) }

    fun exportToDownload() {
        if (exporting) return
        exporting = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { exportWorkspaceFile(context, target.file) }
            exporting = false
            onMessage(result.sentence)
        }
    }

    fun extractArchiveHere() {
        if (extracting) return
        extracting = true
        scope.launch {
            val dest = target.file.parentFile ?: return@launch
            val res = withContext(Dispatchers.IO) { WorkspaceFiles.unzipTo(target.file, dest) }
            extracting = false
            res.fold(
                onSuccess = { count ->
                    onExtracted?.invoke()
                    onMessage(tr("已解压 $count 项到当前目录", "Extracted $count ${if (count == 1) "item" else "items"} here"))
                },
                onFailure = { err ->
                    onMessage(tr("解压失败：", "Extract failed: ") + (err.message ?: err::class.java.simpleName))
                },
            )
        }
    }

    // Load file contents + fresh metadata off the UI thread.
    LaunchedEffect(fileKey, reloadTick, textLineLimit, richPreview, isHtml, isSvg) {
        try {
            val meta = withContext(Dispatchers.IO) {
                Triple(
                    if (target.file.isFile) target.file.length() else 0L,
                    target.file.lastModified(),
                    WorkspaceFiles.stampOf(target.file),
                )
            }
            liveSizeBytes = meta.first
            liveModifiedAt = meta.second
            if (mode != ViewerMode.Edit) openedStamp = meta.third

            if (isHtml && richPreview) {
                opened = null
                return@LaunchedEffect
            }
            val needSourceText = (isHtml || isSvg) && !richPreview
            val loaded = withContext(Dispatchers.IO) {
                if (needSourceText) {
                    WorkspaceFiles.openText(target.file, maxLines = textLineLimit)
                } else {
                    WorkspaceFiles.open(target.file, target.kind, maxLines = textLineLimit)
                }
            }
            opened = loaded
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            opened = WorkspaceOpen.Failed(
                reason = tr("读不到这个文件：", "Unable to read this file: ") + (t.message ?: t::class.java.simpleName),
                detail = t.stackTraceToString(),
            )
        } finally {
            loadingMore = false
        }
    }

    fun beginEdit() {
        if (editLoading || mode == ViewerMode.Edit) return
        editLoading = true
        scope.launch {
            val read = withContext(Dispatchers.IO) { WorkspaceFiles.readForEdit(target.file) }
            read.fold(
                onSuccess = { e ->
                    val restore = withContext(Dispatchers.IO) {
                        WorkspaceDrafts.load(context, target.file, e.stamp)
                    }
                    val restored = (restore as? WorkspaceDrafts.Restore.Found)?.text
                    draft = restored ?: e.text
                    dirty = restored != null && restored != e.text
                    eolCrlf = e.crlf
                    openedStamp = e.stamp
                    saveError = null
                    mode = ViewerMode.Edit
                    when {
                        dirty -> onMessage(tr("已恢复上次没保存的改动", "Restored unsaved changes"))
                        restore is WorkspaceDrafts.Restore.Stale ->
                            onMessage(tr("文件在上次编辑之后被改过，那份没保存的草稿已丢弃", "File changed since your last edit; unsaved draft was discarded"))
                    }
                },
                onFailure = { error -> onMessage(error.message ?: tr("这个文件现在不能编辑", "This file cannot be edited right now")) },
            )
            editLoading = false
        }
    }

    val canEditNow = target.editable && WorkspaceFiles.editableAsText(target.kind) &&
        liveSizeBytes <= WorkspaceFiles.EDIT_MAX_BYTES &&
        opened !is WorkspaceOpen.Binary

    LaunchedEffect(fileKey) {
        if (target.startInEdit && target.editable && WorkspaceFiles.editableAsText(target.kind)) {
            beginEdit()
        }
    }

    LaunchedEffect(draft, dirty, mode) {
        if (mode == ViewerMode.Edit && dirty) {
            kotlinx.coroutines.delay(1_500)
            withContext(Dispatchers.IO) { WorkspaceDrafts.save(context, target.file, openedStamp, draft) }
        }
    }

    LaunchedEffect(dirty, fileKey) {
        onDirtyChange(dirty)
    }
    DisposableEffect(fileKey) {
        onDispose { onDirtyChange(false) }
    }

    fun leave() {
        when {
            saving -> Unit
            dirty -> askUnsaved = true
            else -> onClose()
        }
    }

    val viewerBackState = rememberPiPredictiveBackState()
    PiPredictiveBackHandler(enabled = embedded, state = viewerBackState) {
        leave()
    }

    fun save(closeAfter: Boolean = false) {
        if (saving) return
        saving = true
        saveError = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                WorkspaceFiles.save(target.file, target.relativePath, draft, openedStamp, eolCrlf)
            }
            saving = false
            result.fold(
                onSuccess = {
                    dirty = false
                    withContext(Dispatchers.IO) { WorkspaceDrafts.clear(context, target.file) }
                    mode = ViewerMode.View
                    onSaved(target.relativePath)
                    onMessage(tr("已保存 · ${target.file.name}", "Saved · ${target.file.name}"))
                    htmlReload++
                    if (closeAfter) onClose() else reloadTick++
                },
                onFailure = { error ->
                    saveError = WorkspaceOpen.Failed(
                        reason = tr("写盘失败：", "Write failed: ") + (error.message ?: error::class.java.simpleName),
                        detail = error.stackTraceToString(),
                    )
                },
            )
        }
    }

    val isDark = PiTheme.isDark
    val viewerContent: @Composable () -> Unit = {
        Surface(
            Modifier.fillMaxSize().then(
                if (embedded) Modifier.piPredictiveBackTransform(viewerBackState) else Modifier,
            ),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
                ViewerTopBar(
                    name = target.file.name,
                    relativePath = target.relativePath,
                    sizeBytes = liveSizeBytes,
                    modifiedAt = liveModifiedAt,
                    dirty = dirty,
                    saving = saving,
                    editing = mode == ViewerMode.Edit,
                    canEdit = canEditNow && !editLoading,
                    hasPreviewToggle = hasRichPreviewToggle && (!isMarkdown || opened is WorkspaceOpen.Text),
                    richPreview = richPreview,
                    onToggleRichPreview = { richPreview = !richPreview },
                    onBack = { leave() },
                    onEdit = { beginEdit() },
                    onSave = { save() },
                    onMention = onMention,
                    onMore = onMore,
                    embedded = embedded,
                )
                HorizontalDivider(
                    thickness = PiSpacing.hairlineThin,
                    color = PiTheme.palette.borderMuted.copy(alpha = 0.55f),
                )
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    val htmlEmpty = isHtml && richPreview && mode != ViewerMode.Edit && liveSizeBytes == 0L
                    when {
                        htmlEmpty -> EmptyFileBody(target.file.name)

                        mode != ViewerMode.Edit && isHtml && richPreview -> HtmlPreview(
                            file = target.file,
                            relativePath = target.relativePath,
                            reloadTick = htmlReload,
                            onRetry = { htmlReload++ },
                            onMessage = onMessage,
                        )

                        mode == ViewerMode.Edit -> Column(Modifier.fillMaxSize()) {
                            if (saveError != null) {
                                WsErrBlock(
                                    title = tr("保存失败", "Save Failed"),
                                    message = saveError?.reason,
                                    detail = saveError?.detail,
                                    actions = {
                                        WsErrAction(tr("重试", "Retry")) { save() }
                                        if (saveError?.reason?.contains(WorkspacePiWrite.staleStampSentence()) == true) {
                                            WsErrAction(tr("覆盖保存", "Overwrite"), tone = PiTheme.palette.error) {
                                                scope.launch {
                                                    openedStamp = withContext(Dispatchers.IO) { WorkspaceFiles.stampOf(target.file) }
                                                    save()
                                                }
                                            }
                                        }
                                        WsErrAction(tr("复制错误", "Copy Error")) {
                                            copyToClipboard(context, saveError?.detail.orEmpty())
                                            onMessage(tr("已复制错误", "Error copied"))
                                        }
                                    },
                                )
                            }
                            EditorBody(
                                draft = draft,
                                onDraftChange = {
                                    draft = it
                                    dirty = true
                                },
                                saving = saving,
                            )
                        }

                        else -> ViewerBody(
                            opened = opened,
                            saveError = saveError,
                            file = target.file,
                            path = target.relativePath,
                            initialLine = target.initialLine,
                            renderMarkdown = isMarkdown && richPreview,
                            renderSvgPreview = isSvg && richPreview,
                            loadingMore = loadingMore,
                            extracting = extracting,
                            onLoadMoreLines = {
                                loadingMore = true
                                textLineLimit = (textLineLimit + WorkspaceFiles.TEXT_CHUNK_STEP)
                                    .coerceAtMost(WorkspaceFiles.MAX_TEXT_LINES)
                            },
                            onExtractZip = { extractArchiveHere() },
                            onRetry = { reloadTick++ },
                            onRetrySave = { save() },
                            onExport = { exportToDownload() },
                            onShare = {
                                scope.launch {
                                    onMessage(shareWorkspaceFile(context, target.file).sentence)
                                }
                            },
                            onOpenWithApp = {
                                scope.launch {
                                    onMessage(openWithOtherApp(context, target.file).sentence)
                                }
                            },
                            onCopyError = {
                                copyToClipboard(context, saveError?.detail.orEmpty())
                                onMessage(tr("已复制错误", "Error copied"))
                            },
                            onDismissImage = { leave() },
                            onMessage = onMessage,
                        )
                    }
                }
            }
        }
    }
    if (embedded) {
        viewerContent()
    } else {
        Dialog(
            onDismissRequest = { leave() },
            properties = DialogProperties(
                dismissOnBackPress = true,
                dismissOnClickOutside = false,
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
            ),
        ) {
            ProvidePiUiScale {
                ConfigurePiDialogWindow(isDark = isDark)
                viewerContent()
            }
        }
    }

    if (askUnsaved) {
        PiDialog(onDismissRequest = { askUnsaved = false }) {
            PiDialogTitle(title = tr("还没保存", "Unsaved Changes"), glyph = "!", glyphTone = PiTheme.palette.warning)
            PiDialogBody(
                tr("「${target.file.name}」有改动还没保存。返回之后这些改动就没了。", "\"${target.file.name}\" has unsaved changes. Leaving now will discard them."),
            )
            PiDialogActions {
                PiDialogAction(
                    label = tr("继续编辑", "Keep Editing"),
                    primary = false,
                    onClick = { askUnsaved = false },
                )
                PiDialogAction(
                    label = tr("不保存", "Discard"),
                    primary = false,
                    tone = PiTheme.palette.error,
                    onClick = {
                        askUnsaved = false
                        dirty = false
                        scope.launch {
                            withContext(Dispatchers.IO) { WorkspaceDrafts.clear(context, target.file) }
                            onClose()
                        }
                    },
                )
                PiDialogAction(
                    label = tr("保存并返回", "Save & Close"),
                    primary = true,
                    onClick = {
                        askUnsaved = false
                        save(closeAfter = true)
                    },
                )
            }
        }
    }
}

// ------------------------------------------------------------------ Top Bar ----

@Composable
private fun ViewerTopBar(
    name: String,
    relativePath: String,
    sizeBytes: Long,
    modifiedAt: Long,
    dirty: Boolean,
    saving: Boolean,
    editing: Boolean,
    canEdit: Boolean,
    hasPreviewToggle: Boolean,
    richPreview: Boolean,
    onToggleRichPreview: () -> Unit,
    onBack: () -> Unit,
    onEdit: () -> Unit,
    onSave: () -> Unit,
    onMention: (() -> Unit)?,
    onMore: () -> Unit,
    /** 内嵌在两栏的详情 pane 里：那一截状态栏 inset 已由外层页面给。 */
    embedded: Boolean = false,
) {
    val palette = PiTheme.palette
    Column(
        Modifier
            .fillMaxWidth()
            .background(palette.pageBg)
            .then(if (embedded) Modifier else Modifier.statusBarsPadding()),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(PiSpacing.topBarHeight)
                .padding(start = 6.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                Modifier
                    .size(PiSpacing.chatTopBarAction)
                    .clip(CircleShape)
                    .piClickable(
                        pressedScale = PiMotion.pressScaleStrong,
                        haptic = PiHaptic.Tick,
                        onClick = onBack,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                PiIcon(
                    PiIcons.ArrowBack,
                    size = PiIconSize.Tile,
                    tint = MaterialTheme.colorScheme.onSurface,
                    contentDescription = tr("返回", "Back"),
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    name,
                    style = PiTheme.text.mono.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val monoFamily = PiTheme.text.monoSmall.fontFamily
                val tail = buildString {
                    append(" · ").append(WorkspaceFiles.formatSize(sizeBytes))
                    append(" · ").append(WorkspaceFiles.formatTime(modifiedAt))
                    if (saving) append(tr(" · 正在写盘", " · Writing"))
                }
                Text(
                    buildAnnotatedString {
                        withStyle(SpanStyle(fontFamily = monoFamily)) { append(relativePath) }
                        append(tail)
                    },
                    modifier = Modifier.padding(top = 1.dp),
                    style = PiTheme.text.meta,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (dirty) {
                StateChip(label = tr("未保存", "Unsaved"), tone = StateTone.Warning, glyph = "●")
            }
            when {
                saving -> Text(
                    tr("… 保存中", "… Saving"),
                    style = PiTheme.text.meta,
                    color = palette.warning,
                    maxLines = 1,
                )

                editing -> {
                    Box(
                        modifier = Modifier
                            .piInteractiveSurface(
                                depth = if (dirty) PiDepth.Raised else PiDepth.Flat,
                                shape = RoundedCornerShape(999.dp),
                                containerColor = if (dirty) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.surfaceContainerLow,
                                borderColor = if (dirty) null else palette.borderMuted.copy(alpha = 0.65f),
                                borderWidth = if (dirty) 0.dp else PiSpacing.hairlineThin,
                                enabled = dirty,
                                pressedScale = PiMotion.pressScale,
                                haptic = PiHaptic.Confirm,
                                onClick = onSave,
                            
                            ),
                        propagateMinConstraints = true,
                    ) {
                        Text(
                            tr("保存", "Save"),
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                            style = PiTheme.text.meta.copy(fontWeight = FontWeight.SemiBold),
                            color = if (dirty) MaterialTheme.colorScheme.surface else palette.muted,
                            maxLines = 1,
                        )
                    }
                }

                else -> {
                    val isDark = PiTheme.isDark
                    val pillBorderColor = palette.borderMuted.copy(alpha = if (isDark) 0.55f else 0.72f)
                    if (hasPreviewToggle) {
                        Box(
                            modifier = Modifier
                                .piInteractiveSurface(
                                    depth = PiDepth.Flat,
                                    shape = RoundedCornerShape(999.dp),
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                    borderColor = pillBorderColor,
                                    borderWidth = PiSpacing.hairlineThin,
                                    pressedScale = PiMotion.pressScale,
                                    haptic = PiHaptic.Tick,
                                    onClick = onToggleRichPreview,
                                
                                ),
                            propagateMinConstraints = true,
                        ) {
                            Text(
                                if (richPreview) tr("源码", "Source") else tr("预览", "Preview"),
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                style = PiTheme.text.meta.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                            )
                        }
                    }
                    if (onMention != null) {
                        Box(
                            modifier = Modifier
                                .piInteractiveSurface(
                                    depth = PiDepth.Flat,
                                    shape = RoundedCornerShape(999.dp),
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                    borderColor = pillBorderColor,
                                    borderWidth = PiSpacing.hairlineThin,
                                    pressedScale = PiMotion.pressScale,
                                    haptic = PiHaptic.Tick,
                                    onClick = onMention,
                                
                                ),
                            propagateMinConstraints = true,
                        ) {
                            Text(
                                "@",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                style = PiTheme.text.monoSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                            )
                        }
                    }
                    if (canEdit) {
                        Box(
                            modifier = Modifier
                                .piInteractiveSurface(
                                    depth = PiDepth.Raised,
                                    shape = RoundedCornerShape(999.dp),
                                    containerColor = MaterialTheme.colorScheme.onSurface,
                                    borderWidth = 0.dp,
                                    pressedScale = PiMotion.pressScale,
                                    haptic = PiHaptic.Click,
                                    onClick = onEdit,
                                
                                ),
                            propagateMinConstraints = true,
                        ) {
                            Text(
                                tr("编辑", "Edit"),
                                modifier = Modifier.padding(horizontal = 13.dp, vertical = 6.dp),
                                style = PiTheme.text.meta.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.surface,
                                maxLines = 1,
                            )
                        }
                    }
                    WsMoreButton(onClick = onMore)
                }
            }
        }
    }
}

// ------------------------------------------------------------------ Viewer Body ----

@Composable
private fun ViewerBody(
    opened: WorkspaceOpen?,
    saveError: WorkspaceOpen.Failed?,
    file: File,
    path: String,
    initialLine: Int?,
    renderMarkdown: Boolean,
    renderSvgPreview: Boolean,
    loadingMore: Boolean,
    extracting: Boolean,
    onLoadMoreLines: () -> Unit,
    onExtractZip: () -> Unit,
    onRetry: () -> Unit,
    onRetrySave: () -> Unit,
    onExport: () -> Unit,
    onShare: () -> Unit,
    onOpenWithApp: () -> Unit,
    onCopyError: () -> Unit,
    onDismissImage: () -> Unit,
    onMessage: (String) -> Unit,
) {
    if (saveError != null) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Spacer(Modifier.height(PiSettingsMetrics.notePaddingVertical))
            WsErrBlock(
                title = tr("保存失败", "Save Failed"),
                message = tr("改过的地方还在编辑器里，磁盘上还是旧的。", "Your edits are still in the editor; the file on disk is unchanged."),
                detail = saveError.detail,
                actions = {
                    WsErrAction(tr("重试", "Retry")) { onRetrySave() }
                    WsErrAction(tr("复制错误", "Copy Error")) { onCopyError() }
                },
            )
        }
        return
    }
    when (opened) {
        null -> LoadingBody()

        is WorkspaceOpen.Text -> if (opened.lines.isEmpty()) {
            EmptyFileBody(file.name)
        } else if (renderMarkdown) {
            MarkdownPreviewBody(opened, loadingMore, onLoadMoreLines)
        } else {
            CodeBody(
                opened = opened,
                path = path,
                initialLine = initialLine,
                loadingMore = loadingMore,
                onLoadMoreLines = onLoadMoreLines,
                onMessage = onMessage,
            )
        }

        is WorkspaceOpen.Image -> PiImageViewerSurface(
            image = PiImageViewerSource.HostFile(file),
            onDismiss = onDismissImage,
            onMessage = onMessage,
            showFloatingControls = false,
        )

        is WorkspaceOpen.Media -> PiMediaPlayerSurface(
            file = file,
            autoPlay = false,
            onExport = onExport,
            onShare = onShare,
            modifier = Modifier.fillMaxSize(),
        )

        is WorkspaceOpen.Pdf -> PdfPreviewBody(
            file = file,
            onOpenWithApp = onOpenWithApp,
            onExport = onExport,
            onShare = onShare,
        )

        is WorkspaceOpen.Svg -> if (renderSvgPreview) {
            SvgPreviewBody(file = file)
        } else {
            LoadingBody()
        }

        is WorkspaceOpen.Archive -> ArchivePreviewBody(
            opened = opened,
            extracting = extracting,
            onExtractZip = onExtractZip,
            onOpenWithApp = onOpenWithApp,
            onExport = onExport,
            onShare = onShare,
        )

        is WorkspaceOpen.Binary -> BinaryBody(opened, file.name, onOpenWithApp, onExport, onShare)

        is WorkspaceOpen.Failed -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Spacer(Modifier.height(PiSettingsMetrics.notePaddingVertical))
            WsErrBlock(
                title = tr("读不到这个文件", "Unable to Read File"),
                message = opened.reason,
                detail = opened.detail,
                actions = { WsErrAction(tr("重试", "Retry")) { onRetry() } },
            )
        }
    }
}

@Composable
private fun LoadingBody() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            PiSpinner(
                size = 18.dp,
                strokeWidth = 2.dp,
                color = PiTheme.palette.muted,
            )
            Text(
                tr("正在读取…", "Loading…"),
                style = PiTheme.text.prose,
                color = PiTheme.palette.muted,
            )
        }
    }
}

@Composable
private fun EmptyFileBody(fileName: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        PiEmptyState(
            illustration = PiIllustrationScene.Project,
            title = tr("这个文件是空的", "This file is empty"),
            body = tr(
                "「$fileName」里还没有内容，点右上「编辑」即可开始编写。",
                "\"$fileName\" has no content yet. Tap \"Edit\" in the top right to start writing.",
            ),
        )
    }
}

// ------------------------------------------------------------------ Code / Text Viewer ----

@Composable
private fun CodeBody(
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
                    BasicTextField(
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
private fun ViewerStripButton(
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

// ------------------------------------------------------------------ Markdown Preview ----

@Composable
private fun MarkdownPreviewBody(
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
private fun PdfPreviewBody(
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
private fun SvgPreviewBody(file: File) {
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
private fun ArchivePreviewBody(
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
private fun BinaryBody(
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

// ------------------------------------------------------------------ Editor ----

@Composable
private fun EditorBody(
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
                        BasicTextField(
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
                BasicTextField(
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

// ------------------------------------------------------------------ HTML Preview (WebViewAssetLoader) ----

private const val WORKSPACE_ASSET_HOST = "appassets.androidplatform.net"
private const val WORKSPACE_ASSET_PREFIX = "/workspace/"

/**
 * Serves local HTML files over a same-origin HTTPS origin via official `WebViewAssetLoader`
 * so modern ES modules (`<script type="module">`), relative `fetch()`, CSS, and assets work
 * cleanly in both sandbox and external device folders while strictly blocking path traversal.
 */
@Composable
private fun HtmlPreview(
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

// ------------------------------------------------------------------ Device Actions ----

internal data class FileActionResult(
    val sentence: String,
    val ok: Boolean,
    val handoffUri: String? = null,
)

internal fun exportWorkspaceFile(context: Context, file: File): FileActionResult = try {
    val result = AppFileExport.export(
        context = context,
        name = file.name,
        text = null,
        base64 = null,
        mimeType = AppFileExport.mimeTypeForFile(file),
        sourceFile = file,
    )
    val directory = result.optString("location").ifEmpty { "Download" }
    val stored = result.optString("displayName").ifEmpty { file.name }
    FileActionResult(
        sentence = tr("已导出到 $directory/$stored", "Exported to $directory/$stored"),
        ok = true,
        handoffUri = result.optString("uri").takeIf { it.startsWith("content://") },
    )
} catch (error: DeviceActionException) {
    FileActionResult(
        sentence = tr("导出失败：", "Export failed: ") + error.denial.reason +
            (error.denial.hint?.let { " $it" } ?: ""),
        ok = false,
    )
} catch (error: Exception) {
    FileActionResult(
        sentence = tr("导出失败：${error::class.java.simpleName}: ${error.message}", "Export failed: ${error::class.java.simpleName}: ${error.message}"),
        ok = false,
    )
}

internal suspend fun openWithOtherApp(context: Context, file: File): FileActionResult {
    val mime = withContext(Dispatchers.IO) { AppFileExport.mimeTypeForFile(file) }
    val uri = try {
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            .toString()
    } catch (_: IllegalArgumentException) {
        return openExportedCopy(context, file, mime)
    }
    return startViewIntent(context, uri, mime, file.name, alreadyExported = false)
}

private suspend fun openExportedCopy(context: Context, file: File, mime: String): FileActionResult {
    val exported = withContext(Dispatchers.IO) { exportWorkspaceFile(context, file) }
    if (!exported.ok) return exported
    val handoff = exported.handoffUri
        ?: return FileActionResult(
            sentence = exported.sentence +
                tr(
                    "；这个文件不在应用私有目录里，请从文件管理器打开刚刚导出的副本。",
                    "; this file is outside app-private storage. Open the exported copy from your file manager.",
                ),
            ok = false,
        )
    val opened = startViewIntent(context, handoff, mime, file.name, alreadyExported = true)
    return FileActionResult(
        sentence = exported.sentence + tr("；", "; ") + opened.sentence,
        ok = opened.ok,
    )
}

private fun startViewIntent(
    context: Context,
    uri: String,
    mime: String,
    name: String,
    alreadyExported: Boolean,
): FileActionResult {
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(Uri.parse(uri), mime)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return try {
        context.startActivity(intent)
        FileActionResult(tr("已交给其他应用打开 · $name", "Opened with another app · $name"), ok = true)
    } catch (_: ActivityNotFoundException) {
        FileActionResult(
            sentence = if (alreadyExported) {
                tr(
                    "这台设备上没有能打开这种文件的应用（$mime）。文件已在 Download 里。",
                    "No app on this device can open $mime. The file is already in Downloads.",
                )
            } else {
                tr(
                    "这台设备上没有能打开这种文件的应用（$mime）。可先导出到 Download 或分享。",
                    "No app on this device can open $mime. Try exporting to Downloads or sharing.",
                )
            },
            ok = false,
        )
    } catch (error: Exception) {
        FileActionResult(tr("打开失败：${error::class.java.simpleName}: ${error.message}", "Open failed: ${error::class.java.simpleName}: ${error.message}"), ok = false)
    }
}

internal suspend fun shareWorkspaceFile(context: Context, file: File): FileActionResult {
    val mime = withContext(Dispatchers.IO) { AppFileExport.mimeTypeForFile(file) }
    val uri: String = try {
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file).toString()
    } catch (_: IllegalArgumentException) {
        val exported = withContext(Dispatchers.IO) { exportWorkspaceFile(context, file) }
        if (!exported.ok) return exported
        exported.handoffUri ?: return FileActionResult(
            sentence = exported.sentence + tr("；请从文件管理器分享刚导出的副本。", "; share the exported copy from your file manager."),
            ok = false,
        )
    }
    return try {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, Uri.parse(uri))
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val chooser = Intent.createChooser(intent, tr("分享 · ${file.name}", "Share · ${file.name}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
        FileActionResult(tr("已打开分享 · ${file.name}", "Share sheet opened · ${file.name}"), ok = true)
    } catch (error: Exception) {
        error.rethrowIfCancellation()
        FileActionResult(
            tr("分享失败：${error::class.java.simpleName}: ${error.message}", "Share failed: ${error::class.java.simpleName}: ${error.message}"),
            ok = false,
        )
    }
}

internal fun importWorkspaceUris(
    context: Context,
    targetDir: File,
    uris: List<Uri>,
): Pair<Int, String?> {
    if (uris.isEmpty()) return 0 to null
    var imported = 0
    var lastError: String? = null
    val resolver = context.contentResolver
    for (uri in uris) {
        runSuspendCatching {
            val displayName = resolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "imported"
            val dest = WorkspaceFiles.uniqueImportTarget(targetDir, displayName)
            if (WorkspacePiWrite.isPiJsonTarget(dest)) {
                throw java.io.IOException(WorkspacePiWrite.creationRefusalSentence())
            }
            dest.parentFile?.mkdirs()
            val input = resolver.openInputStream(uri)
                ?: throw java.io.IOException(tr("无法读取所选文件：$displayName", "Cannot read selected file: $displayName"))
            input.use { stream ->
                dest.outputStream().use { out -> stream.copyTo(out, bufferSize = 64 * 1024) }
            }
            imported++
        }.onFailure { err ->
            lastError = err.message ?: err::class.java.simpleName
        }
    }
    return imported to lastError
}

internal fun copyToClipboard(context: Context, text: String): Boolean =
    runSuspendCatching {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE)
            as? android.content.ClipboardManager ?: return false
        manager.setPrimaryClip(android.content.ClipData.newPlainText("pi", text))
        true
    }.getOrDefault(false)
