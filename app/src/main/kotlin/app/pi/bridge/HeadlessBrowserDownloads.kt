package app.pi.bridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.StatFs
import android.webkit.MimeTypeMap
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Unified AI-first streaming download & file-upload subsystem for [HeadlessBrowserEngine]:
 *  - Single unified primary storage policy: EVERY download (AI `download`, AI `click`, or manual
 *    tap in headed mode) streams directly into `<workspace>/downloads/` (or caller's `outputPath`)
 *    via an atomic `.part` file so the AI always gets a readable `hostPath` / `guestPath`.
 *  - Optional public `Download/` export via `saveToPublicDownload=true` or one-tap "Save to Download"
 *    action on the UI banner ([exportDownloadToPublic]), using `MediaStore.Downloads` ([AppFileExport.export]).
 *  - Dynamic storage safety limit based on available disk space (up to 4 GiB, preserving >= 256 MiB free),
 *    eliminating artificial 100 MiB / 32 MiB hard ceilings.
 *  - Supports `http://`, `https://` (inheriting session cookies, extra headers, UA, Referer, persisting
 *    `Set-Cookie` across up to 10 redirects, with automatic in-page `fetch()` streaming fallback on 401/403/405),
 *    `data:` URIs, `<a download>` links, and CSP-proof chunked `WebMessage` streaming for `blob:` URLs
 *    (~1 MB peak RAM regardless of file size).
 *  - Live progress %, transfer speed, and user/AI cancellation ([cancelDownload]).
 *  - Supports silent AI file upload (`action="upload"`) and interactive Android system file picker
 *    ([BrowserFileChooserBridge]) via `WebChromeClient.onShowFileChooser`.
 */

internal const val MIN_DOWNLOAD_CAP_BYTES: Long = 100L * 1024L * 1024L // 100 MiB floor
internal const val DEFAULT_MAX_DOWNLOAD_BYTES: Long = 4L * 1024L * 1024L * 1024L // 4 GiB cap
internal const val MIN_FREE_DISK_RESERVE_BYTES: Long = 256L * 1024L * 1024L // 256 MiB headroom
internal const val MAX_INLINE_DATA_URI_BYTES: Int = 64 * 1024 * 1024 // 64 MiB for single-string data: URIs
private const val MAX_DOWNLOAD_REDIRECTS = 10
private const val DOWNLOAD_CONNECT_TIMEOUT_MS = 15_000
private const val DOWNLOAD_READ_TIMEOUT_MS = 30_000
private const val PROGRESS_UI_THROTTLE_MS = 200L
private const val PENDING_TARGET_TTL_MS = 60_000L

private val browserDownloadExecutor = Executors.newFixedThreadPool(3) { r ->
    Thread(r, "pi-browser-dl").apply { isDaemon = true }
}

/**
 * Single-threaded ordered I/O executor for chunked WebMessage blob/fetch streams so chunks are
 * strictly written in arrival order off the UI thread with zero race conditions.
 */
private val blobStreamIoExecutor = Executors.newSingleThreadExecutor { r ->
    Thread(r, "pi-browser-blob-io").apply { isDaemon = true }
}

/**
 * Lightweight Activity-scoped bridge for manual `<input type="file">` pickers triggered by
 * users interacting with the headed built-in browser. Registered by `MainActivity.onCreate`
 * and cleared in `onDestroy` so WebView's [ValueCallback] is guaranteed to resolve and never leak.
 */
object BrowserFileChooserBridge {
    private val launcherRef = AtomicReference<((Intent) -> Boolean)?>(null)
    private val pendingCallback = AtomicReference<ValueCallback<Array<Uri>>?>(null)

    fun registerLauncher(launcher: (Intent) -> Boolean) {
        launcherRef.set(launcher)
    }

    fun unregisterLauncher() {
        launcherRef.set(null)
        pendingCallback.getAndSet(null)?.let { cb ->
            runCatching { cb.onReceiveValue(null) }
        }
    }

    fun launch(
        filePathCallback: ValueCallback<Array<Uri>>,
        params: WebChromeClient.FileChooserParams?,
    ): Boolean {
        val launcher = launcherRef.get() ?: return false
        pendingCallback.getAndSet(filePathCallback)?.let { prev ->
            runCatching { prev.onReceiveValue(null) }
        }
        val intent = buildFileChooserIntent(params)
        val started = runCatching { launcher(intent) }.getOrDefault(false)
        if (!started) {
            pendingCallback.getAndSet(null)?.let { cb ->
                runCatching { cb.onReceiveValue(null) }
            }
        }
        return started
    }

    fun onActivityResult(resultCode: Int, data: Intent?) {
        val cb = pendingCallback.getAndSet(null) ?: return
        val uris: Array<Uri>? = if (resultCode == Activity.RESULT_OK && data != null) {
            extractResultUris(data)
        } else {
            null
        }
        runCatching { cb.onReceiveValue(uris) }
    }

    private fun buildFileChooserIntent(params: WebChromeClient.FileChooserParams?): Intent {
        val allowMultiple = params?.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
        val rawTypes = params?.acceptTypes?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val mimeTypes = rawTypes.mapNotNull { raw ->
            when {
                raw == "*/*" -> null
                raw.contains('/') -> raw
                raw.startsWith('.') -> {
                    val ext = raw.removePrefix(".").lowercase(Locale.US)
                    MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                }
                else -> null
            }
        }.distinct()
        return Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple)
            if (mimeTypes.size == 1) {
                type = mimeTypes[0]
            } else {
                type = "*/*"
                if (mimeTypes.size > 1) {
                    putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes.toTypedArray())
                }
            }
        }
    }

    private fun extractResultUris(data: Intent): Array<Uri>? {
        val out = LinkedHashSet<Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { out.add(it) }
            }
        }
        data.data?.let { out.add(it) }
        return if (out.isEmpty()) null else out.toTypedArray()
    }
}

// ------------------------------------------------ Pure Policy & Parsing Helpers ----

internal fun isAllowedDownloadScheme(rawUrl: String?): Boolean {
    val trimmed = rawUrl?.trim().orEmpty()
    if (trimmed.isEmpty()) return false
    val colon = trimmed.indexOf(':')
    if (colon <= 0) return false
    val scheme = trimmed.substring(0, colon).lowercase(Locale.US)
    return scheme == "http" || scheme == "https" || scheme == "blob" || scheme == "data"
}

/**
 * Unified AI-first download storage policy:
 * Primary copy ALWAYS lands in workspace (`<workspace>/downloads/` or explicit `outputPath`).
 * Public `Download/` export is strictly opt-in via `explicitSaveToPublic == true` (or manual
 * user click on the banner's "Save to Download" button after completion).
 */
internal fun shouldSaveDownloadToPublicDir(
    fromUser: Boolean = false,
    explicitSaveToPublic: Boolean? = null,
    explicitOutputPath: String? = null,
): Boolean = explicitSaveToPublic == true

/**
 * Pure storage-budget computation: leaves at least [MIN_FREE_DISK_RESERVE_BYTES] (256 MiB) free,
 * clamped between [MIN_DOWNLOAD_CAP_BYTES] (100 MiB) and [DEFAULT_MAX_DOWNLOAD_BYTES] (4 GiB).
 */
internal fun computeSafeMaxDownloadBytesFromAvailable(availableBytes: Long): Long {
    if (availableBytes <= 0L) return MIN_DOWNLOAD_CAP_BYTES
    val usable = (availableBytes - MIN_FREE_DISK_RESERVE_BYTES).coerceAtLeast(MIN_DOWNLOAD_CAP_BYTES)
    return usable.coerceAtMost(DEFAULT_MAX_DOWNLOAD_BYTES)
}

internal fun computeSafeMaxDownloadBytes(targetDir: File?): Long {
    val probe = targetDir?.let { dir ->
        var cur: File? = dir
        while (cur != null && !cur.exists()) {
            cur = cur.parentFile
        }
        cur
    } ?: return 2L * 1024L * 1024L * 1024L
    return runCatching {
        val avail = StatFs(probe.absolutePath).availableBytes
        computeSafeMaxDownloadBytesFromAvailable(avail)
    }.getOrDefault(2L * 1024L * 1024L * 1024L)
}

