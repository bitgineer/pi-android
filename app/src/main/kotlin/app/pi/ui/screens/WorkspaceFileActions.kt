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
    error.rethrowIfCancellation()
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
        error.rethrowIfCancellation()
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
