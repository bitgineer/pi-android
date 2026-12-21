package app.pi.bridge

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.webkit.MimeTypeMap
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Serves local workspace files, phone storage media (`/sdcard/...`, `/storage/emulated/0/...`),
 * and allowlisted MediaStore `content://` URIs to local WebView origins
 * (`https://pi-local.androidplatform.net/...`) with RFC 9110 HTTP `206 Partial Content` byte-range
 * support so HTML5 `<video>` and `<audio>` elements can load and frame-accurately `seek()`.
 *
 * Security boundary:
 *  - Only active for local HTML origins (`allowLocalMedia == true`) on [LOCAL_ASSET_DOMAIN].
 *  - Remote web pages loaded over `http(s)://` never invoke this responder.
 *  - Relative assets stay strictly inside `baseDir` and never read protected credential files.
 *  - Cross-directory local paths and `content://` URIs go through [MediaPathResolver.resolveInputUri].
 */
internal object WebViewLocalMediaResponder {

    const val LOCAL_ASSET_DOMAIN = "pi-local.androidplatform.net"
    const val LOCAL_ASSET_PREFIX = "/local/"
    const val LOCAL_MEDIA_ROUTE = "/media"
    const val LOCAL_RUNTIME_PREFIX = "/pi-runtime/"

    private val ALLOWED_RUNTIME_ASSETS: Set<String> = setOf(
        "shader-transitions.js",
    )

    internal sealed class ByteRange {
        data object Full : ByteRange()

        data class Partial(
            val start: Long,
            val endInclusive: Long,
            val totalSize: Long,
        ) : ByteRange() {
            val contentLength: Long get() = endInclusive - start + 1L
        }

        data class Unsatisfiable(val totalSize: Long) : ByteRange()
    }

    internal sealed class LocalRoute {
        data object Favicon : LocalRoute()
        data class RuntimeAsset(val fileName: String) : LocalRoute()
        data class RelativeAsset(val relativePath: String) : LocalRoute()
        data class MediaSource(val rawSource: String) : LocalRoute()
    }

    private val MIME_BY_EXTENSION: Map<String, String> = mapOf(
        // Video
        "mp4" to "video/mp4",
        "m4v" to "video/mp4",
        "webm" to "video/webm",
        "mov" to "video/quicktime",
        "mkv" to "video/x-matroska",
        "ogv" to "video/ogg",
        "3gp" to "video/3gpp",
        "ts" to "video/mp2t",
        // Audio
        "mp3" to "audio/mpeg",
        "m4a" to "audio/mp4",
        "aac" to "audio/aac",
        "wav" to "audio/wav",
        "ogg" to "audio/ogg",
        "oga" to "audio/ogg",
        "opus" to "audio/ogg",
        "flac" to "audio/flac",
        "weba" to "audio/webm",
        // Image
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "webp" to "image/webp",
        "gif" to "image/gif",
        "svg" to "image/svg+xml",
        "avif" to "image/avif",
        "ico" to "image/x-icon",
        "bmp" to "image/bmp",
        // Web / Code / Fonts
        "html" to "text/html",
        "htm" to "text/html",
        "css" to "text/css",
        "js" to "application/javascript",
        "mjs" to "application/javascript",
        "cjs" to "application/javascript",
        "json" to "application/json",
        "map" to "application/json",
        "wasm" to "application/wasm",
        "vtt" to "text/vtt",
        "srt" to "text/plain",
        "txt" to "text/plain",
        "md" to "text/plain",
        "csv" to "text/csv",
        "xml" to "application/xml",
        "glsl" to "text/plain",
        "frag" to "text/plain",
        "vert" to "text/plain",
        "woff2" to "font/woff2",
        "woff" to "font/woff",
        "ttf" to "font/ttf",
        "otf" to "font/otf",
        "ttc" to "font/collection",
        "glb" to "model/gltf-binary",
        "gltf" to "model/gltf+json",
        "hdr" to "application/octet-stream",
        "exr" to "application/octet-stream",
        "pdf" to "application/pdf",
    )