internal fun inferDownloadFilename(
    url: String,
    contentDisposition: String?,
    mimeType: String?,
    fallbackPrefix: String = "download",
): String {
    var candidate: String? = null
    if (!contentDisposition.isNullOrBlank()) {
        // RFC 5987 filename*=UTF-8''... takes precedence over filename="..."
        val extMatch = Regex("""filename\*\s*=\s*(?:[^']*'[^']*')([^;\r\n]+)""", RegexOption.IGNORE_CASE)
            .find(contentDisposition)
        if (extMatch != null) {
            val encoded = extMatch.groupValues[1].trim().trim('"', '\'')
            candidate = runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrDefault(encoded)
        }
        if (candidate.isNullOrBlank()) {
            val quotedMatch = Regex("""filename\s*=\s*"([^"\r\n]+)"""", RegexOption.IGNORE_CASE)
                .find(contentDisposition)
            if (quotedMatch != null) {
                candidate = quotedMatch.groupValues[1].trim()
            }
        }
        if (candidate.isNullOrBlank()) {
            val bareMatch = Regex("""filename\s*=\s*([^;\r\n]+)""", RegexOption.IGNORE_CASE)
                .find(contentDisposition)
            if (bareMatch != null) {
                candidate = bareMatch.groupValues[1].trim().trim('"', '\'')
            }
        }
    }
    if (candidate.isNullOrBlank() && !url.startsWith("data:", ignoreCase = true) && !url.startsWith("blob:", ignoreCase = true)) {
        val rawPath = runCatching { URI(url).rawPath }.getOrNull().orEmpty()
        val lastSeg = rawPath.substringAfterLast('/').trim()
        if (lastSeg.isNotEmpty() && lastSeg != "." && lastSeg != "..") {
            candidate = runCatching { URLDecoder.decode(lastSeg, "UTF-8") }.getOrDefault(lastSeg)
        }
    }

    val extFromMime = extensionForMime(mimeType)
    val baseName = candidate?.trim()?.takeIf { it.isNotEmpty() }
    val sanitized = if (baseName != null) {
        val cleaned = sanitizeDownloadFilenameSegment(baseName)
        if (cleaned.isNotEmpty()) cleaned else "${fallbackPrefix}_${System.currentTimeMillis()}"
    } else {
        "${fallbackPrefix}_${System.currentTimeMillis()}"
    }

    val hasExt = sanitized.contains('.') && sanitized.substringAfterLast('.').length in 1..10
    return if (!hasExt && extFromMime != null) {
        "$sanitized.$extFromMime"
    } else {
        sanitized
    }
}

internal fun sanitizeDownloadFilenameSegment(raw: String): String {
    val lastSeg = raw.trim().replace('\\', '/').substringAfterLast('/')
    val sb = StringBuilder(lastSeg.length)
    for (ch in lastSeg) {
        if (ch.code < 0x20 || ch.code == 0x7F || ch in ":*?\"<>|/") {
            sb.append('_')
        } else {
            sb.append(ch)
        }
    }
    val collapsed = sb.toString().trim().trimStart('.').replace("..", "_").trim().trimStart('.')
    if (collapsed.isEmpty()) return ""
    if (collapsed.length <= 120) return collapsed
    val dotIdx = collapsed.lastIndexOf('.')
    if (dotIdx > 0 && dotIdx < collapsed.length - 1) {
        val ext = collapsed.substring(dotIdx)
        if (ext.length <= 16) {
            val stemMax = (120 - ext.length).coerceAtLeast(1)
            return collapsed.substring(0, stemMax).trimEnd('.', ' ').ifEmpty { "download" } + ext
        }
    }
    return collapsed.take(120)
}

internal fun extensionForMime(rawMime: String?): String? {
    val mime = rawMime?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()
    if (mime.isEmpty() || mime == "application/octet-stream" || mime == "*/*") return null
    val wellKnown = when (mime) {
        "application/pdf" -> "pdf"
        "application/json" -> "json"
        "application/zip", "application/x-zip-compressed" -> "zip"
        "application/gzip" -> "gz"
        "application/vnd.android.package-archive" -> "apk"
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "xlsx"
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx"
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "pptx"
        "text/plain" -> "txt"
        "text/html" -> "html"
        "text/csv" -> "csv"
        "text/markdown" -> "md"
        "image/png" -> "png"
        "image/jpeg" -> "jpg"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        "image/svg+xml" -> "svg"
        "video/mp4" -> "mp4"
        "video/webm" -> "webm"
        "audio/mpeg" -> "mp3"
        "audio/wav" -> "wav"
        else -> null
    }
    if (wellKnown != null) return wellKnown
    return runCatching { MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) }.getOrNull()
        ?.takeIf { it.isNotBlank() }
}

internal data class ParsedDataUri(
    val mimeType: String,
    val bytes: ByteArray,
)

internal fun parseDataUriPayload(dataUri: String, maxBytes: Int = MAX_INLINE_DATA_URI_BYTES): ParsedDataUri? {
    if (!dataUri.startsWith("data:", ignoreCase = true)) return null
    val commaIdx = dataUri.indexOf(',')
    if (commaIdx < 5) return null
    val meta = dataUri.substring(5, commaIdx)
    val payload = dataUri.substring(commaIdx + 1)
    val parts = meta.split(';')
    val isBase64 = parts.any { it.equals("base64", ignoreCase = true) }
    val mime = parts.firstOrNull()?.trim()?.takeIf { it.contains('/') } ?: "application/octet-stream"
    val bytes = if (isBase64) {
        val approxDecoded = (payload.length.toLong() * 3L) / 4L
        if (approxDecoded > maxBytes.toLong()) return null
        val cleaned = payload.replace(Regex("\\s+"), "")
        runCatching { Base64.getDecoder().decode(cleaned) }.getOrNull() ?: return null
    } else {
        val decoded = runCatching { URLDecoder.decode(payload, "UTF-8") }.getOrDefault(payload)
        decoded.toByteArray(Charsets.UTF_8)
    }
    if (bytes.size > maxBytes) return null
    return ParsedDataUri(mime, bytes)
}

internal data class ParsedBinaryChunk(
    val transferId: String,
    val seq: Int,
    val payloadOffset: Int,
    val payloadLength: Int,
)

/**
 * Parses a `"PIBC"` binary `ArrayBuffer` WebMessage chunk emitted by `agent_world.js` or
 * `page_runtime.js` with zero payload copy:
 *   [0..3] = "PIBC" (0x50 0x49 0x42 0x43)
 *   [4..7] = big-endian uint32 seq
 *   [8]    = secretLen (uint8)
 *   [9..9+secretLen-1] = UTF-8 secret
 *   [9+secretLen] = transferIdLen (uint8)
 *   [10+secretLen..10+secretLen+transferIdLen-1] = UTF-8 transferId
 *   [headerLen..] = raw binary chunk bytes
 */
internal fun parseBinaryBlobChunkFrame(
    bytes: ByteArray,
    expectedSecret: String,
): ParsedBinaryChunk? {
    if (bytes.size < 10) return null
    if (bytes[0].toInt() != 0x50 || bytes[1].toInt() != 0x49 ||
        bytes[2].toInt() != 0x42 || bytes[3].toInt() != 0x43
    ) {
        return null
    }
    val seq = ((bytes[4].toInt() and 0xFF) shl 24) or
        ((bytes[5].toInt() and 0xFF) shl 16) or
        ((bytes[6].toInt() and 0xFF) shl 8) or
        (bytes[7].toInt() and 0xFF)
    val secLen = bytes[8].toInt() and 0xFF
    if (bytes.size < 10 + secLen) return null
    val secret = String(bytes, 9, secLen, Charsets.UTF_8)
    if (secret != expectedSecret) return null
    val tidLen = bytes[9 + secLen].toInt() and 0xFF
    val payloadOffset = 10 + secLen + tidLen
    if (tidLen <= 0 || bytes.size < payloadOffset) return null
    val transferId = String(bytes, 10 + secLen, tidLen, Charsets.UTF_8)
    return ParsedBinaryChunk(
        transferId = transferId,
        seq = seq,
        payloadOffset = payloadOffset,
        payloadLength = bytes.size - payloadOffset,
    )
}

internal fun resolveUniqueDownloadFile(dir: File, safeName: String): File {
    val initial = File(dir, safeName)
    if (!initial.exists()) return initial
    val dotIdx = safeName.lastIndexOf('.')
    val (stem, ext) = if (dotIdx > 0 && dotIdx < safeName.length - 1) {
        safeName.substring(0, dotIdx) to safeName.substring(dotIdx)
    } else {
        safeName to ""
    }
    var idx = 1
    while (idx < 10_000) {
        val cand = File(dir, "${stem}_$idx$ext")
        if (!cand.exists()) return cand
        idx++
    }
    return File(dir, "${stem}_${System.currentTimeMillis()}$ext")
}

// ------------------------------------------------ Engine Download Integration ----

private fun HeadlessBrowserEngine.consumePendingDownloadTarget(session: BrowserSession): PendingDownloadTarget? {
    val now = System.currentTimeMillis()
    val own = session.pendingDownloadTarget.getAndSet(null)
    if (own != null && now - own.createdAtMs <= PENDING_TARGET_TTL_MS) return own
    val parent = session.parentSessionId?.let { sessions[it] } ?: return null
    val parentTarget = parent.pendingDownloadTarget.getAndSet(null)
    if (parentTarget != null && now - parentTarget.createdAtMs <= PENDING_TARGET_TTL_MS) return parentTarget
    return null
}

