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
import app.pi.ui.components.PiSkeletonBlock
import app.pi.ui.components.PiSpinner
import app.pi.ui.components.rememberPiShimmerPhase
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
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
                    modifier = Modifier.semantics {
                        heading()
                        testTag = "workspace_viewer_title"
                    },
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
internal fun LoadingBody() {
    val shimmer = rememberPiShimmerPhase()
    val loadingDesc = tr("正在读取…", "Loading…")
    val lineFractions = remember { floatArrayOf(0.86f, 0.64f, 0.92f, 0.52f, 0.78f, 0.71f, 0.44f, 0.88f) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .semantics { contentDescription = loadingDesc }
            .padding(horizontal = 20.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PiSkeletonBlock(
            modifier = Modifier
                .fillMaxWidth(0.42f)
                .height(18.dp),
            phase = shimmer,
        )
        Spacer(Modifier.height(4.dp))
        for (fraction in lineFractions) {
            PiSkeletonBlock(
                modifier = Modifier
                    .fillMaxWidth(fraction)
                    .height(12.dp),
                phase = shimmer,
            )
        }
    }
}

@Composable
internal fun EmptyFileBody(fileName: String) {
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

