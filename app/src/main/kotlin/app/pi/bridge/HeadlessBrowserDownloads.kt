package app.pi.bridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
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
 * Full download & file-upload subsystem for [HeadlessBrowserEngine]:
 *  - Dual-directory download routing:
 *      * Manual user downloads in headed mode -> public `/storage/emulated/0/Download/`
 *        via `MediaStore.Downloads` ([AppFileExport.export]), returning a `content://` URI
 *        with instant open/share support.
 *      * AI-triggered downloads -> `<workspace>/downloads/` (or explicit `outputPath`),
 *        with optional `saveToPublicDownload=true` mirror to public `Download/`.
 *  - Supports `http://`, `https://` (reusing session cookies, User-Agent, and Referer across
 *    redirects), `data:` URIs, and WebView-internal `blob:` downloads via JS `fetch()` bridge.
 *  - Supports silent AI file upload (`action="upload"`) and interactive Android system file
 *    picker (`BrowserFileChooserBridge`) via `WebChromeClient.onShowFileChooser`.
 */

internal const val MAX_HTTP_DOWNLOAD_BYTES: Long = 100L * 1024L * 1024L // 100 MiB safety cap
internal const val MAX_INLINE_DOWNLOAD_BYTES: Int = 32 * 1024 * 1024 // 32 MiB cap for blob:/data:
private const val MAX_DOWNLOAD_REDIRECTS = 8
private const val DOWNLOAD_CONNECT_TIMEOUT_MS = 15_000
private const val DOWNLOAD_READ_TIMEOUT_MS = 30_000