internal fun HeadlessBrowserEngine.recordDownload(session: BrowserSession, record: BrowserDownloadRecord) {
    synchronized(session.downloads) {
        if (session.downloads.size >= MAX_DOWNLOAD_LOG) session.downloads.removeFirst()
        session.downloads.addLast(record)
    }
    synchronized(recentDownloads) {
        if (recentDownloads.size >= MAX_GLOBAL_DOWNLOAD_LOG) recentDownloads.removeFirst()
        recentDownloads.addLast(record)
    }
    session.latestTriggeredDownload.set(record)
    session.pendingDownloadLatch.getAndSet(null)?.countDown()

    // Forward download trigger to parent session so `download(ref=...)` catches target="_blank" downloads.
    val parent = session.parentSessionId?.let { sessions[it] }
    if (parent != null && !parent.destroyed) {
        synchronized(parent.downloads) {
            if (parent.downloads.size >= MAX_DOWNLOAD_LOG) parent.downloads.removeFirst()
            parent.downloads.addLast(record)
        }
        parent.latestTriggeredDownload.set(record)
        parent.pendingDownloadLatch.getAndSet(null)?.countDown()
    }

    latestDownloadNotice = record.toUiNotice()
    publishUiState()
}

internal fun HeadlessBrowserEngine.updateDownloadNotice(record: BrowserDownloadRecord) {
    val current = latestDownloadNotice
    if (current == null || current.id == record.id || record.status != "downloading") {
        latestDownloadNotice = record.toUiNotice()
        publishUiState()
    }
}

private fun HeadlessBrowserEngine.findDownloadRecordById(downloadId: String): BrowserDownloadRecord? {
    val id = downloadId.trim()
    if (id.isEmpty()) return null
    synchronized(recentDownloads) {
        recentDownloads.lastOrNull { it.id == id }?.let { return it }
    }
    for (s in sessions.values) {
        synchronized(s.downloads) {
            s.downloads.lastOrNull { it.id == id }?.let { return it }
        }
    }
    return null
}

/**
 * Cancels an in-flight download by [downloadId], disconnecting HTTP sockets or aborting JS
 * chunked blob transfers, cleaning up any `.part` temporary file, and updating UI state.
 */
internal fun HeadlessBrowserEngine.cancelDownloadImpl(downloadId: String): Boolean {
    val record = findDownloadRecordById(downloadId) ?: return false
    if (record.status != "downloading") return false
    record.cancelled.set(true)
    record.status = "cancelled"
    record.speedBytesPerSec = 0L
    record.error = "已取消下载。"
    runCatching { record.activeConnection?.disconnect() }
    record.activeConnection = null

    val transferId = record.activeTransferId
    if (!transferId.isNullOrBlank()) {
        val session = sessions[record.sessionId]
        if (session != null) {
            blobStreamIoExecutor.execute {
                val stream = session.activeBlobStreams.remove(transferId)
                if (stream != null) {
                    runCatching { stream.out.close() }
                    runCatching { if (stream.partFile.exists()) stream.partFile.delete() }
                }
            }
            if (!session.destroyed && !session.renderProcessGone) {
                callAgentOpFireAndForget(session, "cancelBlob", JSONObject().put("transferId", transferId))
            }
        }
    }
    record.doneLatch.countDown()
    updateDownloadNotice(record)
    return true
}

/**
 * Exports a completed workspace download to Android's public `Download/` directory via MediaStore
 * so the user can see/open it in the system Files app with one tap.
 */
internal fun HeadlessBrowserEngine.exportDownloadToPublicImpl(context: Context, downloadId: String): Boolean {
    val record = findDownloadRecordById(downloadId) ?: return false
    if (record.publicDownloadUri != null) {
        updateDownloadNotice(record)
        return true
    }
    val hostPath = record.hostPath?.takeIf { it.isNotBlank() } ?: return false
    val srcFile = File(hostPath)
    if (!srcFile.isFile) return false
    return runCatching {
        val exported = AppFileExport.export(
            context = context.applicationContext,
            name = record.filename,
            text = null,
            base64 = null,
            mimeType = record.mimeType,
            sourceFile = srcFile,
        )
        val uri = exported.optString("uri").takeIf { it.isNotBlank() } ?: return false
        record.publicDownloadUri = uri
        record.contentUri = uri
        updateDownloadNotice(record)
        true
    }.getOrDefault(false)
}

private fun HeadlessBrowserEngine.maybeCloseBlankPopupDownloadTab(session: BrowserSession, downloadUrl: String) {
    val parentId = session.parentSessionId ?: return
    if (session.destroyed || session.renderProcessGone) return
    val curUrl = session.currentUrl.trim()
    val isBlankOrDownloadOnly = curUrl.isEmpty() ||
        curUrl.equals("about:blank", ignoreCase = true) ||
        curUrl == downloadUrl
    if (!isBlankOrDownloadOnly) return
    mainHandler.postDelayed({
        if (session.destroyed) return@postDelayed
        val stillBlank = session.currentUrl.isBlank() ||
            session.currentUrl.equals("about:blank", ignoreCase = true) ||
            session.currentUrl == downloadUrl
        if (!stillBlank) return@postDelayed
        if (session.activeBlobStreams.isNotEmpty()) return@postDelayed
        if (activeOverlaySessionId == session.id && sessions.containsKey(parentId)) {
            activeOverlaySessionId = parentId
            lastActiveSessionId = parentId
        }
        destroySession(session.id)
        publishUiState()
    }, 350L)
}

internal fun HeadlessBrowserEngine.onWebViewDownloadTriggered(
    appContext: Context,
    session: BrowserSession,
    url: String,
    userAgent: String?,
    contentDisposition: String?,
    mimeType: String?,
) {
    if (!isAllowedDownloadScheme(url)) return

    if (url.startsWith("blob:", ignoreCase = true)) {
        val suggested = inferDownloadFilename(url, contentDisposition, mimeType, fallbackPrefix = "blob")
        if (!session.destroyed && !session.renderProcessGone) {
            callAgentOpFireAndForget(
                session,
                "fetchBlob",
                JSONObject()
                    .put("url", url)
                    .put("filename", suggested)
                    .put("mimeType", mimeType.orEmpty()),
            )
        }
        return
    }

    val pendingTarget = consumePendingDownloadTarget(session)
    val explicitOutputPath = pendingTarget?.outputPath
    val saveToPublic = shouldSaveDownloadToPublicDir(
        explicitSaveToPublic = pendingTarget?.saveToPublicDownload,
        explicitOutputPath = explicitOutputPath,
    )
    val requestCwd = pendingTarget?.requestCwd ?: session.requestCwd

    val suggestedName = inferDownloadFilename(url, contentDisposition, mimeType)
    val effectiveMime = mimeType?.substringBefore(';')?.trim()
        ?.takeIf { it.isNotEmpty() && it != "*/*" }
        ?: AppFileExport.mimeTypeForFileName(suggestedName)

    val record = BrowserDownloadRecord(
        id = "dl_${UUID.randomUUID().toString().replace("-", "").take(8)}",
        sessionId = session.id,
        url = url,
        filename = suggestedName,
        mimeType = effectiveMime,
        target = "workspace",
    )
    recordDownload(session, record)

    val referer = session.currentUrl
        .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
        ?: session.parentSessionId?.let { sessions[it]?.currentUrl }
            ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
    val ua = userAgent?.takeIf { it.isNotBlank() }
        ?: runCatching { session.webView.settings.userAgentString }.getOrNull()

    maybeCloseBlankPopupDownloadTab(session, url)

    browserDownloadExecutor.execute {
        executeDownloadToRecord(
            appContext = appContext,
            session = session,
            record = record,
            userAgent = ua,
            referer = referer,
            requestCwd = requestCwd,
            explicitOutputPath = explicitOutputPath,
            alsoExportToPublic = saveToPublic,
            allowInPageFallback = true,
        )
    }
}

/**
 * Triggered when JS intercepts `<a download="custom.ext" href="https://...">` so the HTML
 * `download` attribute filename is preserved instead of being stripped by WebView.
 */
internal fun HeadlessBrowserEngine.onHttpDownloadIntent(
    appContext: Context,
    session: BrowserSession,
    msg: JSONObject,
) {
    val url = msg.optString("url").trim()
    if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) return
    val rawFilename = msg.optString("filename").trim()
    val disposition = if (rawFilename.isNotEmpty()) "attachment; filename=\"$rawFilename\"" else null
    val ua = runCatching { session.webView.settings.userAgentString }.getOrNull()
    onWebViewDownloadTriggered(
        appContext = appContext,
        session = session,
        url = url,
        userAgent = ua,
        contentDisposition = disposition,
        mimeType = null,
    )
}

/**
 * Triggered when JS intercepts `<a download="file.png" href="data:...">`.
 */