    internal fun mimeTypeForFileName(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext.isEmpty() || ext == name.lowercase(Locale.US)) return "application/octet-stream"
        MIME_BY_EXTENSION[ext]?.let { return it }
        val systemMime = runCatching { MimeTypeMap.getSingleton()?.getMimeTypeFromExtension(ext) }.getOrNull()
        return systemMime?.takeIf { it.isNotBlank() && it != "*/*" } ?: "application/octet-stream"
    }

    internal fun encodingForMime(mime: String): String? {
        val lower = mime.lowercase(Locale.US)
        return if (
            lower.startsWith("text/") ||
            lower == "application/javascript" ||
            lower == "application/json" ||
            lower == "application/xml" ||
            lower == "image/svg+xml"
        ) {
            "UTF-8"
        } else {
            null
        }
    }

    internal fun extractRangeHeader(headers: Map<String, String>?): String? {
        if (headers.isNullOrEmpty()) return null
        return headers.entries.firstOrNull { it.key.equals("Range", ignoreCase = true) }?.value
    }

    /**
     * Parses a single HTTP `Range: bytes=...` header according to RFC 9110 §14.1.2.
     * Syntactically malformed or multi-range headers fall back to [ByteRange.Full] (`200 OK`);
     * syntactically valid ranges that cannot overlap `[0, totalSize)` return [ByteRange.Unsatisfiable] (`416`).
     */
    internal fun parseByteRange(rangeHeader: String?, totalSize: Long): ByteRange {
        if (rangeHeader.isNullOrBlank()) return ByteRange.Full
        val trimmed = rangeHeader.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) return ByteRange.Full
        val spec = trimmed.substring(6).trim()
        if (spec.isEmpty() || spec.contains(',')) return ByteRange.Full
        val dash = spec.indexOf('-')
        if (dash < 0) return ByteRange.Full

        val startPart = spec.substring(0, dash).trim()
        val endPart = spec.substring(dash + 1).trim()

        if (startPart.isEmpty()) {
            val suffixLen = endPart.toLongOrNull() ?: return ByteRange.Full
            if (suffixLen < 0L) return ByteRange.Full
            if (totalSize <= 0L || suffixLen == 0L) return ByteRange.Unsatisfiable(totalSize.coerceAtLeast(0L))
            val start = (totalSize - suffixLen).coerceAtLeast(0L)
            return ByteRange.Partial(start, totalSize - 1L, totalSize)
        }

        val start = startPart.toLongOrNull() ?: return ByteRange.Full
        if (start < 0L) return ByteRange.Full

        if (endPart.isEmpty()) {
            if (totalSize <= 0L || start >= totalSize) return ByteRange.Unsatisfiable(totalSize.coerceAtLeast(0L))
            return ByteRange.Partial(start, totalSize - 1L, totalSize)
        }

        val requestedEnd = endPart.toLongOrNull() ?: return ByteRange.Full
        if (requestedEnd < start) return ByteRange.Full
        if (totalSize <= 0L || start >= totalSize) return ByteRange.Unsatisfiable(totalSize.coerceAtLeast(0L))
        val end = requestedEnd.coerceAtMost(totalSize - 1L)
        return ByteRange.Partial(start, end, totalSize)
    }

    internal fun classifyLocalPath(decodedPath: String, querySource: String?): LocalRoute? {
        if (decodedPath == LOCAL_MEDIA_ROUTE || decodedPath == "/pi-media") {
            val clean = querySource?.trim().orEmpty()
            return if (clean.isNotEmpty()) LocalRoute.MediaSource(clean) else null
        }
        if (decodedPath == "/favicon.ico") return LocalRoute.Favicon
        if (decodedPath.startsWith(LOCAL_RUNTIME_PREFIX)) {
            val name = decodedPath.removePrefix(LOCAL_RUNTIME_PREFIX)
            if (
                name.isNotEmpty() &&
                !name.contains('/') &&
                !name.contains('\\') &&
                !name.contains("..") &&
                name in ALLOWED_RUNTIME_ASSETS
            ) {
                return LocalRoute.RuntimeAsset(name)
            }
            return null
        }
        if (decodedPath.startsWith(LOCAL_ASSET_PREFIX)) {
            val rel = decodedPath.removePrefix(LOCAL_ASSET_PREFIX).trimStart('/')
            return if (rel.isNotEmpty()) LocalRoute.RelativeAsset(rel) else null
        }
        if (decodedPath.startsWith("/") && decodedPath.length > 1) {
            return LocalRoute.MediaSource(decodedPath)
        }
        return null
    }

    fun intercept(
        context: Context,
        request: WebResourceRequest,
        baseDir: File?,
        allowLocalMedia: Boolean,
        requestCwd: String? = null,
    ): WebResourceResponse? {
        if (!allowLocalMedia) return null
        val uri = request.url ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (!uri.host.equals(LOCAL_ASSET_DOMAIN, ignoreCase = true)) return null

        val method = request.method?.uppercase(Locale.US) ?: "GET"
        if (method == "OPTIONS") {
            return WebResourceResponse(
                "text/plain",
                "UTF-8",
                204,
                "No Content",
                mapOf(
                    "Access-Control-Allow-Origin" to "https://$LOCAL_ASSET_DOMAIN",
                    "Access-Control-Allow-Methods" to "GET, HEAD, OPTIONS",
                    "Access-Control-Allow-Headers" to "Range, Content-Type",
                    "Accept-Ranges" to "bytes",
                ),
                ByteArrayInputStream(ByteArray(0)),
            )
        }

        if (!request.isForMainFrame && isCrossOriginSubresource(request.requestHeaders)) {
            return emptyStatusResponse(403, "Forbidden")
        }

        val isHead = method == "HEAD"
        val rangeHeader = extractRangeHeader(request.requestHeaders)
        val decodedPath = uri.path.orEmpty()
        val querySource = extractQuerySource(uri)

        return MediaPathResolver.withRequestCwd(context, requestCwd) {
            when (val route = classifyLocalPath(decodedPath, querySource)) {
                LocalRoute.Favicon -> {
                    val fav = baseDir?.let { resolveWithinBaseDir(context, it, "favicon.ico") as? BaseLookup.Found }?.file
                    if (fav != null) buildFileResponse(fav, rangeHeader, isHead)
                    else emptyStatusResponse(204, "No Content")
                }

                is LocalRoute.RuntimeAsset -> serveRuntimeAsset(context, route.fileName, isHead)

                is LocalRoute.RelativeAsset -> {
                    if (baseDir == null) return@withRequestCwd emptyStatusResponse(404, "Not Found")
                    when (val lookup = resolveWithinBaseDir(context, baseDir, route.relativePath)) {
                        is BaseLookup.Found -> buildFileResponse(lookup.file, rangeHeader, isHead)
                        BaseLookup.Blocked -> emptyStatusResponse(403, "Forbidden")
                        BaseLookup.NotFound -> emptyStatusResponse(404, "Not Found")
                    }
                }

                is LocalRoute.MediaSource -> serveMediaSource(context, route.rawSource, rangeHeader, isHead)

                null -> emptyStatusResponse(404, "Not Found")
            }
        }
    }

    private fun serveRuntimeAsset(
        context: Context,
        fileName: String,
        isHead: Boolean,
    ): WebResourceResponse {
        if (fileName !in ALLOWED_RUNTIME_ASSETS) return emptyStatusResponse(403, "Forbidden")
        val assetPath = "pi-media-v2/runtime/$fileName"
        val bytes = runCatching {
            context.assets.open(assetPath).use { it.readBytes() }
        }.getOrNull() ?: return emptyStatusResponse(404, "Not Found")
        val mime = mimeTypeForFileName(fileName)
        val encoding = encodingForMime(mime)
        val headers = LinkedHashMap<String, String>(4)
        headers["Content-Length"] = bytes.size.toString()
        headers["Access-Control-Allow-Origin"] = "https://$LOCAL_ASSET_DOMAIN"
        headers["Cache-Control"] = "public, max-age=3600"
        val body = if (isHead) ByteArray(0) else bytes
        return WebResourceResponse(mime, encoding, 200, "OK", headers, ByteArrayInputStream(body))
    }

    internal fun isCrossOriginSubresource(headers: Map<String, String>?): Boolean {
        if (headers.isNullOrEmpty()) return false
        val expectedOrigin = "https://$LOCAL_ASSET_DOMAIN"
        val origin = headers.entries.firstOrNull { it.key.equals("Origin", ignoreCase = true) }?.value?.trim()
        if (!origin.isNullOrEmpty() && !origin.equals("null", ignoreCase = true)) {
            if (!origin.equals(expectedOrigin, ignoreCase = true)) return true
        }
        val referer = headers.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value?.trim()
        if (!referer.isNullOrEmpty()) {
            val lowerRef = referer.lowercase(Locale.US)
            if (lowerRef != expectedOrigin && !lowerRef.startsWith("$expectedOrigin/")) {
                return true
            }
        }
        return false
    }

    private fun extractQuerySource(uri: Uri): String? {
        for (key in QUERY_SOURCE_KEYS) {
            val value = runCatching { uri.getQueryParameter(key) }.getOrNull()?.trim()
            if (!value.isNullOrEmpty()) return value
        }
        return null
    }

    private sealed class BaseLookup {
        data class Found(val file: File) : BaseLookup()
        data object Blocked : BaseLookup()
        data object NotFound : BaseLookup()
    }

    private fun resolveWithinBaseDir(context: Context, baseDir: File, relativePath: String): BaseLookup {
        val canonicalBase = runCatching { baseDir.canonicalFile }.getOrElse { baseDir.absoluteFile }
        val basePath = canonicalBase.path.trimEnd('/')
        val target = runCatching { File(canonicalBase, relativePath).canonicalFile }.getOrNull()
            ?: return BaseLookup.NotFound
        if (target.path != basePath && !target.path.startsWith("$basePath/")) {
            return BaseLookup.Blocked
        }
        if (MediaPathResolver.isSensitiveFile(context, target)) {
            return BaseLookup.Blocked
        }
        if (!target.isFile || !target.canRead()) {
            return BaseLookup.NotFound
        }
        return BaseLookup.Found(target)
    }

    private fun serveMediaSource(
        context: Context,
        rawSource: String,
        rangeHeader: String?,
        isHead: Boolean,
    ): WebResourceResponse {
        val resolvedUri = try {
            MediaPathResolver.resolveInputUri(context, rawSource)
        } catch (err: DeviceActionException) {
            return when (err.denial.code) {
                DeviceDenial.BLOCKED_BY_POLICY -> emptyStatusResponse(403, "Forbidden")
                DeviceDenial.BAD_REQUEST -> emptyStatusResponse(400, "Bad Request")
                else -> emptyStatusResponse(404, "Not Found")
            }
        } catch (_: Throwable) {
            return emptyStatusResponse(404, "Not Found")
        }

        return when {
            resolvedUri.scheme.equals("content", ignoreCase = true) ->
                buildContentUriResponse(context, resolvedUri, rangeHeader, isHead)
            resolvedUri.scheme.equals("file", ignoreCase = true) -> {
                val file = File(resolvedUri.path.orEmpty())
                if (!file.isFile || !file.canRead()) emptyStatusResponse(404, "Not Found")
                else buildFileResponse(file, rangeHeader, isHead)
            }
            else -> emptyStatusResponse(404, "Not Found")
        }
    }

    private fun buildFileResponse(
        file: File,
        rangeHeader: String?,
        isHead: Boolean,
    ): WebResourceResponse {
        val mime = mimeTypeForFileName(file.name)
        val encoding = encodingForMime(mime)
        val totalSize = file.length()
        return when (val range = parseByteRange(rangeHeader, totalSize)) {
            is ByteRange.Unsatisfiable -> unsatisfiableResponse(range.totalSize)
            is ByteRange.Partial -> {
                val headers = buildHeaders(
                    contentLength = range.contentLength,
                    contentRange = "bytes ${range.start}-${range.endInclusive}/${range.totalSize}",
                )
                val stream = if (isHead) {
                    ByteArrayInputStream(ByteArray(0))
                } else {
                    runCatching { BoundedFileInputStream(file, range.start, range.contentLength) }.getOrElse {
                        return emptyStatusResponse(500, "Internal Server Error")
                    }
                }
                WebResourceResponse(mime, encoding, 206, "Partial Content", headers, stream)
            }
            ByteRange.Full -> {
                val headers = buildHeaders(contentLength = totalSize, contentRange = null)
                val stream = if (isHead || totalSize == 0L) {
                    ByteArrayInputStream(ByteArray(0))
                } else {
                    runCatching { BoundedFileInputStream(file, 0L, totalSize) }.getOrElse {
                        return emptyStatusResponse(500, "Internal Server Error")
                    }
                }
                WebResourceResponse(mime, encoding, 200, "OK", headers, stream)
            }
        }
    }

    private fun buildContentUriResponse(
        context: Context,
        uri: Uri,
        rangeHeader: String?,
        isHead: Boolean,
    ): WebResourceResponse {
        val resolver = context.contentResolver
        val mime = runCatching { resolver.getType(uri) }.getOrNull()
            ?.takeIf { it.isNotBlank() && it != "*/*" }
            ?: mimeTypeForFileName(uri.lastPathSegment.orEmpty())
        val encoding = encodingForMime(mime)
        val pfd = runCatching { resolver.openFileDescriptor(uri, "r") }.getOrNull()
            ?: return emptyStatusResponse(404, "Not Found")

        val statSize = pfd.statSize
        if (statSize < 0L) {
            if (isHead) {
                runCatching { pfd.close() }
                return WebResourceResponse(
                    mime,
                    encoding,
                    200,
                    "OK",
                    mapOf("Access-Control-Allow-Origin" to "https://$LOCAL_ASSET_DOMAIN", "Cache-Control" to "no-store"),
                    ByteArrayInputStream(ByteArray(0)),
                )
            }
            val stream = runCatching { PfdInputStream(pfd) }.getOrElse {
                runCatching { pfd.close() }
                return emptyStatusResponse(500, "Internal Server Error")
            }
            return WebResourceResponse(
                mime,
                encoding,
                200,
                "OK",
                mapOf("Access-Control-Allow-Origin" to "https://$LOCAL_ASSET_DOMAIN", "Cache-Control" to "no-store"),
                stream,
            )
        }

        return when (val range = parseByteRange(rangeHeader, statSize)) {
            is ByteRange.Unsatisfiable -> {
                runCatching { pfd.close() }
                unsatisfiableResponse(range.totalSize)
            }
            is ByteRange.Partial -> {
                val headers = buildHeaders(
                    contentLength = range.contentLength,
                    contentRange = "bytes ${range.start}-${range.endInclusive}/${range.totalSize}",
                )
                if (isHead) {
                    runCatching { pfd.close() }
                    WebResourceResponse(mime, encoding, 206, "Partial Content", headers, ByteArrayInputStream(ByteArray(0)))
                } else {
                    val partialStream = runCatching { BoundedPfdInputStream(pfd, range.start, range.contentLength) }.getOrNull()
                    if (partialStream != null) {
                        WebResourceResponse(mime, encoding, 206, "Partial Content", headers, partialStream)
                    } else {
                        // Non-seekable pipe FD: per RFC 9110 §14.1.2, fall back to full 200 OK sequential stream.
                        val fallback = runCatching { PfdInputStream(pfd) }.getOrElse {
                            runCatching { pfd.close() }
                            return emptyStatusResponse(500, "Internal Server Error")
                        }
                        WebResourceResponse(
                            mime,
                            encoding,
                            200,
                            "OK",
                            mapOf("Access-Control-Allow-Origin" to "https://$LOCAL_ASSET_DOMAIN", "Cache-Control" to "no-store"),
                            fallback,
                        )
                    }
                }
            }
            ByteRange.Full -> {
                val headers = buildHeaders(contentLength = statSize, contentRange = null)
                if (isHead || statSize == 0L) {
                    runCatching { pfd.close() }
                    WebResourceResponse(mime, encoding, 200, "OK", headers, ByteArrayInputStream(ByteArray(0)))
                } else {
                    val stream = runCatching { BoundedPfdInputStream(pfd, 0L, statSize) }.getOrElse {
                        // Non-seekable pipe FD from content provider: fall back to sequential stream.
                        runCatching { PfdInputStream(pfd) }.getOrElse {
                            runCatching { pfd.close() }
                            return emptyStatusResponse(500, "Internal Server Error")
                        }
                    }
                    WebResourceResponse(mime, encoding, 200, "OK", headers, stream)
                }
            }
        }
    }

    private fun buildHeaders(contentLength: Long, contentRange: String?): Map<String, String> {
        val map = LinkedHashMap<String, String>(5)
        map["Accept-Ranges"] = "bytes"
        map["Content-Length"] = contentLength.coerceAtLeast(0L).toString()
        if (contentRange != null) map["Content-Range"] = contentRange
        map["Access-Control-Allow-Origin"] = "https://$LOCAL_ASSET_DOMAIN"
        map["Cache-Control"] = "no-store"
        return map
    }

    private fun unsatisfiableResponse(totalSize: Long): WebResourceResponse =
        WebResourceResponse(
            "text/plain",
            "UTF-8",
            416,
            "Range Not Satisfiable",
            mapOf(
                "Accept-Ranges" to "bytes",
                "Content-Range" to "bytes */$totalSize",
                "Content-Length" to "0",
                "Access-Control-Allow-Origin" to "https://$LOCAL_ASSET_DOMAIN",
            ),
            ByteArrayInputStream(ByteArray(0)),
        )

    private fun emptyStatusResponse(status: Int, reason: String): WebResourceResponse =
        WebResourceResponse(
            "text/plain",
            "UTF-8",
            status,
            reason,
            mapOf("Content-Length" to "0", "Access-Control-Allow-Origin" to "https://$LOCAL_ASSET_DOMAIN"),
            ByteArrayInputStream(ByteArray(0)),
        )

    /**
     * Zero-copy, bounded random-access slice over a local [File] with O(1) seek and idempotent close.
     */
    internal class BoundedFileInputStream(
        file: File,
        startOffset: Long,
        length: Long,
    ) : InputStream() {
        private val raf: RandomAccessFile
        private var remaining: Long = length.coerceAtLeast(0L)
        private val closed = AtomicBoolean(false)

        init {
            val opened = RandomAccessFile(file, "r")
            try {
                if (startOffset > 0L) opened.seek(startOffset)
            } catch (err: Throwable) {
                runCatching { opened.close() }
                throw err
            }
            raf = opened
        }

        override fun read(): Int {
            if (closed.get() || remaining <= 0L) return -1
            val value = raf.read()
            if (value >= 0) remaining--
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || len > b.size - off) throw IndexOutOfBoundsException()
            if (len == 0) return 0
            if (closed.get() || remaining <= 0L) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = raf.read(b, off, toRead)
            if (n > 0) remaining -= n.toLong()
            return n
        }

        override fun skip(n: Long): Long {
            if (closed.get() || n <= 0L || remaining <= 0L) return 0L
            val toSkip = minOf(n, remaining)
            raf.seek(raf.filePointer + toSkip)
            remaining -= toSkip
            return toSkip
        }

        override fun available(): Int =
            if (closed.get()) 0 else minOf(remaining, Int.MAX_VALUE.toLong()).toInt()

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                runCatching { raf.close() }
            }
        }
    }

    /**
     * Bounded seekable stream backed by an Android MediaStore [ParcelFileDescriptor],
     * closing both the [FileInputStream] and underlying [ParcelFileDescriptor] on EOF/cancel.
     */
    private class BoundedPfdInputStream(
        private val pfd: ParcelFileDescriptor,
        startOffset: Long,
        length: Long,
    ) : InputStream() {
        private val fis: FileInputStream
        private var remaining: Long = length.coerceAtLeast(0L)
        private val closed = AtomicBoolean(false)

        init {
            val opened = FileInputStream(pfd.fileDescriptor)
            try {
                // Probe seekability even when startOffset == 0L so non-seekable pipes fail cleanly
                // and trigger the sequential PfdInputStream fallback.
                opened.channel.position(startOffset)
            } catch (err: Throwable) {
                runCatching { opened.close() }
                throw err
            }
            fis = opened
        }

        override fun read(): Int {
            if (closed.get() || remaining <= 0L) return -1
            val value = fis.read()
            if (value >= 0) remaining--
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || len > b.size - off) throw IndexOutOfBoundsException()
            if (len == 0) return 0
            if (closed.get() || remaining <= 0L) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = fis.read(b, off, toRead)
            if (n > 0) remaining -= n.toLong()
            return n
        }

        override fun skip(n: Long): Long {
            if (closed.get() || n <= 0L || remaining <= 0L) return 0L
            val toSkip = minOf(n, remaining)
            val ch = fis.channel
            ch.position(ch.position() + toSkip)
            remaining -= toSkip
            return toSkip
        }

        override fun available(): Int =
            if (closed.get()) 0 else minOf(remaining, Int.MAX_VALUE.toLong()).toInt()

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                runCatching { fis.close() }
                runCatching { pfd.close() }
            }
        }
    }

    private class PfdInputStream(private val pfd: ParcelFileDescriptor) : InputStream() {
        private val fis = FileInputStream(pfd.fileDescriptor)
        private val closed = AtomicBoolean(false)

        override fun read(): Int = if (closed.get()) -1 else fis.read()

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || len > b.size - off) throw IndexOutOfBoundsException()
            if (len == 0) return 0
            if (closed.get()) return -1
            return fis.read(b, off, len)
        }

        override fun available(): Int = if (closed.get()) 0 else fis.available()

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                runCatching { fis.close() }
                runCatching { pfd.close() }
            }
        }
    }

    private val QUERY_SOURCE_KEYS = arrayOf("src", "source", "path", "uri", "file")
}