private val browserDownloadExecutor = Executors.newFixedThreadPool(2) { r ->
    Thread(r, "pi-browser-dl").apply { isDaemon = true }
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

internal fun shouldSaveDownloadToPublicDir(
    fromUser: Boolean,
    explicitSaveToPublic: Boolean?,
    explicitOutputPath: String?,
): Boolean {
    if (explicitSaveToPublic != null) return explicitSaveToPublic
    if (!explicitOutputPath.isNullOrBlank()) return false
    return fromUser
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

internal fun parseDataUriPayload(dataUri: String, maxBytes: Int = MAX_INLINE_DOWNLOAD_BYTES): ParsedDataUri? {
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
    latestDownloadNotice = record.toUiNotice()
    publishUiState()
}

internal fun HeadlessBrowserEngine.updateDownloadNotice(record: BrowserDownloadRecord) {
    latestDownloadNotice = record.toUiNotice()
    publishUiState()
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
    val fromUser = session.isHeaded && (userTakeover || pendingUserRequestHolder != null || session.userOpened)
    val saveToPublic = shouldSaveDownloadToPublicDir(fromUser = fromUser, explicitSaveToPublic = null, explicitOutputPath = null)

    if (url.startsWith("blob:", ignoreCase = true)) {
        val suggested = inferDownloadFilename(url, contentDisposition, mimeType, fallbackPrefix = "blob")
        val qUrl = JSONObject.quote(url)
        val qName = JSONObject.quote(suggested)
        val qMime = JSONObject.quote(mimeType.orEmpty())
        val triggerJs = """
            (() => {
              if (typeof window.__piFetchBlobDownload === 'function') {
                window.__piFetchBlobDownload($qUrl, $qName, $qMime, ${if (fromUser) "true" else "false"});
              }
            })()
        """.trimIndent()
        mainHandler.post {
            if (!session.destroyed && !session.renderProcessGone) {
                runCatching { session.webView.evaluateJavascript(triggerJs, null) }
            }
        }
        return
    }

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
        target = if (saveToPublic) "public_download" else "workspace",
        fromUser = fromUser,
    )
    recordDownload(session, record)

    val referer = session.currentUrl.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
    val ua = userAgent?.takeIf { it.isNotBlank() }
        ?: runCatching { session.webView.settings.userAgentString }.getOrNull()
    val requestCwd = session.requestCwd

    browserDownloadExecutor.execute {
        executeDownloadToRecord(
            appContext = appContext,
            session = session,
            record = record,
            userAgent = ua,
            referer = referer,
            requestCwd = requestCwd,
            explicitOutputPath = null,
            alsoExportToPublic = saveToPublic,
            publicOnly = saveToPublic,
        )
    }
}

internal fun HeadlessBrowserEngine.onBlobDownloadPayload(
    appContext: Context,
    session: BrowserSession,
    msg: JSONObject,
) {
    val url = msg.optString("url", "blob:")
    val rawName = msg.optString("filename").trim()
    val rawMime = msg.optString("mimeType").trim().ifEmpty { "application/octet-stream" }
    val fromUser = msg.optBoolean("fromUser", false) ||
        (session.isHeaded && (userTakeover || pendingUserRequestHolder != null || session.userOpened))
    val error = msg.optString("error").trim()
    val base64 = msg.optString("base64", "")
    val saveToPublic = shouldSaveDownloadToPublicDir(fromUser = fromUser, explicitSaveToPublic = null, explicitOutputPath = null)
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
        target = if (saveToPublic) "public_download" else "workspace",
        fromUser = fromUser,
    )
    recordDownload(session, record)
    if (error.isNotEmpty() || base64.isEmpty()) {
        record.status = "failed"
        record.error = error.ifEmpty { "无法读取 blob 下载内容。" }
        record.doneLatch.countDown()
        updateDownloadNotice(record)
        return
    }
    val requestCwd = session.requestCwd
    browserDownloadExecutor.execute {
        try {
            val decoded = Base64.getDecoder().decode(base64)
            if (decoded.size > MAX_INLINE_DOWNLOAD_BYTES) {
                throw IOException("blob 文件超过 ${MAX_INLINE_DOWNLOAD_BYTES / (1024 * 1024)} MB 限制。")
            }
            commitBytesToRecord(
                appContext = appContext,
                record = record,
                bytes = decoded,
                requestCwd = requestCwd,
                explicitOutputPath = null,
                alsoExportToPublic = saveToPublic,
                publicOnly = saveToPublic,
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
    publicOnly: Boolean,
) {
    MediaPathResolver.withRequestCwd(appContext, requestCwd) {
        if (publicOnly) {
            val tmpFile = File.createTempFile("pi_br_dl_", ".tmp", appContext.cacheDir)
            try {
                BufferedOutputStream(FileOutputStream(tmpFile), FILE_BUFFER_BYTES).use { it.write(bytes) }
                val exported = AppFileExport.export(
                    context = appContext,
                    name = record.filename,
                    text = null,
                    base64 = null,
                    mimeType = record.mimeType,
                    sourceFile = tmpFile,
                )
                record.bytes = exported.optLong("bytes", bytes.size.toLong())
                record.filename = exported.optString("displayName", record.filename)
                record.contentUri = exported.optString("uri").takeIf { it.isNotBlank() }
                record.publicDownloadUri = record.contentUri
                record.status = "completed"
            } finally {
                runCatching { tmpFile.delete() }
            }
        } else {
            val outFile = if (!explicitOutputPath.isNullOrBlank()) {
                MediaPathResolver.resolveOutputFile(appContext, explicitOutputPath, record.filename)
            } else {
                val dlDir = MediaPathResolver.resolveOutputDir(appContext, null, "downloads")
                resolveUniqueDownloadFile(dlDir, record.filename)
            }
            BufferedOutputStream(FileOutputStream(outFile), FILE_BUFFER_BYTES).use { it.write(bytes) }
            record.bytes = outFile.length()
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
    }
    record.doneLatch.countDown()
    updateDownloadNotice(record)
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
    publicOnly: Boolean,
) {
    try {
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
                publicOnly = publicOnly,
            )
            return
        }

        val tmpFile = File.createTempFile("pi_br_dl_", ".part", appContext.cacheDir)
        try {
            var currentUrl = record.url
            var conn: HttpURLConnection? = null
            val cm = session.cookieManager()
            var hops = 0
            while (hops <= MAX_DOWNLOAD_REDIRECTS) {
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
                    val cookieHeader = runCatching { cm.getCookie(currentUrl) }.getOrNull()
                    if (!cookieHeader.isNullOrBlank()) setRequestProperty("Cookie", cookieHeader)
                }
                val code = c.responseCode
                if (code in setOf(301, 302, 303, 307, 308)) {
                    val loc = c.getHeaderField("Location")?.trim().orEmpty()
                    c.disconnect()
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
                if (expectedLen > MAX_HTTP_DOWNLOAD_BYTES) {
                    throw IOException("文件大小（${expectedLen / (1024 * 1024)} MB）超过单次下载上限（${MAX_HTTP_DOWNLOAD_BYTES / (1024 * 1024)} MB）。")
                }
                var total = 0L
                activeConn.inputStream.use { input ->
                    BufferedOutputStream(FileOutputStream(tmpFile), FILE_BUFFER_BYTES).use { out ->
                        val buf = ByteArray(FILE_BUFFER_BYTES)
                        while (true) {
                            val read = input.read(buf)
                            if (read < 0) break
                            total += read.toLong()
                            if (total > MAX_HTTP_DOWNLOAD_BYTES) {
                                throw IOException("下载体积超过 ${MAX_HTTP_DOWNLOAD_BYTES / (1024 * 1024)} MB 上限。")
                            }
                            out.write(buf, 0, read)
                        }
                    }
                }
                if (total <= 0L) throw IOException("服务器返回空文件（0 bytes）。")
                MediaPathResolver.withRequestCwd(appContext, requestCwd) {
                    if (publicOnly) {
                        val exported = AppFileExport.export(
                            context = appContext,
                            name = record.filename,
                            text = null,
                            base64 = null,
                            mimeType = record.mimeType,
                            sourceFile = tmpFile,
                        )
                        record.bytes = exported.optLong("bytes", total)
                        record.filename = exported.optString("displayName", record.filename)
                        record.contentUri = exported.optString("uri").takeIf { it.isNotBlank() }
                        record.publicDownloadUri = record.contentUri
                        record.status = "completed"
                    } else {
                        val outFile = if (!explicitOutputPath.isNullOrBlank()) {
                            MediaPathResolver.resolveOutputFile(appContext, explicitOutputPath, record.filename)
                        } else {
                            val dlDir = MediaPathResolver.resolveOutputDir(appContext, null, "downloads")
                            resolveUniqueDownloadFile(dlDir, record.filename)
                        }
                        if (!tmpFile.renameTo(outFile)) {
                            tmpFile.inputStream().use { inp ->
                                BufferedOutputStream(FileOutputStream(outFile), FILE_BUFFER_BYTES).use { out ->
                                    inp.copyTo(out, FILE_BUFFER_BYTES)
                                }
                            }
                        }
                        record.bytes = outFile.length()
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
                }
            } finally {
                activeConn.disconnect()
            }
        } finally {
            runCatching { if (tmpFile.exists()) tmpFile.delete() }
        }
    } catch (t: Throwable) {
        record.status = "failed"
        record.error = t.message ?: t::class.java.simpleName
    } finally {
        record.doneLatch.countDown()
        updateDownloadNotice(record)
    }
}

// ------------------------------------------------ Agent Tool Actions: Download & Upload ----

internal fun HeadlessBrowserEngine.downloadImpl(context: Context, spec: JSONObject): JSONObject {
    requireBackgroundThread("download")
    val session = requireSession(spec.optString("sessionId"))
    val rawUrl = spec.optString("url").trim()
    val ref = normalizeBrowserRef(spec.optString("ref"))
    val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    val outputPath = spec.optString("outputPath").trim().takeIf { it.isNotEmpty() }
    val saveToPublic = spec.optBoolean("saveToPublicDownload", false)
    val timeoutMs = spec.optLong("timeoutMs", 30_000L).coerceIn(2_000L, 120_000L)

    if (rawUrl.isEmpty() && ref == null && selector == null) {
        throw DeviceActionException(
            DeviceDenial(DeviceDenial.BAD_REQUEST, "download 需要提供 url、ref 或 selector 参数。"),
        )
    }

    // Mode A: Direct authenticated download using the session's cookies, UA, and Referer.
    if (rawUrl.isNotEmpty()) {
        if (!isAllowedDownloadScheme(rawUrl)) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "不支持的下载协议：$rawUrl（仅支持 http://、https://、data:、blob:）。"),
            )
        }
        val suggestedName = inferDownloadFilename(rawUrl, null, null)
        val record = BrowserDownloadRecord(
            id = "dl_${UUID.randomUUID().toString().replace("-", "").take(8)}",
            sessionId = session.id,
            url = rawUrl,
            filename = suggestedName,
            mimeType = AppFileExport.mimeTypeForFileName(suggestedName),
            target = "workspace",
            fromUser = false,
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
        val requestCwd = MediaPathResolver.currentRequestCwd() ?: session.requestCwd
        if (rawUrl.startsWith("blob:", ignoreCase = true)) {
            val triggerLatch = CountDownLatch(1)
            session.pendingDownloadLatch.set(triggerLatch)
            val qUrl = JSONObject.quote(rawUrl)
            val qName = JSONObject.quote(suggestedName)
            mainHandler.post {
                if (!session.destroyed && !session.renderProcessGone) {
                    runCatching {
                        session.webView.evaluateJavascript(
                            "if(typeof window.__piFetchBlobDownload==='function'){window.__piFetchBlobDownload($qUrl,$qName,'',false);}",
                            null,
                        )
                    }
                }
            }
            triggerLatch.await(timeoutMs.coerceAtMost(15_000L), TimeUnit.MILLISECONDS)
            val blobRec = session.latestTriggeredDownload.get()
            if (blobRec != null && blobRec !== record) {
                blobRec.doneLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
                return blobRec.toJson()
            }
            return record.toJson().put("ok", false).put("error", "等待 blob 下载超时。")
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
                publicOnly = false,
            )
        }
        val completed = record.doneLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
        val out = record.toJson()
        if (!completed) {
            out.put("timedOut", true)
        }
        if (record.status == "failed") out.put("ok", false)
        return out
    }

    // Mode B: Click ref/selector and wait for WebView's DownloadListener / blob bridge to fire.
    val triggerLatch = CountDownLatch(1)
    val prevRec = session.latestTriggeredDownload.get()
    session.pendingDownloadLatch.set(triggerLatch)
    val clickRes = try {
        val clickSpec = JSONObject().apply {
            put("sessionId", session.id)
            if (ref != null) put("ref", ref)
            if (selector != null) put("selector", selector)
            put("waitMs", 300L)
        }
        clickImpl(clickSpec)
    } catch (t: Throwable) {
        session.pendingDownloadLatch.compareAndSet(triggerLatch, null)
        throw t
    }
    if (!clickRes.optBoolean("clicked", false)) {
        session.pendingDownloadLatch.compareAndSet(triggerLatch, null)
        return clickRes.put("downloaded", false)
    }
    val triggered = triggerLatch.await(timeoutMs.coerceAtMost(15_000L), TimeUnit.MILLISECONDS)
    session.pendingDownloadLatch.compareAndSet(triggerLatch, null)
    val dlRec = session.latestTriggeredDownload.get()?.takeIf { it !== prevRec }
    if (!triggered || dlRec == null) {
        return JSONObject().apply {
            put("sessionId", session.id)
            put("ok", false)
            put("downloaded", false)
            put("reason", "no_download_triggered")
            put("hint", "点击目标元素后未触发浏览器下载；如果是直接链接可读取 href 后调用 web_browser(action=\"download\", url=...)。")
        }
    }
    val finished = dlRec.doneLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
    // Optional post-move if caller provided explicit outputPath or saveToPublicDownload=true.
    if (finished && dlRec.status == "completed" && dlRec.hostPath != null) {
        val src = File(dlRec.hostPath!!)
        if (src.isFile) {
            if (outputPath != null) {
                runCatching {
                    val dest = MediaPathResolver.resolveOutputFile(context, outputPath, dlRec.filename)
                    if (dest.canonicalPath != src.canonicalPath) {
                        src.copyTo(dest, overwrite = true)
                        src.delete()
                        dlRec.hostPath = dest.absolutePath
                        dlRec.guestPath = MediaPathResolver.toGuestPath(context, dest)
                        dlRec.filename = dest.name
                    }
                }
            }
            if (saveToPublic && dlRec.publicDownloadUri == null) {
                runCatching {
                    val exported = AppFileExport.export(
                        context = context,
                        name = dlRec.filename,
                        text = null,
                        base64 = null,
                        mimeType = dlRec.mimeType,
                        sourceFile = File(dlRec.hostPath!!),
                    )
                    dlRec.publicDownloadUri = exported.optString("uri").takeIf { it.isNotBlank() }
                    dlRec.contentUri = dlRec.publicDownloadUri
                }
            }
        }
    }
    return dlRec.toJson().apply {
        put("downloaded", dlRec.status == "completed")
        if (!finished) put("timedOut", true)
        if (dlRec.status == "failed") put("ok", false)
    }
}