internal fun HeadlessBrowserEngine.onDataDownloadPayload(
    appContext: Context,
    session: BrowserSession,
    msg: JSONObject,
) {
    val dataUrl = msg.optString("url").trim()
    if (!dataUrl.startsWith("data:", ignoreCase = true)) return
    val rawName = msg.optString("filename").trim()
    val disposition = if (rawName.isNotEmpty()) "attachment; filename=\"$rawName\"" else null
    onWebViewDownloadTriggered(
        appContext = appContext,
        session = session,
        url = dataUrl,
        userAgent = null,
        contentDisposition = disposition,
        mimeType = null,
    )
}

// ------------------------------------------------ Chunked WebMessage Streaming (blob: / fetch) ----

internal fun HeadlessBrowserEngine.onBlobStreamStart(
    appContext: Context,
    session: BrowserSession,
    msg: JSONObject,
) {
    val transferId = msg.optString("transferId").trim().ifEmpty {
        "tr_${UUID.randomUUID().toString().replace("-", "").take(8)}"
    }
    val url = msg.optString("url", "blob:").trim()
    val rawName = msg.optString("filename").trim()
    val rawMime = msg.optString("mimeType").trim()
        .takeIf { it.isNotEmpty() && it != "*/*" }
        ?: "application/octet-stream"
    val totalBytes = msg.optLong("totalBytes", -1L)
    val existingRecordId = msg.optString("recordId").trim().takeIf { it.isNotEmpty() }

    val pendingTarget = consumePendingDownloadTarget(session)
    val explicitOutputPath = pendingTarget?.outputPath
    val saveToPublic = shouldSaveDownloadToPublicDir(
        explicitSaveToPublic = pendingTarget?.saveToPublicDownload,
        explicitOutputPath = explicitOutputPath,
    )
    val requestCwd = pendingTarget?.requestCwd ?: session.requestCwd

    val safeName = inferDownloadFilename(
        url = url,
        contentDisposition = if (rawName.isNotEmpty()) "attachment; filename=\"$rawName\"" else null,
        mimeType = rawMime,
        fallbackPrefix = "blob",
    )
    val effectiveMime = if (rawMime == "application/octet-stream") {
        AppFileExport.mimeTypeForFileName(safeName)
    } else {
        rawMime
    }

    val record = existingRecordId?.let { findDownloadRecordById(it) } ?: BrowserDownloadRecord(
        id = "dl_${UUID.randomUUID().toString().replace("-", "").take(8)}",
        sessionId = session.id,
        url = url,
        filename = safeName,
        mimeType = effectiveMime,
        totalBytes = totalBytes,
        target = "workspace",
    ).also { rec ->
        rec.activeTransferId = transferId
        recordDownload(session, rec)
    }

    if (existingRecordId != null) {
        record.activeTransferId = transferId
        if (totalBytes > 0L) record.totalBytes = totalBytes
        if (rawName.isNotEmpty()) record.filename = safeName
        if (effectiveMime != "application/octet-stream") record.mimeType = effectiveMime
        record.bytes = 0L
        record.status = "downloading"
        updateDownloadNotice(record)
    }

    blobStreamIoExecutor.execute {
        try {
            if (record.cancelled.get()) return@execute
            val (outFile, maxBytes) = MediaPathResolver.withRequestCwd(appContext, requestCwd) {
                val target = if (!explicitOutputPath.isNullOrBlank()) {
                    MediaPathResolver.resolveOutputFile(appContext, explicitOutputPath, record.filename)
                } else {
                    val dlDir = MediaPathResolver.resolveOutputDir(appContext, null, "downloads")
                    resolveUniqueDownloadFile(dlDir, record.filename)
                }
                target.parentFile?.mkdirs()
                target to computeSafeMaxDownloadBytes(target.parentFile)
            }
            if (totalBytes > 0L && totalBytes > maxBytes) {
                throw IOException("文件大小（${totalBytes / (1024 * 1024)} MB）超过当前可用空间安全上限（${maxBytes / (1024 * 1024)} MB）。")
            }
            val partFile = File(outFile.parentFile, ".${outFile.name}.part")
            val out = BufferedOutputStream(FileOutputStream(partFile), FILE_BUFFER_BYTES)
            val stream = ActiveBlobStream(
                transferId = transferId,
                sessionId = session.id,
                record = record,
                targetFile = outFile,
                partFile = partFile,
                out = out,
                saveToPublicDownload = saveToPublic,
                maxBytes = maxBytes,
            )
            session.activeBlobStreams[transferId] = stream
        } catch (t: Throwable) {
            record.status = "failed"
            record.error = t.message ?: t::class.java.simpleName
            record.doneLatch.countDown()
            updateDownloadNotice(record)
            if (!session.destroyed && !session.renderProcessGone) {
                callAgentOpFireAndForget(session, "cancelBlob", JSONObject().put("transferId", transferId))
            }
        }
    }
}

internal fun HeadlessBrowserEngine.onBlobStreamChunk(
    session: BrowserSession,
    msg: JSONObject,
) {
    val transferId = msg.optString("transferId").trim()
    val base64 = msg.optString("base64", "")
    if (transferId.isEmpty() || base64.isEmpty()) return

    blobStreamIoExecutor.execute {
        val stream = session.activeBlobStreams[transferId] ?: return@execute
        val record = stream.record
        if (record.cancelled.get()) {
            session.activeBlobStreams.remove(transferId)
            runCatching { stream.out.close() }
            runCatching { if (stream.partFile.exists()) stream.partFile.delete() }
            return@execute
        }
        try {
            val bytes = Base64.getDecoder().decode(base64)
            writeChunkToBlobStream(session, stream, bytes, 0, bytes.size)
        } catch (t: Throwable) {
            failBlobStream(session, stream, t)
        }
    }
}

/**
 * Zero-Base64 binary `ArrayBuffer` chunk handler for WebView `WEB_MESSAGE_ARRAY_BUFFER` streams.
 * Parses the `"PIBC"` header and streams raw bytes directly to `.part` on [blobStreamIoExecutor].
 */
internal fun HeadlessBrowserEngine.onBlobBinaryChunk(
    session: BrowserSession,
    frame: ByteArray,
) {
    val parsed = parseBinaryBlobChunkFrame(frame, session.msgBridge.secret) ?: return
    if (parsed.payloadLength <= 0) return

    blobStreamIoExecutor.execute {
        val stream = session.activeBlobStreams[parsed.transferId] ?: return@execute
        val record = stream.record
        if (record.cancelled.get()) {
            session.activeBlobStreams.remove(parsed.transferId)
            runCatching { stream.out.close() }
            runCatching { if (stream.partFile.exists()) stream.partFile.delete() }
            return@execute
        }
        try {
            writeChunkToBlobStream(session, stream, frame, parsed.payloadOffset, parsed.payloadLength)
        } catch (t: Throwable) {
            failBlobStream(session, stream, t)
        }
    }
}

private fun HeadlessBrowserEngine.writeChunkToBlobStream(
    session: BrowserSession,
    stream: ActiveBlobStream,
    buf: ByteArray,
    offset: Int,
    length: Int,
) {
    val record = stream.record
    val nextBytes = record.bytes + length.toLong()
    if (nextBytes > stream.maxBytes) {
        throw IOException("下载体积超过可用空间安全上限（${stream.maxBytes / (1024 * 1024)} MB）。")
    }
    stream.out.write(buf, offset, length)
    record.bytes = nextBytes
    val now = System.currentTimeMillis()
    val elapsedMs = (now - stream.startedAtMs).coerceAtLeast(1L)
    record.speedBytesPerSec = (nextBytes * 1000L) / elapsedMs
    if (now - stream.lastUiPublishMs >= PROGRESS_UI_THROTTLE_MS) {
        stream.lastUiPublishMs = now
        updateDownloadNotice(record)
    }
}

private fun HeadlessBrowserEngine.failBlobStream(
    session: BrowserSession,
    stream: ActiveBlobStream,
    t: Throwable,
) {
    session.activeBlobStreams.remove(stream.transferId)
    runCatching { stream.out.close() }
    runCatching { if (stream.partFile.exists()) stream.partFile.delete() }
    val record = stream.record
    if (!record.cancelled.get()) {
        record.status = "failed"
        record.error = t.message ?: t::class.java.simpleName
        record.doneLatch.countDown()
        updateDownloadNotice(record)
    }
}

internal fun HeadlessBrowserEngine.onBlobStreamEnd(
    appContext: Context,
    session: BrowserSession,
    msg: JSONObject,
) {
    val transferId = msg.optString("transferId").trim()
    if (transferId.isEmpty()) return

    blobStreamIoExecutor.execute {
        val stream = session.activeBlobStreams.remove(transferId) ?: return@execute
        val record = stream.record
        try {
            stream.out.flush()
            stream.out.close()
            if (record.cancelled.get()) {
                runCatching { if (stream.partFile.exists()) stream.partFile.delete() }
                return@execute
            }
            val finalFile = stream.targetFile
            if (!stream.partFile.renameTo(finalFile)) {
                stream.partFile.inputStream().use { inp ->
                    BufferedOutputStream(FileOutputStream(finalFile), FILE_BUFFER_BYTES).use { out ->
                        inp.copyTo(out, FILE_BUFFER_BYTES)
                    }
                }
                runCatching { stream.partFile.delete() }
            }
            val finalSize = finalFile.length()
            record.bytes = finalSize
            if (record.totalBytes <= 0L) record.totalBytes = finalSize
            record.speedBytesPerSec = 0L
            record.filename = finalFile.name
            record.hostPath = finalFile.absolutePath
            record.guestPath = MediaPathResolver.toGuestPath(appContext, finalFile)
            record.activeTransferId = null
            if (stream.saveToPublicDownload) {
                runCatching {
                    val exported = AppFileExport.export(
                        context = appContext,
                        name = finalFile.name,
                        text = null,
                        base64 = null,
                        mimeType = record.mimeType,
                        sourceFile = finalFile,
                    )
                    record.publicDownloadUri = exported.optString("uri").takeIf { it.isNotBlank() }
                    record.contentUri = record.publicDownloadUri
                }
            }
            record.status = "completed"
        } catch (t: Throwable) {
            runCatching { stream.out.close() }
            runCatching { if (stream.partFile.exists()) stream.partFile.delete() }
            if (!record.cancelled.get()) {
                record.status = "failed"
                record.error = t.message ?: t::class.java.simpleName
            }
        } finally {
            record.activeTransferId = null
            record.doneLatch.countDown()
            updateDownloadNotice(record)
        }
    }
}

internal fun HeadlessBrowserEngine.onBlobStreamError(
    session: BrowserSession,
    msg: JSONObject,
) {
    val transferId = msg.optString("transferId").trim()
    val error = msg.optString("error").trim().ifEmpty { "无法读取下载流内容。" }
    val url = msg.optString("url", "blob:").trim()
    val filename = msg.optString("filename").trim().ifEmpty { "blob_download" }
    val existingRecordId = msg.optString("recordId").trim().takeIf { it.isNotEmpty() }

    blobStreamIoExecutor.execute {
        val stream = if (transferId.isNotEmpty()) session.activeBlobStreams.remove(transferId) else null
        if (stream != null) {
            runCatching { stream.out.close() }
            runCatching { if (stream.partFile.exists()) stream.partFile.delete() }
            val record = stream.record
            record.activeTransferId = null
            if (!record.cancelled.get()) {
                record.status = "failed"
                record.error = error
                record.speedBytesPerSec = 0L
                record.doneLatch.countDown()
                updateDownloadNotice(record)
            }
            return@execute
        }
        val existing = existingRecordId?.let { findDownloadRecordById(it) }
        if (existing != null) {
            existing.activeTransferId = null
            if (!existing.cancelled.get()) {
                existing.status = "failed"
                existing.error = error
                existing.speedBytesPerSec = 0L
                existing.doneLatch.countDown()
                updateDownloadNotice(existing)
            }
            return@execute
        }
        // Stream failed before blob_start (e.g., revoked blob URL); emit a single failed record.
        val record = BrowserDownloadRecord(
            id = "dl_${UUID.randomUUID().toString().replace("-", "").take(8)}",
            sessionId = session.id,
            url = url,
            filename = sanitizeDownloadFilenameSegment(filename).ifEmpty { "blob_download" },
            mimeType = "application/octet-stream",
            status = "failed",
            target = "workspace",
            error = error,
        )
        record.doneLatch.countDown()
        recordDownload(session, record)
    }
}

/**
 * Legacy single-message blob fallback kept for compatibility with small inline payloads.
 */
internal fun HeadlessBrowserEngine.onBlobDownloadPayload(
    appContext: Context,
    session: BrowserSession,
    msg: JSONObject,
) {
    val url = msg.optString("url", "blob:")
    val rawName = msg.optString("filename").trim()
    val rawMime = msg.optString("mimeType").trim().ifEmpty { "application/octet-stream" }
    val error = msg.optString("error").trim()
    val base64 = msg.optString("base64", "")
    val pendingTarget = consumePendingDownloadTarget(session)
    val explicitOutputPath = pendingTarget?.outputPath
    val saveToPublic = shouldSaveDownloadToPublicDir(
        explicitSaveToPublic = pendingTarget?.saveToPublicDownload,
        explicitOutputPath = explicitOutputPath,
    )
    val requestCwd = pendingTarget?.requestCwd ?: session.requestCwd
    val safeName = inferDownloadFilename(
        url = url,
        contentDisposition = if (rawName.isNotEmpty()) "attachment; filename=\"$rawName\"" else null,
        mimeType = rawMime,
        fallbackPrefix = "blob",
    )
    val record = BrowserDownloadRecord(
        id = "dl_${UUID.randomUUID().toString().replace("-", "").take(8)}",
        sessionId = session.id,
        url = url,
        filename = safeName,
        mimeType = rawMime,
        target = "workspace",
    )
    recordDownload(session, record)
    if (error.isNotEmpty() || base64.isEmpty()) {
        record.status = "failed"
        record.error = error.ifEmpty { "无法读取 blob 下载内容。" }
        record.doneLatch.countDown()
        updateDownloadNotice(record)
        return
    }
    browserDownloadExecutor.execute {
        try {
            val decoded = Base64.getDecoder().decode(base64)
            commitBytesToRecord(
                appContext = appContext,
                record = record,
                bytes = decoded,
                requestCwd = requestCwd,
                explicitOutputPath = explicitOutputPath,
                alsoExportToPublic = saveToPublic,
            )
        } catch (t: Throwable) {
            record.status = "failed"
            record.error = t.message ?: t::class.java.simpleName
            record.doneLatch.countDown()
            updateDownloadNotice(record)
        }
    }
}

private fun HeadlessBrowserEngine.commitBytesToRecord(
    appContext: Context,
    record: BrowserDownloadRecord,
    bytes: ByteArray,
    requestCwd: String?,
    explicitOutputPath: String?,
    alsoExportToPublic: Boolean,
) {
    MediaPathResolver.withRequestCwd(appContext, requestCwd) {
        val outFile = if (!explicitOutputPath.isNullOrBlank()) {
            MediaPathResolver.resolveOutputFile(appContext, explicitOutputPath, record.filename)
        } else {
            val dlDir = MediaPathResolver.resolveOutputDir(appContext, null, "downloads")
            resolveUniqueDownloadFile(dlDir, record.filename)
        }
        outFile.parentFile?.mkdirs()
        val partFile = File(outFile.parentFile, ".${outFile.name}.part")
        try {
            BufferedOutputStream(FileOutputStream(partFile), FILE_BUFFER_BYTES).use { it.write(bytes) }
            if (!partFile.renameTo(outFile)) {
                partFile.inputStream().use { inp ->
                    BufferedOutputStream(FileOutputStream(outFile), FILE_BUFFER_BYTES).use { out ->
                        inp.copyTo(out, FILE_BUFFER_BYTES)
                    }
                }
                runCatching { partFile.delete() }
            }
        } catch (t: Throwable) {
            runCatching { if (partFile.exists()) partFile.delete() }
            throw t
        }
        val size = outFile.length()
        record.bytes = size
        record.totalBytes = size
        record.speedBytesPerSec = 0L
        record.filename = outFile.name
        record.hostPath = outFile.absolutePath
        record.guestPath = MediaPathResolver.toGuestPath(appContext, outFile)
        if (alsoExportToPublic) {
            runCatching {
                val exported = AppFileExport.export(
                    context = appContext,
                    name = outFile.name,
                    text = null,
                    base64 = null,
                    mimeType = record.mimeType,
                    sourceFile = outFile,
                )
                record.publicDownloadUri = exported.optString("uri").takeIf { it.isNotBlank() }
                record.contentUri = record.publicDownloadUri
            }
        }
        record.status = "completed"
    }
    record.doneLatch.countDown()
    updateDownloadNotice(record)
}

private fun persistResponseCookies(cm: android.webkit.CookieManager, url: String, conn: HttpURLConnection) {
    runCatching {
        val headers = conn.headerFields ?: return
        for ((key, values) in headers) {
            if (key != null && key.equals("Set-Cookie", ignoreCase = true) && values != null) {
                for (cookie in values) {
                    if (!cookie.isNullOrBlank()) {
                        cm.setCookie(url, cookie)
                    }
                }
            }
        }
        cm.flush()
    }
}

private fun HeadlessBrowserEngine.triggerInPageFetchFallback(
    session: BrowserSession,
    record: BrowserDownloadRecord,
    url: String,
): Boolean {
    if (session.destroyed || session.renderProcessGone || !session.supportsWebMessageListener) return false
    val transferId = "ft_${UUID.randomUUID().toString().replace("-", "").take(8)}"
    record.activeTransferId = transferId
    callAgentOpFireAndForget(
        session,
        "streamFetch",
        JSONObject()
            .put("url", url)
            .put("filename", record.filename)
            .put("transferId", transferId)
            .put("recordId", record.id),
    )
    return true
}