internal fun HeadlessBrowserEngine.downloadsImpl(spec: JSONObject): JSONObject {
    val sessionId = spec.optString("sessionId").trim()
    val session = if (sessionId.isNotEmpty()) requireSession(sessionId) else resolveActiveSessionOrNull()
    val clear = spec.optBoolean("clear", false)
    val waitForLatest = spec.optBoolean("waitForLatest", false)
    val timeoutMs = spec.optLong("timeoutMs", 20_000L).coerceIn(1_000L, 60_000L)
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
 * or custom upload trigger button (`ref` / `selector`) via WebView's native `onShowFileChooser` hook.
 */
internal fun HeadlessBrowserEngine.uploadImpl(context: Context, spec: JSONObject): JSONObject {
    requireBackgroundThread("upload")
    val session = requireSession(spec.optString("sessionId"))
    val ref = normalizeBrowserRef(spec.optString("ref"))
    val selector = spec.optString("selector").trim().takeIf { it.isNotEmpty() }
    if (ref == null && selector == null) {
        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "upload 需要提供 ref 或 selector 参数。"))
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

    val waitMs = spec.optLong("waitMs", 350L).coerceIn(0L, 15_000L)
    val consumedLatch = CountDownLatch(1)
    session.pendingUploadUris.set(resolvedUris.toTypedArray())
    session.pendingUploadConsumedLatch.set(consumedLatch)

    return try {
        withSessionLock(session, actionLabel = "正在上传文件…") {
            val beforeUrl = session.currentUrl
            val beforeTitle = session.title
            val beforeDialogs = synchronized(session.dialogLog) { session.dialogLog.size }
            val triggerScript = """
                (() => {
                  ${buildTargetResolveJs(ref, selector)}
                  if (!el) return JSON.stringify({ triggered: false, reason: __resolveReason, hint: __resolveHint });
                  if (typeof el.scrollIntoView === 'function') el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' });
                  // If caller targeted a wrapper/label around an <input type="file">, prefer clicking the input directly.
                  let target = el;
                  if (!(target.tagName === 'INPUT' && (target.type || '').toLowerCase() === 'file')) {
                    const inner = target.querySelector ? target.querySelector('input[type="file"]') : null;
                    if (inner) target = inner;
                  }
                  if (typeof target.click === 'function') {
                    target.click();
                  } else {
                    const elWin = (target.ownerDocument && target.ownerDocument.defaultView) || window;
                    const MouseEvt = elWin.MouseEvent || MouseEvent;
                    target.dispatchEvent(new MouseEvt('click', { bubbles: true, cancelable: true, view: elWin }));
                  }
                  return JSON.stringify({
                    triggered: true,
                    tagName: target.tagName || '',
                    inputType: (target.type || '').toLowerCase(),
                    rebound: __rebound,
                    frame: __frame || ''
                  });
                })()
            """.trimIndent()
            val clickRes = parseJson(evalJsSync(session, triggerScript, 5_000L))
            if (!clickRes.optBoolean("triggered", false)) {
                return@withSessionLock clickRes.put("uploaded", false).put("ok", false)
            }
            val consumed = consumedLatch.await(3_500L, TimeUnit.MILLISECONDS)
            if (waitMs > 0L) awaitSessionPause(session, waitMs)
            waitRafSettle(session)
            val res = JSONObject().apply {
                put("uploaded", consumed)
                put("fileCount", resolvedUris.size)
                put("files", resolvedMeta)
                if (!consumed) {
                    put("reason", "file_chooser_not_triggered")
                    put("hint", "点击目标元素后未触发系统文件选择器，请确认 ref/selector 指向的是 <input type=\"file\"> 或实际触发文件选择的上传按钮。")
                }
            }
            attachPostActionFeedback(session, res, beforeUrl, beforeTitle, beforeDialogs, consumed)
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