private fun HeadlessBrowserEngine.executeDownloadToRecord(
    appContext: Context,
    session: BrowserSession,
    record: BrowserDownloadRecord,
    userAgent: String?,
    referer: String?,
    requestCwd: String?,
    explicitOutputPath: String?,
    alsoExportToPublic: Boolean,
    allowInPageFallback: Boolean,
) {
    var handedOffToInPageFetch = false
    var partFile: File? = null
    try {
        if (record.cancelled.get()) return
        if (record.url.startsWith("data:", ignoreCase = true)) {
            val parsed = parseDataUriPayload(record.url)
                ?: throw IOException("无法解码 data: 下载链接或体积超过限制。")
            if (record.mimeType == "application/octet-stream" && parsed.mimeType.isNotBlank()) {
                record.mimeType = parsed.mimeType
            }
            commitBytesToRecord(
                appContext = appContext,
                record = record,
                bytes = parsed.bytes,
                requestCwd = requestCwd,
                explicitOutputPath = explicitOutputPath,
                alsoExportToPublic = alsoExportToPublic,
            )
            return
        }

        var currentUrl = record.url
        var conn: HttpURLConnection? = null
        val cm = session.cookieManager()
        val extraHeadersSnapshot = HashMap(session.extraHeaders)
        var hops = 0
        while (hops <= MAX_DOWNLOAD_REDIRECTS) {
            if (record.cancelled.get()) return
            if (!isAllowedDownloadScheme(currentUrl) ||
                !(currentUrl.startsWith("http://", true) || currentUrl.startsWith("https://", true))
            ) {
                throw IOException("拒绝重定向到非 HTTP(S) 协议：$currentUrl")
            }
            val c = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = DOWNLOAD_CONNECT_TIMEOUT_MS
                readTimeout = DOWNLOAD_READ_TIMEOUT_MS
                requestMethod = "GET"
                if (!userAgent.isNullOrBlank()) setRequestProperty("User-Agent", userAgent)
                if (!referer.isNullOrBlank()) setRequestProperty("Referer", referer)
                for ((hk, hv) in extraHeadersSnapshot) {
                    if (hk.isNotBlank() && !hk.equals("Cookie", ignoreCase = true)) {
                        setRequestProperty(hk, hv)
                    }
                }
                val cookieHeader = runCatching { cm.getCookie(currentUrl) }.getOrNull()
                if (!cookieHeader.isNullOrBlank()) setRequestProperty("Cookie", cookieHeader)
            }
            record.activeConnection = c
            val code = c.responseCode
            persistResponseCookies(cm, currentUrl, c)
            if (code in setOf(301, 302, 303, 307, 308)) {
                val loc = c.getHeaderField("Location")?.trim().orEmpty()
                c.disconnect()
                record.activeConnection = null
                if (loc.isEmpty()) throw IOException("重定向缺少 Location 头（HTTP $code）。")
                currentUrl = URL(URL(currentUrl), loc).toString()
                hops++
                continue
            }
            conn = c
            break
        }
        val activeConn = conn ?: throw IOException("下载重定向次数过多。")
        try {
            val status = activeConn.responseCode
            if (status in setOf(401, 403, 405) && allowInPageFallback) {
                activeConn.disconnect()
                record.activeConnection = null
                if (triggerInPageFetchFallback(session, record, currentUrl)) {
                    handedOffToInPageFetch = true
                    return
                }
            }
            if (status !in 200..299) {
                throw IOException("HTTP $status ${activeConn.responseMessage.orEmpty()}".trim())
            }
            val serverDisposition = activeConn.getHeaderField("Content-Disposition")
            val serverMime = activeConn.contentType?.substringBefore(';')?.trim()
            if (!serverMime.isNullOrBlank() && serverMime != "*/*") {
                record.mimeType = serverMime
            }
            if (!serverDisposition.isNullOrBlank() || currentUrl != record.url) {
                record.filename = inferDownloadFilename(currentUrl, serverDisposition, record.mimeType)
            }
            val expectedLen = activeConn.contentLengthLong
            if (expectedLen > 0L) {
                record.totalBytes = expectedLen
            }

            // Resolve final destination upfront so we stream directly to `.part` on the target filesystem
            // with zero temp-cache double-copy!
            val (outFile, maxBytes) = MediaPathResolver.withRequestCwd(appContext, requestCwd) {
                val dest = if (!explicitOutputPath.isNullOrBlank()) {
                    MediaPathResolver.resolveOutputFile(appContext, explicitOutputPath, record.filename)
                } else {
                    val dlDir = MediaPathResolver.resolveOutputDir(appContext, null, "downloads")
                    resolveUniqueDownloadFile(dlDir, record.filename)
                }
                dest.parentFile?.mkdirs()
                dest to computeSafeMaxDownloadBytes(dest.parentFile)
            }
            if (expectedLen > 0L && expectedLen > maxBytes) {
                throw IOException("文件大小（${expectedLen / (1024 * 1024)} MB）超过当前可用空间安全上限（${maxBytes / (1024 * 1024)} MB）。")
            }

            val localPart = File(outFile.parentFile, ".${outFile.name}.part")
            partFile = localPart
            val startedAt = System.currentTimeMillis()
            var lastUiMs = 0L
            var total = 0L
            updateDownloadNotice(record)

            activeConn.inputStream.use { input ->
                BufferedOutputStream(FileOutputStream(localPart), FILE_BUFFER_BYTES).use { out ->
                    val buf = ByteArray(FILE_BUFFER_BYTES)
                    while (true) {
                        if (record.cancelled.get()) {
                            return
                        }
                        val read = input.read(buf)
                        if (read < 0) break
                        total += read.toLong()
                        if (total > maxBytes) {
                            throw IOException("下载体积超过当前可用空间安全上限（${maxBytes / (1024 * 1024)} MB）。")
                        }
                        out.write(buf, 0, read)
                        record.bytes = total
                        val now = System.currentTimeMillis()
                        val elapsedMs = (now - startedAt).coerceAtLeast(1L)
                        record.speedBytesPerSec = (total * 1000L) / elapsedMs
                        if (now - lastUiMs >= PROGRESS_UI_THROTTLE_MS) {
                            lastUiMs = now
                            updateDownloadNotice(record)
                        }
                    }
                }
            }
            if (record.cancelled.get()) return
            if (total <= 0L) throw IOException("服务器返回空文件（0 bytes）。")

            if (!localPart.renameTo(outFile)) {
                localPart.inputStream().use { inp ->
                    BufferedOutputStream(FileOutputStream(outFile), FILE_BUFFER_BYTES).use { out ->
                        inp.copyTo(out, FILE_BUFFER_BYTES)
                    }
                }
                runCatching { localPart.delete() }
            }
            partFile = null

            val finalSize = outFile.length()
            record.bytes = finalSize
            if (record.totalBytes <= 0L) record.totalBytes = finalSize
            record.speedBytesPerSec = 0L
            record.filename = outFile.name
            record.hostPath = outFile.absolutePath
            record.guestPath = MediaPathResolver.toGuestPath(appContext, outFile)
            if (alsoExportToPublic) {
                runCatching {
                    val exported = AppFileExport.export(
                        context = appContext,
                        name = outFile.name,
                        text = null,
                        base64 = null,
                        mimeType = record.mimeType,
                        sourceFile = outFile,
                    )
                    record.publicDownloadUri = exported.optString("uri").takeIf { it.isNotBlank() }
                    record.contentUri = record.publicDownloadUri
                }
            }
            record.status = "completed"
        } finally {
            record.activeConnection = null
            runCatching { activeConn.disconnect() }
        }
    } catch (t: Throwable) {
        if (!record.cancelled.get()) {
            record.status = "failed"
            record.speedBytesPerSec = 0L
            record.error = t.message ?: t::class.java.simpleName
        }
    } finally {
        partFile?.let { pf ->
            if (record.status != "completed" && pf.exists()) {
                runCatching { pf.delete() }
            }
        }
        if (!handedOffToInPageFetch) {
            record.doneLatch.countDown()
            updateDownloadNotice(record)
        }
    }
}

// ------------------------------------------------ Agent Tool Actions: Download & Upload ----

internal fun HeadlessBrowserEngine.downloadImpl(context: Context, spec: JSONObject): JSONObject {
    requireBackgroundThread("download")
    val session = requireSession(spec.optString("sessionId"))
    val rawUrl = spec.optString("url").trim()
    val parsedRef = parseBrowserRef(spec.optString("ref"))
    val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    val role = spec.optString("role").trim().takeIf { it.isNotEmpty() }
    val name = spec.optString("name").trim().takeIf { it.isNotEmpty() }
    val outputPath = spec.optString("outputPath").trim().takeIf { it.isNotEmpty() }
    val saveToPublic = spec.optBoolean("saveToPublicDownload", false)
    val timeoutMs = spec.optLong("timeoutMs", 45_000L).coerceIn(2_000L, 300_000L)
    val requestCwd = MediaPathResolver.currentRequestCwd() ?: session.requestCwd

    if (rawUrl.isEmpty() && parsedRef == null && selector == null && role == null && name == null) {
        throw DeviceActionException(
            DeviceDenial(DeviceDenial.BAD_REQUEST, "download 需要提供 url、ref、selector 或 role/name 参数。"),
        )
    }

    // Mode A: Direct authenticated download using the session's cookies, extra headers, UA, and Referer.
    if (rawUrl.isNotEmpty()) {
        if (!isAllowedDownloadScheme(rawUrl)) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "不支持的下载协议：$rawUrl（仅支持 http://、https://、data:、blob:）。"),
            )
        }
        val suggestedName = inferDownloadFilename(rawUrl, null, null)

        // Sub-mode A1: blob: URLs — register PendingDownloadTarget and let onBlobStreamStart create
        // the single authoritative BrowserDownloadRecord (no duplicate zombie record!).
        if (rawUrl.startsWith("blob:", ignoreCase = true)) {
            val triggerLatch = CountDownLatch(1)
            val prevRec = session.latestTriggeredDownload.get()
            session.pendingDownloadLatch.set(triggerLatch)
            session.pendingDownloadTarget.set(
                PendingDownloadTarget(
                    outputPath = outputPath,
                    saveToPublicDownload = saveToPublic,
                    requestCwd = requestCwd,
                ),
            )
            if (!session.destroyed && !session.renderProcessGone) {
                callAgentOpFireAndForget(
                    session,
                    "fetchBlob",
                    JSONObject()
                        .put("url", rawUrl)
                        .put("filename", suggestedName)
                        .put("mimeType", ""),
                )
            }
            val startDeadline = System.currentTimeMillis() + timeoutMs
            val triggered = triggerLatch.await(timeoutMs.coerceAtMost(20_000L), TimeUnit.MILLISECONDS)
            session.pendingDownloadLatch.compareAndSet(triggerLatch, null)
            val blobRec = session.latestTriggeredDownload.get()?.takeIf { it !== prevRec }
            if (!triggered || blobRec == null) {
                session.pendingDownloadTarget.set(null)
                return JSONObject().apply {
                    put("sessionId", session.id)
                    put("url", rawUrl)
                    put("ok", false)
                    put("downloaded", false)
                    put("error", "等待 blob 下载超时（可能 blob URL 已被页面释放，建议改用 download(ref=...) 直接点击下载按钮）。")
                }
            }
            val remaining = (startDeadline - System.currentTimeMillis()).coerceAtLeast(1_000L)
            val completed = blobRec.doneLatch.await(remaining, TimeUnit.MILLISECONDS)
            recordTimelineEntry(session, "download", blobRec.filename, ok = blobRec.status == "completed", durationMs = (System.currentTimeMillis() - blobRec.createdAtMs).coerceAtLeast(0L))
            return blobRec.toJson().apply {
                put("downloaded", blobRec.status == "completed")
                if (!completed) put("timedOut", true)
                if (blobRec.status == "failed" || blobRec.status == "cancelled") put("ok", false)
            }
        }

        // Sub-mode A2: http(s): / data: direct streaming download
        val record = BrowserDownloadRecord(
            id = "dl_${UUID.randomUUID().toString().replace("-", "").take(8)}",
            sessionId = session.id,
            url = rawUrl,
            filename = suggestedName,
            mimeType = AppFileExport.mimeTypeForFileName(suggestedName),
            target = "workspace",
        )
        recordDownload(session, record)
        val referer = session.currentUrl.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
        val ua = withSessionLock(session, actionLabel = "正在下载文件…") {
            var uaVal: String? = null
            val latch = CountDownLatch(1)
            mainHandler.post {
                uaVal = runCatching { session.webView.settings.userAgentString }.getOrNull()
                latch.countDown()
            }
            latch.await(1_500L, TimeUnit.MILLISECONDS)
            uaVal
        }

        browserDownloadExecutor.execute {
            executeDownloadToRecord(
                appContext = context.applicationContext,
                session = session,
                record = record,
                userAgent = ua,
                referer = referer,
                requestCwd = requestCwd,
                explicitOutputPath = outputPath,
                alsoExportToPublic = saveToPublic,
                allowInPageFallback = true,
            )
        }
        val completed = record.doneLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
        recordTimelineEntry(session, "download", record.filename, ok = record.status == "completed", durationMs = (System.currentTimeMillis() - record.createdAtMs).coerceAtLeast(0L))
        val out = record.toJson()
        out.put("downloaded", record.status == "completed")
        if (!completed) {
            out.put("timedOut", true)
        }
        if (record.status == "failed" || record.status == "cancelled") out.put("ok", false)
        return out
    }

    // Mode B: Click ref/selector/role/name and wait for DownloadListener / <a download> / blob stream to fire.
    val triggerLatch = CountDownLatch(1)
    val prevRec = session.latestTriggeredDownload.get()
    val deadlineMs = System.currentTimeMillis() + timeoutMs
    session.pendingDownloadLatch.set(triggerLatch)
    session.pendingDownloadTarget.set(
        PendingDownloadTarget(
            outputPath = outputPath,
            saveToPublicDownload = saveToPublic,
            requestCwd = requestCwd,
        ),
    )
    val clickRes = try {
        val clickSpec = JSONObject().apply {
            put("sessionId", session.id)
            if (parsedRef != null) put("ref", spec.optString("ref"))
            if (selector != null) put("selector", selector)
            if (role != null) put("role", role)
            if (name != null) put("name", name)
            spec.optString("snapshotId").trim().takeIf { it.isNotEmpty() }?.let { put("snapshotId", it) }
            put("waitMs", 250L)
            put("_suppressAutoDiff", true)
        }
        clickImpl(clickSpec)
    } catch (t: Throwable) {
        session.pendingDownloadLatch.compareAndSet(triggerLatch, null)
        session.pendingDownloadTarget.set(null)
        throw t
    }
    if (!clickRes.optBoolean("clicked", false)) {
        session.pendingDownloadLatch.compareAndSet(triggerLatch, null)
        session.pendingDownloadTarget.set(null)
        return clickRes.put("downloaded", false)
    }
    val triggerWaitMs = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(1_000L)
    val triggered = triggerLatch.await(triggerWaitMs, TimeUnit.MILLISECONDS)
    session.pendingDownloadLatch.compareAndSet(triggerLatch, null)
    val dlRec = session.latestTriggeredDownload.get()?.takeIf { it !== prevRec }
    if (!triggered || dlRec == null) {
        session.pendingDownloadTarget.set(null)
        return JSONObject().apply {
            put("sessionId", session.id)
            put("ok", false)
            put("downloaded", false)
            put("reason", "no_download_triggered")
            put("hint", "点击目标元素后未触发浏览器下载；如果是直接链接可读取 href 后调用 web_browser(action=\"download\", url=...)。")
        }
    }
    val remainingMs = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(1_000L)
    val finished = dlRec.doneLatch.await(remainingMs, TimeUnit.MILLISECONDS)
    recordTimelineEntry(session, "download", dlRec.filename, ok = dlRec.status == "completed", durationMs = (System.currentTimeMillis() - dlRec.createdAtMs).coerceAtLeast(0L))
    return dlRec.toJson().apply {
        put("downloaded", dlRec.status == "completed")
        if (!finished) put("timedOut", true)
        if (dlRec.status == "failed" || dlRec.status == "cancelled") put("ok", false)
    }
}

internal fun HeadlessBrowserEngine.downloadsImpl(context: Context, spec: JSONObject): JSONObject {
    val downloadAction = spec.optString("downloadAction").trim().lowercase(Locale.US)
    val downloadId = spec.optString("downloadId").trim()

    if (downloadAction == "cancel") {
        if (downloadId.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "downloadAction=\"cancel\" 需要提供 downloadId。"))
        }
        val cancelled = cancelDownloadImpl(downloadId)
        val rec = findDownloadRecordById(downloadId)
        return JSONObject().apply {
            put("cancelled", cancelled)
            put("downloadId", downloadId)
            if (rec != null) put("download", rec.toJson())
        }
    }

    if (downloadAction == "export") {
        if (downloadId.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "downloadAction=\"export\" 需要提供 downloadId。"))
        }
        val exported = exportDownloadToPublicImpl(context, downloadId)
        val rec = findDownloadRecordById(downloadId)
        return JSONObject().apply {
            put("exported", exported)
            put("downloadId", downloadId)
            if (rec != null) put("download", rec.toJson())
        }
    }

    val sessionId = spec.optString("sessionId").trim()
    val session = if (sessionId.isNotEmpty()) requireSession(sessionId) else resolveActiveSessionOrNull()
    val clear = spec.optBoolean("clear", false) || downloadAction == "clear"
    val waitForLatest = spec.optBoolean("waitForLatest", false)
    val timeoutMs = spec.optLong("timeoutMs", 20_000L).coerceIn(1_000L, 120_000L)
    val limit = spec.optInt("limit", 50).coerceIn(1, 100)

    if (waitForLatest) {
        val latest = if (session != null) {
            synchronized(session.downloads) { session.downloads.lastOrNull() }
        } else {
            synchronized(recentDownloads) { recentDownloads.lastOrNull() }
        }
        latest?.doneLatch?.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    val list: List<BrowserDownloadRecord> = if (session != null) {
        synchronized(session.downloads) {
            val snap = session.downloads.toList()
            if (clear) session.downloads.clear()
            snap.takeLast(limit)
        }
    } else {
        synchronized(recentDownloads) {
            val snap = recentDownloads.toList()
            if (clear) recentDownloads.clear()
            snap.takeLast(limit)
        }
    }
    val arr = JSONArray()
    for (rec in list) arr.put(rec.toJson())
    return JSONObject().apply {
        session?.let { put("sessionId", it.id) }
        put("count", arr.length())
        put("downloads", arr)
    }
}

/**
 * Uploads one or more local files (`files: string[]` or `file: string`) into an `<input type="file">`
 * or custom upload trigger button (`ref` / `selector` / `role`+`name`) via WebView's native `onShowFileChooser` hook.
 */
internal fun HeadlessBrowserEngine.uploadImpl(context: Context, spec: JSONObject): JSONObject {
    requireBackgroundThread("upload")
    val session = requireSession(spec.optString("sessionId"))
    val parsedRef = parseBrowserRef(spec.optString("ref"))
    val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    val role = spec.optString("role").trim().takeIf { it.isNotEmpty() }
    val name = spec.optString("name").trim().takeIf { it.isNotEmpty() }
    val explicitEpoch = parseSnapshotEpochParam(spec, parsedRef)
    if (parsedRef == null && selector == null && role == null && name == null) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "upload 需要提供 ref、selector 或 role/name 参数。"))
    }
    val rawFiles = ArrayList<String>()
    spec.optJSONArray("files")?.let { arr ->
        for (i in 0 until arr.length()) {
            val p = arr.optString(i).trim()
            if (p.isNotEmpty()) rawFiles.add(p)
        }
    }
    val singleFile = spec.optString("file").trim()
    if (singleFile.isNotEmpty() && rawFiles.isEmpty()) rawFiles.add(singleFile)
    if (rawFiles.isEmpty()) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "upload 需要提供 file 或 files 参数（至少一个本地文件路径）。"))
    }

    val resolvedUris = ArrayList<Uri>(rawFiles.size)
    val resolvedMeta = JSONArray()
    for (rawPath in rawFiles) {
        val uri = MediaPathResolver.resolveInputUri(context, rawPath)
        resolvedUris.add(uri)
        val fileObj = if (uri.scheme == "file" && uri.path != null) File(uri.path!!) else null
        resolvedMeta.put(
            JSONObject().apply {
                put("input", rawPath)
                put("name", fileObj?.name ?: uri.lastPathSegment ?: rawPath.substringAfterLast('/'))
                if (fileObj != null) put("bytes", fileObj.length())
            },
        )
    }

    val waitMs = spec.optLong("waitMs", 200L).coerceIn(0L, 15_000L)
    val consumedLatch = CountDownLatch(1)
    session.pendingUploadUris.set(resolvedUris.toTypedArray())
    session.pendingUploadConsumedLatch.set(consumedLatch)

    return try {
        withSessionLock(session, actionLabel = "正在上传文件…") {
            val beforeUrl = session.currentUrl
            val beforeTitle = session.title
            val beforeDialogs = synchronized(session.dialogLog) { session.dialogLog.size }
            val beforeConsoleErr = countConsoleErrors(session)
            val beforeTabs = synchronized(session.openedChildSessionIds) { session.openedChildSessionIds.size }
            val beforeDownloads = synchronized(session.downloads) { session.downloads.size }

            fun prepareUploadTarget(forcePinInnerInput: Boolean): JSONObject {
                val args = JSONObject().apply {
                    if (parsedRef != null) put("ref", parsedRef.ref)
                    if (explicitEpoch != null) put("expectedEpoch", explicitEpoch)
                    if (selector != null) put("selector", selector)
                    if (role != null) put("role", role)
                    if (name != null) put("name", name)
                    put("forcePinInnerInput", forcePinInnerInput)
                }
                return callAgentOp(session, "prepUploadTarget", args, 5_000L)
            }

            fun tapPrepared(prep: JSONObject) {
                dispatchNativeWebViewTap(
                    session = session,
                    vpX = prep.optDouble("topX", 40.0),
                    vpY = prep.optDouble("topY", 40.0),
                    viewportWidth = prep.optDouble("vw", session.width.toDouble()).coerceAtLeast(1.0),
                    viewportHeight = prep.optDouble("vh", session.height.toDouble()).coerceAtLeast(1.0),
                    vpOffsetX = prep.optDouble("vpOffsetX", 0.0),
                    vpOffsetY = prep.optDouble("vpOffsetY", 0.0),
                    vpScale = prep.optDouble("vpScale", 1.0),
                )
            }

            var consumed = false
            try {
                val prep = prepareUploadTarget(forcePinInnerInput = false)
                if (!prep.optBoolean("triggered", false)) {
                    return@withSessionLock prep.put("uploaded", false).put("ok", false)
                }
                emitAgentVisualEvent(
                    session = session,
                    kind = "upload",
                    label = "${resolvedUris.size} file(s)",
                    vpX = prep.optDouble("topX", 40.0),
                    vpY = prep.optDouble("topY", 40.0),
                    vpW = prep.optDouble("vw", session.width.toDouble()),
                    vpH = prep.optDouble("vh", session.height.toDouble()),
                )
                tapPrepared(prep)
                consumed = consumedLatch.await(1_800L, TimeUnit.MILLISECONDS)
                if (!consumed && prep.optBoolean("canRetryInnerFile", false)) {
                    val retryPrep = prepareUploadTarget(forcePinInnerInput = true)
                    if (retryPrep.optBoolean("triggered", false)) {
                        tapPrepared(retryPrep)
                        consumed = consumedLatch.await(2_500L, TimeUnit.MILLISECONDS)
                    }
                }
            } finally {
                runCatching { callAgentOp(session, "restoreUploadTarget", timeoutMs = 1_500L) }
            }

            if (waitMs > 0L) awaitSessionPause(session, waitMs)
            waitSmartSettle(session)
            val res = JSONObject().apply {
                put("uploaded", consumed)
                put("fileCount", resolvedUris.size)
                put("files", resolvedMeta)
                if (!consumed) {
                    put("reason", "file_chooser_not_triggered")
                    put("hint", "原生触摸点击后未触发系统文件选择器，请确认 ref/selector 指向的是 <input type=\"file\"> 或实际触发文件选择的上传按钮。")
                }
            }
            attachPostActionFeedback(
                session = session,
                result = res,
                beforeUrl = beforeUrl,
                beforeTitle = beforeTitle,
                beforeDialogs = beforeDialogs,
                actionSucceeded = consumed,
                beforeConsoleErrors = beforeConsoleErr,
                beforeChildTabs = beforeTabs,
                beforeDownloads = beforeDownloads,
                spec = spec,
                actionName = "upload",
                actionDetail = rawFiles.joinToString(", ") { it.substringAfterLast('/') }.take(60),
            )
        }
    } finally {
        session.pendingUploadUris.set(null)
        session.pendingUploadConsumedLatch.compareAndSet(consumedLatch, null)
    }
}

// ------------------------------------------------ UI Open / Share Helpers ----

internal fun openDownloadedNotice(context: Context, notice: BrowserDownloadNotice): Boolean {
    val uri = resolveShareableNoticeUri(context, notice) ?: return false
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, notice.mimeType.ifBlank { "*/*" })
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return runCatching {
        context.startActivity(Intent.createChooser(intent, notice.filename).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)
}

internal fun shareDownloadedNotice(context: Context, notice: BrowserDownloadNotice): Boolean {
    val uri = resolveShareableNoticeUri(context, notice) ?: return false
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = notice.mimeType.ifBlank { "*/*" }
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_TITLE, notice.filename)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return runCatching {
        context.startActivity(Intent.createChooser(intent, notice.filename).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)
}

private fun resolveShareableNoticeUri(context: Context, notice: BrowserDownloadNotice): Uri? {
    notice.contentUri?.takeIf { it.startsWith("content://", true) }?.let {
        return Uri.parse(it)
    }
    val hostPath = notice.hostPath?.takeIf { it.isNotBlank() } ?: return null
    val file = File(hostPath)
    if (!file.isFile) return null
    return runCatching {
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }.getOrNull()
}
