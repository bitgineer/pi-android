package app.pi.bridge

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import androidx.exifinterface.media.ExifInterface
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.inspector.MediaExtractorCompat
import androidx.media3.inspector.MetadataRetriever
import androidx.media3.inspector.frame.FrameExtractor
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Native Android MediaStore + Jetpack Media3 Inspector (`MetadataRetriever`, `MediaExtractorCompat`,
 * `FrameExtractor`) + `ExifInterface` + `ImageDecoder` engine:
 *  - Query device images, videos, audio, and albums with Android 14+ partial-access reporting.
 *  - Inspect full per-track codec/HDR `ColorInfo` metadata via official Media3 `MetadataRetriever`,
 *    and full EXIF + Android 14+ UltraHDR gainmap presence for images.
 *  - Strip or update image EXIF metadata cleanly via official `ExifInterface`.
 *  - Extract GPU-decoded, HDR-to-SDR tone-mapped frames or smart representative thumbnails via
 *    official Media3 `FrameExtractor` (sync or tracked async job), with API 28+ `BitmapParams`
 *    platform fallback and collision-free output naming.
 *  - Import MediaStore items into the workspace or publish outputs back to the system Gallery.
 */
@OptIn(UnstableApi::class)
object MediaLibraryEngine {

    private const val COPY_BUFFER_BYTES = 64 * 1024
    private const val ALL_PER_TYPE_MAX_CAP = 5000
    private const val INSPECTOR_TIMEOUT_SEC = 10L
    private const val FRAME_TIMEOUT_SEC = 15L

    private val framePool = Executors.newFixedThreadPool(3) { runnable ->
        Thread(
            {
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
                runnable.run()
            },
            "pi-media-frames",
        ).apply { isDaemon = true }
    }

    private val SENSITIVE_EXIF_TAGS = listOf(
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_GPS_PROCESSING_METHOD,
        ExifInterface.TAG_GPS_SPEED,
        ExifInterface.TAG_GPS_IMG_DIRECTION,
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_SOFTWARE,
        ExifInterface.TAG_ARTIST,
        ExifInterface.TAG_COPYRIGHT,
        ExifInterface.TAG_USER_COMMENT,
        ExifInterface.TAG_IMAGE_DESCRIPTION,
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_SUBSEC_TIME,
        ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
        ExifInterface.TAG_CAMERA_OWNER_NAME,
        ExifInterface.TAG_BODY_SERIAL_NUMBER,
        ExifInterface.TAG_LENS_MAKE,
        ExifInterface.TAG_LENS_MODEL,
        ExifInterface.TAG_LENS_SERIAL_NUMBER,
        ExifInterface.TAG_MAKER_NOTE,
        ExifInterface.TAG_IMAGE_UNIQUE_ID,
        ExifInterface.TAG_OFFSET_TIME,
        ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
    )

    fun list(
        context: Context,
        type: String,
        query: String?,
        album: String?,
        limit: Int,
        offset: Int,
        sortBy: String = "dateModified",
        sortOrder: String = "desc",
        minDurationMs: Long? = null,
        maxDurationMs: Long? = null,
        minWidth: Int? = null,
        afterSec: Long? = null,
        beforeSec: Long? = null,
    ): JSONObject {
        val kind = type.trim().lowercase().ifEmpty { "all" }
        val skip = offset.coerceAtLeast(0)
        val normSortBy = normalizeListSortBy(sortBy)
        if (minDurationMs != null && maxDurationMs != null && minDurationMs > maxDurationMs) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "时间筛选区间无效：minDurationMs($minDurationMs) > maxDurationMs($maxDurationMs)。"),
            )
        }
        if (afterSec != null && beforeSec != null && afterSec > beforeSec) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "日期筛选区间无效：after($afterSec) > before($beforeSec)。"),
            )
        }
        val ascending = when (sortOrder.trim().lowercase().ifEmpty { "desc" }) {
            "asc", "ascending" -> true
            "desc", "descending" -> false
            else -> throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "不支持的排序方向：$sortOrder（支持 desc / asc）"),
            )
        }
        if (limit <= 0) {
            val (partialAccess, grantedScopes) = readPermissionScopes(context)
            return JSONObject().apply {
                put("type", kind)
                put("count", 0)
                put("offset", skip)
                put("hasMore", false)
                put("sortBy", normSortBy)
                put("sortOrder", if (ascending) "asc" else "desc")
                if (partialAccess) {
                    put("partialAccess", true)
                    put("grantedScopes", grantedScopes)
                }
                put("items", JSONArray())
            }
        }
        val cap = limit.coerceIn(1, 1000)
        val items = ArrayList<JSONObject>()

        val sliced: List<JSONObject>
        val hasMore: Boolean

        when (kind) {
            "image", "images", "photo" -> {
                queryCollection(
                    context = context,
                    collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    mediaType = "image",
                    query = query,
                    album = album,
                    limitRows = cap + 1,
                    offsetRows = skip,
                    sortBy = normSortBy,
                    ascending = ascending,
                    out = items,
                    minDurationMs = minDurationMs,
                    maxDurationMs = maxDurationMs,
                    minWidth = minWidth,
                    afterSec = afterSec,
                    beforeSec = beforeSec,
                )
                hasMore = items.size > cap
                sliced = if (hasMore) items.take(cap) else items
            }
            "video", "videos" -> {
                queryCollection(
                    context = context,
                    collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    mediaType = "video",
                    query = query,
                    album = album,
                    limitRows = cap + 1,
                    offsetRows = skip,
                    sortBy = normSortBy,
                    ascending = ascending,
                    out = items,
                    minDurationMs = minDurationMs,
                    maxDurationMs = maxDurationMs,
                    minWidth = minWidth,
                    afterSec = afterSec,
                    beforeSec = beforeSec,
                )
                hasMore = items.size > cap
                sliced = if (hasMore) items.take(cap) else items
            }
            "audio", "music" -> {
                queryCollection(
                    context = context,
                    collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    mediaType = "audio",
                    query = query,
                    album = album,
                    limitRows = cap + 1,
                    offsetRows = skip,
                    sortBy = normSortBy,
                    ascending = ascending,
                    out = items,
                    minDurationMs = minDurationMs,
                    maxDurationMs = maxDurationMs,
                    minWidth = minWidth,
                    afterSec = afterSec,
                    beforeSec = beforeSec,
                )
                hasMore = items.size > cap
                sliced = if (hasMore) items.take(cap) else items
            }
            "all" -> {
                val perType = (cap + skip + 1).coerceAtMost(ALL_PER_TYPE_MAX_CAP)
                queryCollection(context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "video", query, album, perType, 0, normSortBy, ascending, items, minDurationMs, maxDurationMs, minWidth, afterSec, beforeSec)
                queryCollection(context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image", query, album, perType, 0, normSortBy, ascending, items, minDurationMs, maxDurationMs, minWidth, afterSec, beforeSec)
                queryCollection(context, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, "audio", query, album, perType, 0, normSortBy, ascending, items, minDurationMs, maxDurationMs, minWidth, afterSec, beforeSec)
                sortMediaItemsInPlace(items, normSortBy, ascending)
                sliced = items.drop(skip).take(cap)
                hasMore = items.size > skip + sliced.size
            }
            else -> throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "不支持的媒体类型：$type（支持 all / video / image / audio）"),
            )
        }

        val (partialAccess, grantedScopes) = readPermissionScopes(context)
        return JSONObject().apply {
            put("type", kind)
            put("count", sliced.size)
            put("offset", skip)
            put("hasMore", hasMore)
            put("sortBy", normSortBy)
            put("sortOrder", if (ascending) "asc" else "desc")
            if (partialAccess) {
                put("partialAccess", true)
                put("grantedScopes", grantedScopes)
            }
            put("items", JSONArray(sliced))
        }
    }

    internal fun normalizeListSortBy(raw: String): String = when (raw.trim().lowercase()) {
        "", "datemodified", "date_modified", "modified", "date" -> "dateModified"
        "dateadded", "date_added", "added" -> "dateAdded"
        "datetaken", "date_taken", "taken" -> "dateTaken"
        "name", "displayname", "display_name", "title" -> "name"
        "size", "sizebytes", "size_bytes" -> "size"
        "duration", "durationms", "duration_ms" -> "duration"
        else -> throw DeviceActionException(
            DeviceDenial(
                DeviceDenial.BAD_REQUEST,
                "不支持的 sortBy：$raw（支持 dateModified / dateAdded / dateTaken / name / size / duration）",
            ),
        )
    }

    internal fun sortMediaItemsInPlace(items: MutableList<JSONObject>, sortBy: String, ascending: Boolean) {
        val comparator: Comparator<JSONObject> = when (sortBy) {
            "name" -> Comparator { a, b ->
                a.optString("displayName").lowercase().compareTo(b.optString("displayName").lowercase())
            }
            "size" -> Comparator.comparingLong { it.optLong("sizeBytes", 0L) }
            "duration" -> Comparator.comparingLong { it.optLong("durationMs", 0L) }
            "dateAdded" -> Comparator.comparingLong { it.optLong("dateAddedSec", it.optLong("dateModifiedSec", 0L)) }
            "dateTaken" -> Comparator.comparingLong { it.optLong("dateTakenMs", it.optLong("dateModifiedSec", 0L) * 1000L) }
            else -> Comparator.comparingLong { it.optLong("dateModifiedSec", 0L) }
        }
        items.sortWith(if (ascending) comparator else comparator.reversed())
    }

    /** Lists MediaStore buckets / albums with item count, latest modified timestamp, and cover URI. */
    fun listAlbums(context: Context, type: String = "all"): JSONObject {
        val kind = type.trim().lowercase().ifEmpty { "all" }
        data class BucketAcc(
            val name: String,
            var imageCount: Int = 0,
            var videoCount: Int = 0,
            var audioCount: Int = 0,
            var latestModifiedSec: Long = 0L,
            var coverUri: String = "",
        )
        val map = LinkedHashMap<String, BucketAcc>()

        fun scan(collection: Uri, mediaType: String) {
            val bucketCol = when {
                mediaType == "audio" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> MediaStore.MediaColumns.BUCKET_DISPLAY_NAME
                mediaType == "audio" -> MediaStore.Audio.Media.ALBUM
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> MediaStore.MediaColumns.BUCKET_DISPLAY_NAME
                mediaType == "video" -> MediaStore.Video.Media.BUCKET_DISPLAY_NAME
                else -> MediaStore.Images.Media.BUCKET_DISPLAY_NAME
            }
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                bucketCol,
                MediaStore.MediaColumns.DATE_MODIFIED,
            )
            val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            context.contentResolver.query(collection, projection, null, null, sortOrder)?.use { c ->
                val idIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val bucketIdx = c.getColumnIndex(bucketCol)
                val modIdx = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                while (c.moveToNext()) {
                    val name = if (bucketIdx >= 0 && !c.isNull(bucketIdx)) {
                        c.getString(bucketIdx)?.takeIf { it.isNotBlank() } ?: "Root"
                    } else {
                        "Root"
                    }
                    val mod = if (modIdx >= 0 && !c.isNull(modIdx)) c.getLong(modIdx) else 0L
                    val uri = ContentUris.withAppendedId(collection, c.getLong(idIdx)).toString()
                    val acc = map.getOrPut(name) { BucketAcc(name = name) }
                    when (mediaType) {
                        "video" -> acc.videoCount++
                        "audio" -> acc.audioCount++
                        else -> acc.imageCount++
                    }
                    if (mod > acc.latestModifiedSec || acc.coverUri.isEmpty()) {
                        acc.latestModifiedSec = maxOf(acc.latestModifiedSec, mod)
                        acc.coverUri = uri
                    }
                }
            }
        }

        when (kind) {
            "all" -> {
                scan(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image")
                scan(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "video")
                scan(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, "audio")
            }
            "image", "images", "photo" -> scan(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image")
            "video", "videos" -> scan(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "video")
            "audio", "music" -> scan(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, "audio")
            else -> throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "不支持的相册媒体类型：$type（支持 all / video / image / audio）"),
            )
        }

        val albums = JSONArray()
        map.values.sortedByDescending { it.latestModifiedSec }.forEach { acc ->
            albums.put(
                JSONObject()
                    .put("name", acc.name)
                    .put("count", acc.imageCount + acc.videoCount + acc.audioCount)
                    .put("imageCount", acc.imageCount)
                    .put("videoCount", acc.videoCount)
                    .apply { if (acc.audioCount > 0) put("audioCount", acc.audioCount) }
                    .put("latestModifiedSec", acc.latestModifiedSec)
                    .put("coverUri", acc.coverUri),
            )
        }
        val (partialAccess, grantedScopes) = readPermissionScopes(context)
        return JSONObject().apply {
            put("type", kind)
            put("count", albums.length())
            if (partialAccess) {
                put("partialAccess", true)
                put("grantedScopes", grantedScopes)
            }
            put("albums", albums)
        }
    }

    private fun readPermissionScopes(context: Context): Pair<Boolean, JSONArray> {
        fun granted(perm: String): Boolean =
            ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED

        val scopes = JSONArray()
        var partial = false
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                val img = granted(Manifest.permission.READ_MEDIA_IMAGES)
                val vid = granted(Manifest.permission.READ_MEDIA_VIDEO)
                val aud = granted(Manifest.permission.READ_MEDIA_AUDIO)
                val selected = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                    granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                if (img) scopes.put("images")
                if (vid) scopes.put("videos")
                if (aud) scopes.put("audio")
                if (selected) scopes.put("visual_user_selected")
                partial = selected && (!img || !vid)
            }
            else -> {
                if (granted(Manifest.permission.READ_EXTERNAL_STORAGE)) {
                    scopes.put("storage")
                }
            }
        }
        return partial to scopes
    }

    private fun queryCollection(
        context: Context,
        collection: Uri,
        mediaType: String,
        query: String?,
        album: String?,
        limitRows: Int,
        offsetRows: Int,
        sortBy: String,
        ascending: Boolean,
        out: MutableList<JSONObject>,
        minDurationMs: Long? = null,
        maxDurationMs: Long? = null,
        minWidth: Int? = null,
        afterSec: Long? = null,
        beforeSec: Long? = null,
    ) {
        val bucketColumn: String? = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> MediaStore.MediaColumns.BUCKET_DISPLAY_NAME
            mediaType == "image" -> MediaStore.Images.Media.BUCKET_DISPLAY_NAME
            mediaType == "video" -> MediaStore.Video.Media.BUCKET_DISPLAY_NAME
            mediaType == "audio" -> MediaStore.Audio.Media.ALBUM
            else -> null
        }

        val dateTakenCol: String? = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> MediaStore.MediaColumns.DATE_TAKEN
            mediaType == "image" -> MediaStore.Images.Media.DATE_TAKEN
            mediaType == "video" -> MediaStore.Video.Media.DATE_TAKEN
            else -> null
        }

        val projection = mutableListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.DATE_ADDED,
        )
        if (dateTakenCol != null) {
            projection.add(dateTakenCol)
        }
        if (mediaType == "image" || mediaType == "video") {
            projection.add(MediaStore.MediaColumns.WIDTH)
            projection.add(MediaStore.MediaColumns.HEIGHT)
        }
        if (mediaType == "video" || mediaType == "audio") {
            projection.add(MediaStore.MediaColumns.DURATION)
        }
        if (bucketColumn != null) {
            projection.add(bucketColumn)
        }

        val selections = ArrayList<String>()
        val args = ArrayList<String>()
        val q = query?.trim().orEmpty()
        if (q.isNotEmpty()) {
            selections.add("${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? ESCAPE '\\'")
            args.add("%${escapeLike(q)}%")
        }
        val alb = album?.trim().orEmpty()
        if (alb.isNotEmpty()) {
            if (bucketColumn == null) return
            selections.add("$bucketColumn LIKE ? ESCAPE '\\'")
            args.add("%${escapeLike(alb)}%")
        }

        if (minDurationMs != null && minDurationMs > 0L) {
            if (mediaType != "video" && mediaType != "audio") return
            selections.add("${MediaStore.MediaColumns.DURATION} >= ?")
            args.add(minDurationMs.toString())
        }
        if (maxDurationMs != null && maxDurationMs > 0L) {
            if (mediaType != "video" && mediaType != "audio") return
            selections.add("${MediaStore.MediaColumns.DURATION} <= ?")
            args.add(maxDurationMs.toString())
        }
        if (minWidth != null && minWidth > 0) {
            if (mediaType != "video" && mediaType != "image") return
            selections.add("${MediaStore.MediaColumns.WIDTH} >= ?")
            args.add(minWidth.toString())
        }
        if (afterSec != null && afterSec > 0L) {
            selections.add("${MediaStore.MediaColumns.DATE_MODIFIED} >= ?")
            args.add(afterSec.toString())
        }
        if (beforeSec != null && beforeSec > 0L) {
            selections.add("${MediaStore.MediaColumns.DATE_MODIFIED} <= ?")
            args.add(beforeSec.toString())
        }
        val selection = if (selections.isEmpty()) null else selections.joinToString(" AND ")
        val selectionArgs = if (args.isEmpty()) null else args.toTypedArray()

        val sqlSortCol = when (sortBy) {
            "name" -> MediaStore.MediaColumns.DISPLAY_NAME
            "size" -> MediaStore.MediaColumns.SIZE
            "dateAdded" -> MediaStore.MediaColumns.DATE_ADDED
            "dateTaken" -> dateTakenCol ?: MediaStore.MediaColumns.DATE_MODIFIED
            "duration" -> if (mediaType == "video" || mediaType == "audio") MediaStore.MediaColumns.DURATION else MediaStore.MediaColumns.DATE_MODIFIED
            else -> MediaStore.MediaColumns.DATE_MODIFIED
        }

        val useBundlePaging = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val cursor = if (useBundlePaging) {
            val queryArgs = Bundle().apply {
                if (selection != null) putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                if (selectionArgs != null) putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
                putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(sqlSortCol))
                putInt(
                    ContentResolver.QUERY_ARG_SORT_DIRECTION,
                    if (ascending) ContentResolver.QUERY_SORT_DIRECTION_ASCENDING else ContentResolver.QUERY_SORT_DIRECTION_DESCENDING,
                )
                putInt(ContentResolver.QUERY_ARG_LIMIT, limitRows)
                if (offsetRows > 0) putInt(ContentResolver.QUERY_ARG_OFFSET, offsetRows)
            }
            context.contentResolver.query(collection, projection.toTypedArray(), queryArgs, null)
        } else {
            val dirSql = if (ascending) "ASC" else "DESC"
            val sortOrder = "$sqlSortCol $dirSql"
            context.contentResolver.query(collection, projection.toTypedArray(), selection, selectionArgs, sortOrder)
        }

        cursor?.use { c ->
            val idIdx = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameIdx = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeIdx = c.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
            val sizeIdx = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
            val modIdx = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
            val addedIdx = c.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
            val takenIdx = if (dateTakenCol != null) c.getColumnIndex(dateTakenCol) else -1
            val wIdx = c.getColumnIndex(MediaStore.MediaColumns.WIDTH)
            val hIdx = c.getColumnIndex(MediaStore.MediaColumns.HEIGHT)
            val durIdx = c.getColumnIndex(MediaStore.MediaColumns.DURATION)
            val bucketIdx = if (bucketColumn != null) c.getColumnIndex(bucketColumn) else -1

            if (!useBundlePaging && offsetRows > 0) {
                if (!c.moveToPosition(offsetRows - 1)) return
            }

            var count = 0
            while (c.moveToNext() && count < limitRows) {
                val id = c.getLong(idIdx)
                val uri = ContentUris.withAppendedId(collection, id)
                val obj = JSONObject().apply {
                    put("id", id)
                    put("mediaType", mediaType)
                    put("uri", uri.toString())
                    if (nameIdx >= 0) put("displayName", c.getString(nameIdx) ?: "")
                    if (mimeIdx >= 0) put("mimeType", c.getString(mimeIdx) ?: "")
                    if (sizeIdx >= 0) put("sizeBytes", c.getLong(sizeIdx))
                    if (modIdx >= 0) put("dateModifiedSec", c.getLong(modIdx))
                    if (addedIdx >= 0 && !c.isNull(addedIdx)) put("dateAddedSec", c.getLong(addedIdx))
                    if (takenIdx >= 0 && !c.isNull(takenIdx)) {
                        val taken = c.getLong(takenIdx)
                        if (taken > 0L) put("dateTakenMs", taken)
                    }
                    if (wIdx >= 0 && !c.isNull(wIdx)) put("width", c.getInt(wIdx))
                    if (hIdx >= 0 && !c.isNull(hIdx)) put("height", c.getInt(hIdx))
                    if (durIdx >= 0 && !c.isNull(durIdx)) put("durationMs", c.getLong(durIdx))
                    if (bucketIdx >= 0 && !c.isNull(bucketIdx)) put("album", c.getString(bucketIdx))
                }
                out.add(obj)
                count++
            }
        }
    }

    fun inspect(context: Context, source: String, projectPath: String? = null): JSONObject {
        return inspectCore(context, source)
    }

    /**
     * Inspects multiple media sources (`sources[]`) in parallel (bounded 4-way concurrency),
     * preserving input order and optionally caching every asset into a `.pi-doc.json` manifest.
     */
    fun inspectBatch(
        context: Context,
        sources: List<String>,
        projectPath: String? = null,
        compact: Boolean = false,
    ): JSONObject {
        val cleaned = sources.map { it.trim() }.filter { it.isNotEmpty() }.take(500)
        if (cleaned.isEmpty()) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "inspect(sources) 至少需要 1 个有效路径或 URI。", stage = "validation"),
            )
        }
        val appContext = context.applicationContext
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        val permits = Semaphore(4)
        val futures = ArrayList<Future<Pair<JSONObject?, String?>>>(cleaned.size)
        for (src in cleaned) {
            futures.add(
                framePool.submit(
                    Callable {
                        permits.acquire()
                        try {
                            MediaPathResolver.withRequestCwd(appContext, capturedCwd) {
                                inspectCore(appContext, src) to null
                            }
                        } catch (err: Throwable) {
                            val msg = (err as? DeviceActionException)?.denial?.reason
                                ?: err.message
                                ?: err::class.java.simpleName
                            null to msg
                        } finally {
                            permits.release()
                        }
                    },
                ),
            )
        }

        val items = JSONArray()
        val warnings = ArrayList<String>()
        val batchAssets = LinkedHashMap<String, JSONObject>()
        var succeeded = 0
        var failed = 0
        var savedProjectGuestPath: String? = null

        for (i in cleaned.indices) {
            val src = cleaned[i]
            val (okObj, errMsg) = try {
                futures[i].get(INSPECTOR_TIMEOUT_SEC * 2L, TimeUnit.SECONDS)
            } catch (err: Throwable) {
                null to (err.message ?: err::class.java.simpleName)
            }
            if (okObj != null) {
                items.put(if (compact) toCompactProbeRow(okObj) else okObj)
                succeeded++
                if (!projectPath.isNullOrBlank()) {
                    batchAssets[src] = okObj
                }
            } else {
                failed++
                val reason = errMsg ?: "未知错误"
                items.put(JSONObject().put("source", src).put("error", reason))
                warnings.add("[$src] 检查失败：$reason")
            }
        }

        if (succeeded == 0 && failed > 0) {
            throw DeviceActionException(
                DeviceDenial(
                    DeviceDenial.ERROR,
                    "批量检查全部失败：${warnings.firstOrNull() ?: "未知错误"}",
                    stage = "inspect",
                ),
            )
        }
        return JSONObject().apply {
            put("mode", "batch")
            put("count", items.length())
            put("succeeded", succeeded)
            put("failed", failed)
            put("items", items)
            if (savedProjectGuestPath != null) put("projectSaved", savedProjectGuestPath)
            if (warnings.isNotEmpty()) put("warnings", JSONArray(warnings))
        }
    }

    private fun inspectCore(context: Context, source: String): JSONObject {
        val uri = MediaPathResolver.resolveInputUri(context, source)
        val mime = resolveMime(context, uri, source)

        if (mime.startsWith("image/")) {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            openStream(context, uri).use { BitmapFactory.decodeStream(it, null, opts) }
            if (opts.outWidth <= 0 || opts.outHeight <= 0) {
                throw DeviceActionException(
                    DeviceDenial(DeviceDenial.ERROR, "无法解码图片尺寸或图片已损坏：$source"),
                )
            }
            val (rotation, exifObj) = readImageExif(context, uri)
            val hasGainmap = detectUltraHdrGainmap(context, uri)
            val sizeBytes = resolveSize(context, uri)
            return JSONObject().apply {
                put("source", source)
                put("uri", uri.toString())
                put("kind", "image")
                put("mimeType", opts.outMimeType ?: mime)
                put("width", opts.outWidth)
                put("height", opts.outHeight)
                put("rotation", rotation)
                put("hasGainmap", hasGainmap)
                if (exifObj.length() > 0) put("exif", exifObj)
                if (sizeBytes >= 0) put("sizeBytes", sizeBytes)
            }
        }

        // Primary backend: official Media3 Inspector (MetadataRetriever + MediaExtractorCompat)
        val media3Result = runCatching { inspectWithMedia3(context, uri, source, mime) }.getOrNull()
        if (media3Result != null) {
            return media3Result
        }

        // Fallback: platform MediaMetadataRetriever + MediaExtractor
        return inspectWithPlatform(context, uri, source, mime)
    }

    private fun inspectWithMedia3(
        context: Context,
        uri: Uri,
        source: String,
        fallbackMime: String,
    ): JSONObject {
        val mediaItem = MediaItem.fromUri(uri)
        val trackGroups = MetadataRetriever.Builder(context.applicationContext, mediaItem).build().use { mr ->
            val tgFuture = mr.retrieveTrackGroups()
            val tg = try {
                tgFuture.get(INSPECTOR_TIMEOUT_SEC, TimeUnit.SECONDS)
            } catch (e: Throwable) {
                tgFuture.cancel(true)
                throw e
            }
            val durFuture = mr.retrieveDurationUs()
            val durUs = try {
                durFuture.get(INSPECTOR_TIMEOUT_SEC, TimeUnit.SECONDS)
            } catch (_: Throwable) {
                durFuture.cancel(true)
                C.TIME_UNSET
            }
            tg to durUs
        }
        val groups = trackGroups.first
        val rawDurUs = trackGroups.second

        var hasVideo = false
        var hasAudio = false
        var width: Int? = null
        var height: Int? = null
        var rotation = 0
        var videoFps: Double? = null
        var isHdr = false
        var primaryColorInfo: JSONObject? = null
        var videoSar = 1.0f
        var videoBitDepth = 8
        var primaryVideoCodec: String? = null
        var primaryAudioChannels: Int? = null
        var primaryAudioSampleRate: Int? = null
        var totalBitrate = 0L
        var containerMime: String? = null
        val tracks = JSONArray()
        var trackIndex = 0

        for (g in 0 until groups.length) {
            val group = groups.get(g)
            for (t in 0 until group.length) {
                val fmt = group.getFormat(t)
                val sampleMime = fmt.sampleMimeType.orEmpty()
                val lowerMime = sampleMime.lowercase()
                if (containerMime == null && !fmt.containerMimeType.isNullOrBlank()) {
                    containerMime = fmt.containerMimeType
                }
                val trackType = when (group.type) {
                    C.TRACK_TYPE_VIDEO -> "video"
                    C.TRACK_TYPE_AUDIO -> "audio"
                    C.TRACK_TYPE_TEXT -> "subtitle"
                    C.TRACK_TYPE_IMAGE -> "image"
                    else -> when {
                        lowerMime.startsWith("video/") -> "video"
                        lowerMime.startsWith("audio/") -> "audio"
                        lowerMime.startsWith("text/") -> "subtitle"
                        else -> "other"
                    }
                }
                if (trackType == "video") {
                    hasVideo = true
                    if (width == null && fmt.width > 0) width = fmt.width
                    if (height == null && fmt.height > 0) height = fmt.height
                    if (rotation == 0 && fmt.rotationDegrees != 0) rotation = fmt.rotationDegrees
                    if (videoFps == null && fmt.frameRate > 0f) videoFps = fmt.frameRate.toDouble()
                    if (primaryVideoCodec == null && lowerMime.isNotEmpty()) primaryVideoCodec = codecNameFromMime(lowerMime)
                    if (fmt.pixelWidthHeightRatio > 0f && fmt.pixelWidthHeightRatio != 1.0f) videoSar = fmt.pixelWidthHeightRatio
                    fmt.colorInfo?.let { ci ->
                        if (ci.lumaBitdepth > 0) videoBitDepth = ci.lumaBitdepth
                    }
                    if (ColorInfo.isTransferHdr(fmt.colorInfo)) isHdr = true
                    val fmtColorInfo = fmt.colorInfo
                    if (primaryColorInfo == null && fmtColorInfo != null) {
                        primaryColorInfo = colorInfoToJson(fmtColorInfo)
                    }
                } else if (trackType == "audio") {
                    hasAudio = true
                    if (primaryAudioChannels == null && fmt.channelCount > 0) primaryAudioChannels = fmt.channelCount
                    if (primaryAudioSampleRate == null && fmt.sampleRate > 0) primaryAudioSampleRate = fmt.sampleRate
                }
                if (fmt.bitrate > 0) totalBitrate += fmt.bitrate.toLong()

                tracks.put(
                    JSONObject().apply {
                        put("index", trackIndex++)
                        put("type", trackType)
                        put("mime", sampleMime)
                        put("codec", codecNameFromMime(lowerMime))
                        if (!fmt.codecs.isNullOrBlank()) put("codecs", fmt.codecs)
                        if (fmt.bitrate > 0) put("bitrate", fmt.bitrate)
                        if (fmt.width > 0) put("width", fmt.width)
                        if (fmt.height > 0) put("height", fmt.height)
                        if (fmt.rotationDegrees != 0) put("rotation", fmt.rotationDegrees)
                        if (fmt.frameRate > 0f) put("frameRate", Math.round(fmt.frameRate.toDouble() * 100.0) / 100.0)
                        if (fmt.sampleRate > 0) put("sampleRate", fmt.sampleRate)
                        if (fmt.channelCount > 0) put("channelCount", fmt.channelCount)
                        if (!fmt.language.isNullOrBlank()) put("language", fmt.language)
                        if (!fmt.label.isNullOrBlank()) put("label", fmt.label)
                        fmt.colorInfo?.let { ci -> put("colorInfo", colorInfoToJson(ci)) }
                    },
                )
            }
        }

        // Supplement container duration / bitrate via MediaMetadataRetriever when MetadataRetriever reports TIME_UNSET.
        var durationMs = if (rawDurUs != C.TIME_UNSET && rawDurUs >= 0L) rawDurUs / 1000L else -1L
        var frameCount: Long? = null
        if (durationMs < 0L || totalBitrate <= 0L || (hasVideo && videoFps == null)) {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(context, uri)
                if (durationMs < 0L) {
                    durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                }
                if (totalBitrate <= 0L) {
                    totalBitrate = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    frameCount = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toLongOrNull()
                }
                if (videoFps == null && frameCount != null && durationMs > 0L) {
                    videoFps = (frameCount * 1000.0) / durationMs.toDouble()
                }
            } catch (_: Exception) {
                // Best-effort supplement.
            } finally {
                runCatching { mmr.release() }
            }
        }

        val sizeBytes = resolveSize(context, uri)
        val cfrFlag = if (hasVideo) probeIsCfrFast(context.applicationContext, uri) else null
        return JSONObject().apply {
            put("source", source)
            if (hasVideo) {
                primaryVideoCodec?.let { put("vcodec", it) }
                put("bitDepth", videoBitDepth)
                put("sar", if (kotlin.math.abs(videoSar - 1.0f) < 0.005f) "1:1" else String.format(java.util.Locale.US, "%.4f", videoSar))
                if (cfrFlag != null) put("cfr", cfrFlag)
            }
            if (hasAudio) {
                primaryAudioChannels?.let { put("achannels", it) }
                primaryAudioSampleRate?.let { put("asr", it) }
            }
            put("uri", uri.toString())
            put("inspector", "media3")
            put("kind", if (hasVideo) "video" else "audio")
            put("mimeType", containerMime ?: fallbackMime)
            put("durationMs", durationMs.coerceAtLeast(0L))
            put("hasVideo", hasVideo)
            put("hasAudio", hasAudio)
            if (width != null) put("width", width)
            if (height != null) put("height", height)
            put("rotation", rotation)
            if (totalBitrate > 0L) put("bitrate", totalBitrate)
            if (frameCount != null) put("frameCount", frameCount)
            if (videoFps != null) put("fps", Math.round(videoFps * 100.0) / 100.0)
            put("isHdr", isHdr)
            if (primaryColorInfo != null) put("colorInfo", primaryColorInfo)
            put("tracks", tracks)
            if (sizeBytes >= 0) put("sizeBytes", sizeBytes)
        }
    }

    private fun colorInfoToJson(ci: ColorInfo): JSONObject = JSONObject().apply {
        put("colorSpace", colorSpaceName(ci.colorSpace))
        put("colorTransfer", colorTransferName(ci.colorTransfer))
        put("colorRange", colorRangeName(ci.colorRange))
        if (ci.lumaBitdepth != Format.NO_VALUE) put("lumaBitdepth", ci.lumaBitdepth)
        if (ci.chromaBitdepth != Format.NO_VALUE) put("chromaBitdepth", ci.chromaBitdepth)
        put("isHdr", ColorInfo.isTransferHdr(ci))
    }

    private fun colorSpaceName(code: Int): String = when (code) {
        C.COLOR_SPACE_BT601 -> "bt601"
        C.COLOR_SPACE_BT709 -> "bt709"
        C.COLOR_SPACE_BT2020 -> "bt2020"
        else -> "unspecified"
    }

    private fun colorTransferName(code: Int): String = when (code) {
        C.COLOR_TRANSFER_LINEAR -> "linear"
        C.COLOR_TRANSFER_SDR -> "sdr"
        C.COLOR_TRANSFER_SRGB -> "srgb"
        C.COLOR_TRANSFER_GAMMA_2_2 -> "gamma22"
        C.COLOR_TRANSFER_ST2084 -> "pq_st2084"
        C.COLOR_TRANSFER_HLG -> "hlg"
        else -> "unspecified"
    }

    private fun colorRangeName(code: Int): String = when (code) {
        C.COLOR_RANGE_LIMITED -> "limited"
        C.COLOR_RANGE_FULL -> "full"
        else -> "unspecified"
    }

    private fun toCompactProbeRow(full: JSONObject): JSONObject = JSONObject().apply {
        put("source", full.optString("source"))
        put("kind", full.optString("kind"))
        if (full.has("durationMs")) put("dur", full.optLong("durationMs"))
        if (full.has("width")) put("w", full.optInt("width"))
        if (full.has("height")) put("h", full.optInt("height"))
        if (full.has("rotation")) put("rotation", full.optInt("rotation"))
        when {
            full.has("fps") -> put("fps", full.optDouble("fps"))
            full.has("frameRate") -> put("fps", full.optDouble("frameRate"))
        }
        if (full.has("cfr")) put("cfr", full.optBoolean("cfr"))
        if (full.has("vcodec")) put("vcodec", full.optString("vcodec"))
        if (full.has("bitDepth")) put("bitDepth", full.optInt("bitDepth"))
        if (full.has("isHdr")) put("hdr", full.optBoolean("isHdr"))
        if (full.has("sar")) put("sar", full.optString("sar"))
        put("hasAudio", full.optBoolean("hasAudio", false))
        if (full.has("achannels")) put("achannels", full.optInt("achannels"))
        if (full.has("asr")) put("asr", full.optInt("asr"))
    }

    private fun probeIsCfrFast(appContext: Context, uri: Uri): Boolean? {
        val extractor = MediaExtractorCompat(appContext)
        return try {
            extractor.setDataSource(uri, 0L)
            var videoIdx = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
                    videoIdx = i
                    break
                }
            }
            if (videoIdx < 0) return null
            extractor.selectTrack(videoIdx)
            val times = ArrayList<Long>(36)
            while (times.size < 36) {
                val t = extractor.sampleTime
                if (t < 0L) break
                times.add(t)
                if (!extractor.advance()) break
            }
            if (times.size < 6) return true
            times.sort()
            val deltas = ArrayList<Long>(times.size - 1)
            for (i in 1 until times.size) {
                val d = times[i] - times[i - 1]
                if (d > 0L) deltas.add(d)
            }
            if (deltas.size < 4) return true
            deltas.sort()
            val median = deltas[deltas.size / 2].toDouble().coerceAtLeast(1.0)
            var irregular = 0
            for (d in deltas) {
                if (kotlin.math.abs(d.toDouble() - median) / median > 0.12) irregular++
            }
            irregular <= (deltas.size / 10)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun inspectWithPlatform(
        context: Context,
        uri: Uri,
        source: String,
        mime: String,
    ): JSONObject {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val bitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()
            val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            val frameCount = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toLongOrNull()
            } else {
                null
            }
            val colorTransfer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER)?.toIntOrNull()
            } else {
                null
            }
            val isHdr = colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084 ||
                colorTransfer == MediaFormat.COLOR_TRANSFER_HLG
            val estimatedFps = if (frameCount != null && durationMs > 0L) {
                (frameCount * 1000.0) / durationMs.toDouble()
            } else {
                null
            }
            val tracks = extractTracksMetadataCompat(context, uri)
            val sizeBytes = resolveSize(context, uri)

            JSONObject().apply {
                put("source", source)
                put("uri", uri.toString())
                put("inspector", "platform")
                put("kind", if (hasVideo) "video" else "audio")
                put("mimeType", retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE) ?: mime)
                put("durationMs", durationMs)
                put("hasVideo", hasVideo)
                put("hasAudio", hasAudio)
                if (width != null) put("width", width)
                if (height != null) put("height", height)
                put("rotation", rotation)
                if (bitrate != null) put("bitrate", bitrate)
                if (frameCount != null) put("frameCount", frameCount)
                if (estimatedFps != null) put("fps", Math.round(estimatedFps * 100.0) / 100.0)
                put("isHdr", isHdr)
                put("tracks", tracks)
                if (sizeBytes >= 0) put("sizeBytes", sizeBytes)
            }
        } catch (error: Exception) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.ERROR, "无法解析媒体元数据：${error.message}"),
            )
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * Strips privacy EXIF metadata or updates standard EXIF fields via official [ExifInterface].
     * Always writes to a new file (or resolved `outputPath`) so original gallery items stay intact.
     */
    fun editExif(
        context: Context,
        source: String,
        stripAll: Boolean,
        tags: JSONObject?,
        outputPath: String?,
        inPlace: Boolean = false,
    ): JSONObject {
        val uri = MediaPathResolver.resolveInputUri(context, source)
        val fallbackName = queryDisplayName(context, uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "exif_${System.currentTimeMillis()}.jpg"
        val srcFile = if (uri.scheme == "file") File(requireNotNull(uri.path)) else null
        val isReadOnly = !stripAll && (tags == null || tags.length() == 0)
        if (isReadOnly && outputPath.isNullOrBlank()) {
            val guestSrc = srcFile?.let { MediaPathResolver.toGuestPath(context, it) } ?: source
            val (rotation, exifObj) = readImageExif(context, uri)
            return JSONObject().apply {
                put("path", guestSrc)
                if (srcFile != null) put("hostPath", srcFile.absolutePath)
                put("readOnly", true)
                put("modified", false)
                put("rotation", rotation)
                put("strippedCount", 0)
                put("updatedTags", JSONArray())
                put("exif", exifObj)
            }
        }
        val outFile = if (inPlace && outputPath.isNullOrBlank() && srcFile != null && srcFile.canWrite()) {
            srcFile
        } else {
            MediaPathResolver.resolveOutputFile(context, outputPath, "exif_${AppFileExport.sanitizeName(fallbackName)}")
        }
        val copiedToNewFile = srcFile == null || srcFile.canonicalFile != outFile.canonicalFile
        try {
            if (copiedToNewFile) {
                openStream(context, uri).use { input ->
                    FileOutputStream(outFile).use { output ->
                        input.copyTo(output, COPY_BUFFER_BYTES)
                    }
                }
            }

            val exif = ExifInterface(outFile.absolutePath)
            val existingXmp = if (stripAll) {
                LinkedHashMap()
            } else {
                LinkedHashMap(app.pi.bridge.media.MediaExifUtf8.readXmpTags(outFile))
            }
            var strippedCount = 0
            if (stripAll) {
                for (tag in SENSITIVE_EXIF_TAGS) {
                    if (exif.getAttribute(tag) != null) {
                        exif.setAttribute(tag, null)
                        strippedCount++
                    }
                }
                val oldXmp = app.pi.bridge.media.MediaExifUtf8.readXmpTags(outFile)
                if (oldXmp.isNotEmpty()) {
                    strippedCount += oldXmp.size
                }
            }

            val updatedTags = JSONArray()
            val warnings = ArrayList<String>()
            var xmpDirty = stripAll
            if (tags != null) {
                val allowedWriteMap = mapOf(
                    "artist" to ExifInterface.TAG_ARTIST,
                    "copyright" to ExifInterface.TAG_COPYRIGHT,
                    "userComment" to ExifInterface.TAG_USER_COMMENT,
                    "description" to ExifInterface.TAG_IMAGE_DESCRIPTION,
                    "software" to ExifInterface.TAG_SOFTWARE,
                    "dateTime" to ExifInterface.TAG_DATETIME,
                    "make" to ExifInterface.TAG_MAKE,
                    "model" to ExifInterface.TAG_MODEL,
                    "orientation" to ExifInterface.TAG_ORIENTATION,
                )
                val lowerToCanonical = LinkedHashMap<String, String>().apply {
                    allowedWriteMap.keys.forEach { put(it.lowercase(), it) }
                    put("comment", "userComment")
                    put("notes", "userComment")
                    put("note", "userComment")
                    put("备注", "userComment")
                    put("title", "description")
                    put("imagedescription", "description")
                    put("description", "description")
                    put("标题", "description")
                    put("描述", "description")
                    put("author", "artist")
                    put("creator", "artist")
                    put("作者", "artist")
                    put("版权", "copyright")
                    put("软件", "software")
                    put("相机", "model")
                }
                val keys = tags.keys()
                while (keys.hasNext()) {
                    val rawKey = keys.next()
                    val key = lowerToCanonical[rawKey.trim().lowercase()]
                    val exifTag = key?.let { allowedWriteMap[it] }
                    if (key == null || exifTag == null) {
                        warnings.add("不支持写入的 EXIF 字段：$rawKey（支持 ${allowedWriteMap.keys.joinToString("/")}）")
                        continue
                    }
                    val rawValue = if (tags.isNull(rawKey)) null else tags.optString(rawKey)
                    if (rawValue == null) {
                        exif.setAttribute(exifTag, null)
                        if (key in app.pi.bridge.media.MediaExifUtf8.SUPPORTED_TEXT_KEYS) {
                            existingXmp.remove(key)
                            xmpDirty = true
                        }
                        updatedTags.put(key)
                        continue
                    }
                    if (key == "dateTime") {
                        val normalized = app.pi.bridge.media.MediaExifUtf8.normalizeExifDateTime(rawValue)
                        if (normalized == null) {
                            throw DeviceActionException(
                                DeviceDenial(
                                    DeviceDenial.BAD_REQUEST,
                                    "dateTime 格式无效：$rawValue（请使用 YYYY:MM:DD HH:MM:SS 或 YYYY-MM-DD HH:MM:SS）",
                                ),
                            )
                        }
                        exif.setAttribute(exifTag, normalized)
                        updatedTags.put(key)
                    } else if (key in app.pi.bridge.media.MediaExifUtf8.SUPPORTED_TEXT_KEYS && !app.pi.bridge.media.MediaExifUtf8.isPureAscii(rawValue)) {
                        // ExifInterface encodes strings as US-ASCII and mangles UTF-8 into "??".
                        // Clear any corrupt ASCII stub in EXIF IFD and store lossless UTF-8 in standard XMP!
                        exif.setAttribute(exifTag, null)
                        existingXmp[key] = rawValue
                        xmpDirty = true
                        updatedTags.put(key)
                    } else {
                        exif.setAttribute(exifTag, rawValue)
                        if (key in app.pi.bridge.media.MediaExifUtf8.SUPPORTED_TEXT_KEYS && existingXmp.remove(key) != null) {
                            xmpDirty = true
                        }
                        updatedTags.put(key)
                    }
                }
            }
            exif.saveAttributes()
            if (stripAll) {
                if (app.pi.bridge.media.MediaExifUtf8.stripJpegComments(outFile)) {
                    strippedCount++
                }
            }
            if (xmpDirty) {
                val xmpOk = app.pi.bridge.media.MediaExifUtf8.writeXmpTags(outFile, existingXmp)
                if (!xmpOk && existingXmp.isNotEmpty()) {
                    warnings.add("当前图片容器不支持嵌入 XMP UTF-8 元数据（仅 JPEG/PNG/WebP 支持中文/Unicode EXIF 无损写入）。")
                }
            }

            val (_, afterExif) = readImageExif(context, Uri.fromFile(outFile))
            return JSONObject().apply {
                put("path", MediaPathResolver.toGuestPath(context, outFile))
                put("hostPath", outFile.absolutePath)
                if (srcFile != null) put("sourcePath", MediaPathResolver.toGuestPath(context, srcFile))
                put("inPlace", !copiedToNewFile)
                put("modified", true)
                put("bytes", outFile.length())
                put("strippedCount", strippedCount)
                put("updatedTags", updatedTags)
                put("exif", afterExif)
                if (warnings.isNotEmpty()) put("warnings", JSONArray(warnings))
            }
        } catch (error: DeviceActionException) {
            throw error
        } catch (error: Exception) {
            if (outFile.exists() && srcFile?.canonicalPath != outFile.canonicalPath) {
                runCatching { outFile.delete() }
            }
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.ERROR, "EXIF 处理失败（仅 JPEG/PNG/WebP/DNG 支持写入 EXIF）：${error.message}"),
            )
        }
    }

    data class FrameExtractItem(
        val source: String,
        val timestampsMs: List<Long> = emptyList(),
        val intervalMs: Long = 0L,
        val exact: Boolean? = null,
        val maxWidth: Int? = null,
        val format: String? = null,
        val quality: Int? = null,
        val thumbnail: Boolean? = null,
    )

    private data class TimestampPlan(
        val requestedMs: Long,
        val effectiveMs: Long,
        val clamped: Boolean,
    )

    /**
     * Synchronous frame extraction (uses official Media3 `FrameExtractor` first for GPU-accelerated
     * HDR→SDR tone-mapped decoding and `getThumbnail()` support, with API 28+ `BitmapParams` fallback).
     */
    fun extractFrames(
        context: Context,
        source: String,
        timestampsMs: List<Long>,
        intervalMs: Long,
        exact: Boolean,
        maxWidth: Int,
        outputDir: String?,
        format: String,
        quality: Int? = null,
        thumbnail: Boolean = false,
        strictTimestamps: Boolean = false,
        failOnMissing: Boolean = false,
        job: MediaJobManager.JobHandle? = null,
    ): JSONObject {
        val uri = MediaPathResolver.resolveInputUri(context, source)
        val outDir = MediaPathResolver.resolveOutputDir(context, outputDir, "media-frames")
        val targetMaxWidth = maxWidth.coerceIn(128, 3840)

        val fmt = format.trim().lowercase()
        val (ext, compressFormat, defaultQuality) = when (fmt) {
            "png" -> Triple("png", Bitmap.CompressFormat.PNG, 100)
            "webp" -> {
                val webpFmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
                Triple("webp", webpFmt, 86)
            }
            else -> Triple("jpg", Bitmap.CompressFormat.JPEG, 86)
        }
        val compressQuality = (quality ?: defaultQuality).coerceIn(1, 100)
        val runToken = UUID.randomUUID().toString().replace("-", "").take(6)

        // Probe basic dimensions & duration cleanly.
        val mimeProbe = resolveMime(context, uri, source)
        if (mimeProbe.startsWith("audio/")) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "该媒体文件为纯音频（$mimeProbe），不含画面，无法抽帧。"),
            )
        }
        if (mimeProbe.startsWith("image/")) {
            val decoded = MediaPathResolver.decodeBitmap(context, source, maxSide = targetMaxWidth, allowHardware = false)
            val (tw, th) = computeScaledTarget(decoded.width, decoded.height, targetMaxWidth)
            val scaled = if (tw != decoded.width || th != decoded.height) {
                Bitmap.createScaledBitmap(decoded, tw, th, true).also { if (it !== decoded) decoded.recycle() }
            } else {
                decoded
            }
            val outImgFile = File(outDir, "frame_0000_${runToken}.$ext")
            try {
                BufferedOutputStream(FileOutputStream(outImgFile), COPY_BUFFER_BYTES).use { fos ->
                    scaled.compress(compressFormat, compressQuality, fos)
                }
            } finally {
                runCatching { if (!scaled.isRecycled) scaled.recycle() }
            }
            val frameObj = JSONObject()
                .put("timestampMs", 0L)
                .put("requestedTimestampMs", 0L)
                .put("path", MediaPathResolver.toGuestPath(context, outImgFile))
                .put("hostPath", outImgFile.absolutePath)
                .put("width", tw)
                .put("height", th)
                .put("bytes", outImgFile.length())
            return JSONObject().apply {
                put("source", source)
                put("isStaticImage", true)
                put("durationMs", 0L)
                put("frameCount", 1)
                put("count", 1)
                put("frames", JSONArray().put(frameObj))
            }
        }
        val (durationMs, displayW, displayH) = probeVideoBoundsAndDuration(context, uri)
        val (dstW, dstH) = computeScaledTarget(displayW, displayH, targetMaxWidth)

        val warnings = ArrayList<String>()
        if (timestampsMs.any { it < 0L }) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.BAD_REQUEST, "timestampsMs 不能包含负数。"),
            )
        }
        if (timestampsMs.size > 120) {
            warnings.add("timestampsMs 共 ${timestampsMs.size} 个，单次抽帧上限 120 帧，已截取前 120 个时间点。")
        }

        val rawTimes = when {
            thumbnail -> emptyList()
            timestampsMs.isNotEmpty() -> timestampsMs.take(120)
            intervalMs > 0L && durationMs > 0L -> {
                val step = intervalMs.coerceAtLeast(100L)
                val list = ArrayList<Long>()
                var cur = 0L
                while (cur <= durationMs && list.size < 120) {
                    list.add(cur)
                    cur += step
                }
                list
            }
            durationMs > 0L -> listOf(0L, durationMs / 3, (durationMs * 2) / 3, (durationMs - 100L).coerceAtLeast(0L)).distinct()
            else -> listOf(0L)
        }

        val outOfRangeRequested = ArrayList<Long>()
        val timePlans = rawTimes.map { reqMs ->
            if (durationMs > 0L && reqMs > durationMs) {
                if (strictTimestamps) {
                    throw DeviceActionException(
                        DeviceDenial(
                            DeviceDenial.BAD_REQUEST,
                            "请求时间戳 ${reqMs}ms 超出视频总时长 ${durationMs}ms（$source）。",
                        ),
                    )
                }
                outOfRangeRequested.add(reqMs)
                TimestampPlan(requestedMs = reqMs, effectiveMs = (durationMs - 1L).coerceAtLeast(0L), clamped = true)
            } else {
                TimestampPlan(requestedMs = reqMs, effectiveMs = reqMs.coerceAtLeast(0L), clamped = false)
            }
        }
        if (outOfRangeRequested.isNotEmpty()) {
            warnings.add(
                "请求时间戳 ${outOfRangeRequested.joinToString(",") { "${it}ms" }} 超出视频总时长 ${durationMs}ms，已钳制到视频末尾（设 strictTimestamps=true 可直接报错）。",
            )
        }

        // Try official Media3 FrameExtractor first (hardware GPU + HDR->SDR + getThumbnail).
        var media3FailureReason: String? = null
        val media3Frames = try {
            extractWithMedia3FrameExtractor(
                context = context,
                uri = uri,
                source = source,
                durationMs = durationMs,
                timePlans = timePlans,
                thumbnail = thumbnail,
                exact = exact,
                dstW = dstW,
                dstH = dstH,
                outDir = outDir,
                runToken = runToken,
                ext = ext,
                compressFormat = compressFormat,
                compressQuality = compressQuality,
                job = job,
            )
        } catch (err: Throwable) {
            // Never mask user cancellation, permission denials, or missing files by silently falling back.
            if (job?.isCancelled == true || err is DeviceActionException || err is SecurityException || err is java.io.FileNotFoundException) {
                throw err
            }
            media3FailureReason = err.message ?: err.javaClass.simpleName
            null
        }
        if (media3Frames != null) {
            if (warnings.isNotEmpty()) media3Frames.put("warnings", JSONArray(warnings))
            return media3Frames
        }
        if (job?.isCancelled == true) {
            return JSONObject()
        }

        // Fallback to platform MediaMetadataRetriever (with API 28+ BitmapParams ARGB_8888).
        val fallbackPlans = if (thumbnail) {
            val t = (durationMs / 4L).coerceAtLeast(0L)
            listOf(TimestampPlan(t, t, clamped = false))
        } else {
            timePlans
        }
        return extractWithPlatformRetriever(
            context = context,
            uri = uri,
            source = source,
            durationMs = durationMs,
            timePlans = fallbackPlans,
            exact = exact,
            dstW = dstW,
            dstH = dstH,
            targetMaxWidth = targetMaxWidth,
            outDir = outDir,
            runToken = runToken,
            ext = ext,
            compressFormat = compressFormat,
            compressQuality = compressQuality,
            failOnMissing = failOnMissing || strictTimestamps,
            warningsOut = warnings,
            job = job,
        ).apply {
            if (media3FailureReason != null) {
                put("fallbackReason", media3FailureReason)
            }
            if (warnings.isNotEmpty()) {
                put("warnings", JSONArray(warnings))
            }
        }
    }

    /** Extracts frames sequentially across multiple video sources (`sources[]`). */
    fun extractFramesBatch(
        context: Context,
        sources: List<String>,
        timestampsMs: List<Long>,
        intervalMs: Long,
        exact: Boolean,
        maxWidth: Int,
        outputDir: String?,
        format: String,
        quality: Int? = null,
        thumbnail: Boolean = false,
        strictTimestamps: Boolean = false,
        failOnMissing: Boolean = false,
        job: MediaJobManager.JobHandle? = null,
    ): JSONObject {
        val cleaned = sources.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "frames(sources) 至少需要 1 个有效路径或 URI。"))
        }
        val items = cleaned.map { src ->
            FrameExtractItem(
                source = src,
                timestampsMs = timestampsMs,
                intervalMs = intervalMs,
            )
        }
        return extractFramesItems(
            context = context,
            items = items,
            defaultExact = exact,
            defaultMaxWidth = maxWidth,
            outputDir = outputDir,
            defaultFormat = format,
            defaultQuality = quality,
            defaultThumbnail = thumbnail,
            strictTimestamps = strictTimestamps,
            failOnMissing = failOnMissing,
            job = job,
        )
    }

    /**
     * Multi-source, per-source-timestamp frame extraction (`items: [{ source, timestampsMs }]`),
     * avoiding N round trips when sampling different timestamps from multiple clips.
     */
    fun extractFramesItems(
        context: Context,
        items: List<FrameExtractItem>,
        defaultExact: Boolean,
        defaultMaxWidth: Int,
        outputDir: String?,
        defaultFormat: String,
        defaultQuality: Int? = null,
        defaultThumbnail: Boolean = false,
        strictTimestamps: Boolean = false,
        failOnMissing: Boolean = false,
        job: MediaJobManager.JobHandle? = null,
    ): JSONObject {
        val cleaned = items.filter { it.source.isNotBlank() }
        if (cleaned.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "frames(items) 至少需要 1 个有效条目。"))
        }
        val results = JSONArray()
        val flatFrames = JSONArray()
        val warnings = ArrayList<String>()
        var succeededSources = 0
        var failedSources = 0
        val totalSources = cleaned.size
        for ((idx, item) in cleaned.withIndex()) {
            if (job?.isCancelled == true) break
            val src = item.source.trim()
            try {
                val res = extractFrames(
                    context = context,
                    source = src,
                    timestampsMs = item.timestampsMs,
                    intervalMs = item.intervalMs,
                    exact = item.exact ?: defaultExact,
                    maxWidth = item.maxWidth ?: defaultMaxWidth,
                    outputDir = outputDir,
                    format = item.format ?: defaultFormat,
                    quality = item.quality ?: defaultQuality,
                    thumbnail = item.thumbnail ?: defaultThumbnail,
                    strictTimestamps = strictTimestamps,
                    failOnMissing = failOnMissing,
                    job = job,
                )
                results.put(res)
                val framesArr = res.optJSONArray("frames")
                if (framesArr != null) {
                    for (j in 0 until framesArr.length()) {
                        val f = framesArr.optJSONObject(j) ?: continue
                        flatFrames.put(JSONObject(f.toString()).put("source", src).put("sourceIndex", idx))
                    }
                }
                val resWarns = res.optJSONArray("warnings")
                if (resWarns != null) {
                    for (j in 0 until resWarns.length()) {
                        warnings.add("[$src] ${resWarns.optString(j)}")
                    }
                }
                succeededSources++
            } catch (err: Throwable) {
                failedSources++
                val msg = (err as? DeviceActionException)?.denial?.reason ?: err.message ?: err::class.java.simpleName
                results.put(JSONObject().put("source", src).put("error", msg))
                warnings.add("[$src] 抽帧失败：$msg")
                if (failOnMissing) {
                    throw DeviceActionException(
                        DeviceDenial(DeviceDenial.ERROR, "[$src] 抽帧失败（failOnMissing=true）：$msg", stage = "frames"),
                    )
                }
            }
            job?.updateProgress((((idx + 1) * 95) / totalSources).coerceIn(1, 95), "extracting (${idx + 1}/$totalSources)")
        }
        if (succeededSources == 0 && failedSources > 0) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.ERROR, "所有素材抽帧均失败：${warnings.firstOrNull() ?: "未知错误"}"),
            )
        }
        return JSONObject().apply {
            put("mode", "batch")
            put("sourceCount", cleaned.size)
            put("succeededSources", succeededSources)
            put("failedSources", failedSources)
            put("count", flatFrames.length())
            put("results", results)
            put("frames", flatFrames)
            if (warnings.isNotEmpty()) put("warnings", JSONArray(warnings))
        }
    }

    /** Asynchronous batch frame extraction across `items[]` tracked by [MediaJobManager]. */
    fun startExtractFramesItemsJob(
        context: Context,
        items: List<FrameExtractItem>,
        defaultExact: Boolean,
        defaultMaxWidth: Int,
        outputDir: String?,
        defaultFormat: String,
        defaultQuality: Int? = null,
        defaultThumbnail: Boolean = false,
        strictTimestamps: Boolean = false,
        failOnMissing: Boolean = false,
    ): JSONObject {
        val appContext = context.applicationContext
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        val cleaned = items.filter { it.source.isNotBlank() }
        if (cleaned.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "frames(items) 至少需要 1 个有效条目。"))
        }
        MediaPathResolver.resolveOutputDir(appContext, outputDir, "media-frames")

        val job = MediaJobManager.create("extract_frames")
        job.updateProgress(0, "extracting")
        framePool.execute {
            if (job.isCancelled) return@execute
            try {
                val result = MediaPathResolver.withRequestCwd(appContext, capturedCwd) {
                    extractFramesItems(
                        context = appContext,
                        items = cleaned,
                        defaultExact = defaultExact,
                        defaultMaxWidth = defaultMaxWidth,
                        outputDir = outputDir,
                        defaultFormat = defaultFormat,
                        defaultQuality = defaultQuality,
                        defaultThumbnail = defaultThumbnail,
                        strictTimestamps = strictTimestamps,
                        failOnMissing = failOnMissing,
                        job = job,
                    )
                }
                if (!job.isCancelled) job.complete(result)
            } catch (error: DeviceActionException) {
                if (!job.isCancelled) job.fail(error.denial.toMessage())
            } catch (error: Throwable) {
                if (!job.isCancelled) job.fail("批量抽帧失败：${error.message ?: error::class.java.simpleName}")
            }
        }
        return job.toJson()
    }

    /** Asynchronous batch frame extraction across `sources[]` tracked by [MediaJobManager]. */
    fun startExtractFramesBatchJob(
        context: Context,
        sources: List<String>,
        timestampsMs: List<Long>,
        intervalMs: Long,
        exact: Boolean,
        maxWidth: Int,
        outputDir: String?,
        format: String,
        quality: Int? = null,
        thumbnail: Boolean = false,
        strictTimestamps: Boolean = false,
        failOnMissing: Boolean = false,
    ): JSONObject {
        val cleaned = sources.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) {
            throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "frames(sources) 至少需要 1 个有效路径或 URI。"))
        }
        return startExtractFramesItemsJob(
            context = context,
            items = cleaned.map { FrameExtractItem(source = it, timestampsMs = timestampsMs, intervalMs = intervalMs) },
            defaultExact = exact,
            defaultMaxWidth = maxWidth,
            outputDir = outputDir,
            defaultFormat = format,
            defaultQuality = quality,
            defaultThumbnail = thumbnail,
            strictTimestamps = strictTimestamps,
            failOnMissing = failOnMissing,
        )
    }

    /** Asynchronous frame extraction tracked by [MediaJobManager] (`kind = "extract_frames"`). */
    fun startExtractFramesJob(
        context: Context,
        source: String,
        timestampsMs: List<Long>,
        intervalMs: Long,
        exact: Boolean,
        maxWidth: Int,
        outputDir: String?,
        format: String,
        quality: Int? = null,
        thumbnail: Boolean = false,
        strictTimestamps: Boolean = false,
        failOnMissing: Boolean = false,
    ): JSONObject {
        val appContext = context.applicationContext
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        // Validate input & output paths synchronously before launching job.
        MediaPathResolver.resolveInputUri(appContext, source)
        MediaPathResolver.resolveOutputDir(appContext, outputDir, "media-frames")

        val job = MediaJobManager.create("extract_frames")
        job.updateProgress(0, "extracting")
        framePool.execute {
            if (job.isCancelled) return@execute
            try {
                val result = MediaPathResolver.withRequestCwd(appContext, capturedCwd) {
                    extractFrames(
                        context = appContext,
                        source = source,
                        timestampsMs = timestampsMs,
                        intervalMs = intervalMs,
                        exact = exact,
                        maxWidth = maxWidth,
                        outputDir = outputDir,
                        format = format,
                        quality = quality,
                        thumbnail = thumbnail,
                        strictTimestamps = strictTimestamps,
                        failOnMissing = failOnMissing,
                        job = job,
                    )
                }
                if (!job.isCancelled) {
                    job.complete(result)
                }
            } catch (error: DeviceActionException) {
                if (!job.isCancelled) job.fail(error.denial.toMessage())
            } catch (error: Throwable) {
                if (!job.isCancelled) job.fail("抽帧失败：${error.message ?: error::class.java.simpleName}")
            }
        }
        return job.toJson()
    }

    private fun extractWithMedia3FrameExtractor(
        context: Context,
        uri: Uri,
        source: String,
        durationMs: Long,
        timePlans: List<TimestampPlan>,
        thumbnail: Boolean,
        exact: Boolean,
        dstW: Int,
        dstH: Int,
        outDir: File,
        runToken: String,
        ext: String,
        compressFormat: Bitmap.CompressFormat,
        compressQuality: Int,
        job: MediaJobManager.JobHandle?,
    ): JSONObject {
        val evenW = if (dstW % 2 == 0) dstW else (dstW + 1)
        val evenH = if (dstH % 2 == 0) dstH else (dstH + 1)
        val effects = if (evenW >= 16 && evenH >= 16) {
            listOf(Presentation.createForWidthAndHeight(evenW, evenH, Presentation.LAYOUT_SCALE_TO_FIT))
        } else {
            emptyList()
        }
        val builder = FrameExtractor.Builder(context.applicationContext, MediaItem.fromUri(uri))
            .setSeekParameters(if (exact) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC)
        if (effects.isNotEmpty()) {
            builder.setEffects(effects)
        }

        val frames = JSONArray()
        builder.build().use { extractor ->
            if (thumbnail) {
                if (job?.isCancelled == true) {
                    return JSONObject().put("source", source).put("count", 0).put("frames", frames)
                }
                val frame = extractor.getThumbnail().get(FRAME_TIMEOUT_SEC, TimeUnit.SECONDS)
                val bmp = frame.bitmap
                val ts = frame.presentationTimeMs.coerceAtLeast(0L)
                val file = File(outDir, "thumb_${runToken}_${ts}ms.$ext")
                BufferedOutputStream(FileOutputStream(file), COPY_BUFFER_BYTES).use { stream ->
                    bmp.compress(compressFormat, compressQuality, stream)
                }
                // Do NOT recycle FrameExtractor-owned Bitmaps (Media3 caches lastSeekDedupeFrame).
                frames.put(
                    JSONObject()
                        .put("timestampMs", ts)
                        .put("width", bmp.width)
                        .put("height", bmp.height)
                        .put("path", MediaPathResolver.toGuestPath(context, file))
                        .put("hostPath", file.absolutePath)
                        .put("bytes", file.length())
                        .put("thumbnail", true),
                )
                job?.updateProgress(95, "extracting")
            } else {
                val total = timePlans.size.coerceAtLeast(1)
                for ((idx, plan) in timePlans.withIndex()) {
                    if (job?.isCancelled == true) break
                    val future = extractor.getFrame(plan.effectiveMs)
                    val frame = try {
                        future.get(FRAME_TIMEOUT_SEC, TimeUnit.SECONDS)
                    } catch (err: Throwable) {
                        runCatching { future.cancel(true) }
                        throw err
                    }
                    val bmp = frame.bitmap
                    val actualMs = frame.presentationTimeMs.coerceAtLeast(0L)
                    val file = File(outDir, "frame_${runToken}_${idx}_${actualMs}ms.$ext")
                    BufferedOutputStream(FileOutputStream(file), COPY_BUFFER_BYTES).use { stream ->
                        bmp.compress(compressFormat, compressQuality, stream)
                    }
                    // Do NOT recycle FrameExtractor-owned Bitmaps (Media3 caches lastSeekDedupeFrame).
                    frames.put(
                        JSONObject().apply {
                            put("timestampMs", actualMs)
                            put("requestedTimestampMs", plan.requestedMs)
                            if (plan.clamped) {
                                put("clamped", true)
                                put("outOfRange", true)
                            }
                            put("width", bmp.width)
                            put("height", bmp.height)
                            put("path", MediaPathResolver.toGuestPath(context, file))
                            put("hostPath", file.absolutePath)
                            put("bytes", file.length())
                        },
                    )
                    job?.updateProgress((((idx + 1) * 95) / total).coerceIn(1, 95), "extracting (${idx + 1}/$total)")
                }
            }
        }
        return JSONObject().apply {
            put("source", source)
            put("extractor", "media3_frame_extractor")
            put("durationMs", durationMs)
            put("count", frames.length())
            put("frames", frames)
        }
    }

    private fun extractWithPlatformRetriever(
        context: Context,
        uri: Uri,
        source: String,
        durationMs: Long,
        timePlans: List<TimestampPlan>,
        exact: Boolean,
        dstW: Int,
        dstH: Int,
        targetMaxWidth: Int,
        outDir: File,
        runToken: String,
        ext: String,
        compressFormat: Bitmap.CompressFormat,
        compressQuality: Int,
        failOnMissing: Boolean = false,
        warningsOut: MutableList<String>? = null,
        job: MediaJobManager.JobHandle?,
    ): JSONObject {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val option = if (exact) MediaMetadataRetriever.OPTION_CLOSEST else MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            val frames = JSONArray()
            val missingTimes = ArrayList<Long>()
            val total = timePlans.size.coerceAtLeast(1)
            for ((idx, plan) in timePlans.withIndex()) {
                if (job?.isCancelled == true) break
                val us = plan.effectiveMs * 1000L
                val bmp = when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                        val params = MediaMetadataRetriever.BitmapParams().apply {
                            preferredConfig = Bitmap.Config.ARGB_8888
                        }
                        retriever.getScaledFrameAtTime(us, option, dstW, dstH, params)
                    }
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 ->
                        retriever.getScaledFrameAtTime(us, option, dstW, dstH)
                    else ->
                        retriever.getFrameAtTime(us, option)?.let { raw -> scaleDown(raw, targetMaxWidth) }
                }
                if (bmp == null) {
                    missingTimes.add(plan.requestedMs)
                    continue
                }

                val file = File(outDir, "frame_${runToken}_${idx}_${plan.effectiveMs}ms.$ext")
                val w: Int
                val h: Int
                try {
                    BufferedOutputStream(FileOutputStream(file), COPY_BUFFER_BYTES).use { stream ->
                        bmp.compress(compressFormat, compressQuality, stream)
                    }
                    w = bmp.width
                    h = bmp.height
                } finally {
                    bmp.recycle()
                }

                frames.put(
                    JSONObject().apply {
                        put("timestampMs", plan.effectiveMs)
                        put("requestedTimestampMs", plan.requestedMs)
                        if (plan.clamped) {
                            put("clamped", true)
                            put("outOfRange", true)
                        }
                        put("width", w)
                        put("height", h)
                        put("path", MediaPathResolver.toGuestPath(context, file))
                        put("hostPath", file.absolutePath)
                        put("bytes", file.length())
                    },
                )
                job?.updateProgress((((idx + 1) * 95) / total).coerceIn(1, 95), "extracting (${idx + 1}/$total)")
            }
            if (missingTimes.isNotEmpty()) {
                val msg = "未能解码 ${missingTimes.size}/${timePlans.size} 个时间点的帧（${missingTimes.joinToString(",") { "${it}ms" }}）。"
                if (failOnMissing || frames.length() == 0) {
                    throw DeviceActionException(
                        DeviceDenial(DeviceDenial.ERROR, "抽帧失败（$source）：$msg", stage = "frames"),
                    )
                }
                warningsOut?.add(msg)
            }
            JSONObject().apply {
                put("source", source)
                put("extractor", "platform_retriever")
                put("durationMs", durationMs)
                put("count", frames.length())
                put("frames", frames)
                if (missingTimes.isNotEmpty()) {
                    put("missingTimestampsMs", JSONArray(missingTimes))
                }
            }
        } catch (error: DeviceActionException) {
            throw error
        } catch (error: Exception) {
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.ERROR, "抽帧失败：${error.message}"),
            )
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun probeVideoBoundsAndDuration(context: Context, uri: Uri): Triple<Long, Int, Int> {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val displayW = if (rot == 90 || rot == 270) rawH else rawW
            val displayH = if (rot == 90 || rot == 270) rawW else rawH
            Triple(durationMs, displayW, displayH)
        } catch (_: Exception) {
            Triple(0L, 0, 0)
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun computeScaledTarget(displayW: Int, displayH: Int, targetMaxWidth: Int): Pair<Int, Int> {
        return if (displayW > 0 && displayH > 0) {
            if (displayW <= targetMaxWidth) {
                displayW to displayH
            } else {
                val scale = targetMaxWidth.toDouble() / displayW.toDouble()
                targetMaxWidth to (displayH * scale).toInt().coerceAtLeast(16)
            }
        } else {
            targetMaxWidth to ((targetMaxWidth * 9) / 16).coerceAtLeast(16)
        }
    }

    fun importToWorkspace(
        context: Context,
        sourceUri: String,
        destPath: String?,
        outputDir: String? = null,
        displayName: String? = null,
        album: String? = null,
    ): JSONObject {
        val uri = MediaPathResolver.resolveInputUri(context, sourceUri)
        val fallbackName = displayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: queryDisplayName(context, uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "media_${System.currentTimeMillis()}"
        val safeFallback = AppFileExport.sanitizeName(fallbackName)
        val destFile = if (destPath.isNullOrBlank()) {
            val baseDir = MediaPathResolver.resolveOutputDir(context, outputDir, "imports")
            val targetDir = album?.trim()?.takeIf { it.isNotEmpty() }?.let {
                File(baseDir, sanitizeAlbumName(it)).apply { mkdirs() }
            } ?: baseDir
            File(targetDir, safeFallback)
        } else {
            val trimmedDest = destPath.trim()
            val candidate = MediaPathResolver.resolveOutputFile(context, trimmedDest, safeFallback)
            val looksLikeDir = trimmedDest.endsWith("/") ||
                candidate.isDirectory ||
                (!candidate.name.contains(".") && safeFallback.contains("."))
            if (looksLikeDir) {
                candidate.mkdirs()
                File(candidate, safeFallback)
            } else {
                candidate
            }
        }
        val srcFile = uri.path?.takeIf { uri.scheme == "file" && it.isNotBlank() }?.let(::File)
        val sameFile = srcFile != null && runCatching { srcFile.canonicalFile == destFile.canonicalFile }.getOrDefault(false)
        if (!sameFile) {
            destFile.parentFile?.mkdirs()
            val tmpFile = File(destFile.parentFile ?: context.cacheDir, ".${destFile.name}.${System.nanoTime()}.tmp")
            try {
                openStream(context, uri).use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        input.copyTo(output, COPY_BUFFER_BYTES)
                    }
                }
                if (destFile.exists()) destFile.delete()
                if (!tmpFile.renameTo(destFile)) {
                    tmpFile.inputStream().use { input ->
                        FileOutputStream(destFile).use { output ->
                            input.copyTo(output, COPY_BUFFER_BYTES)
                        }
                    }
                    tmpFile.delete()
                }
            } catch (error: Exception) {
                runCatching { if (tmpFile.exists()) tmpFile.delete() }
                if (error is DeviceActionException) throw error
                throw DeviceActionException(
                    DeviceDenial(DeviceDenial.ERROR, "导入媒体到工作区失败：${error.message}"),
                )
            }
        }
        return JSONObject().apply {
            put("uri", Uri.fromFile(destFile).toString())
            put("sourceUri", uri.toString())
            put("path", MediaPathResolver.toGuestPath(context, destFile))
            put("hostPath", destFile.absolutePath)
            put("bytes", destFile.length())
            put("mimeType", AppFileExport.mimeTypeForFile(destFile))
        }
    }

    fun saveToGallery(
        context: Context,
        sourcePath: String,
        displayName: String?,
        album: String?,
        job: MediaJobManager.JobHandle? = null,
        overwrite: Boolean = true,
    ): JSONObject {
        val sourceUri = MediaPathResolver.resolveInputUri(context, sourcePath)
        val localFile = sourceUri.path?.takeIf { sourceUri.scheme == "file" && it.isNotBlank() }?.let(::File)
        val sourceFallbackName = localFile?.name
            ?: queryDisplayName(context, sourceUri)
            ?: sourceUri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "media_${System.currentTimeMillis()}"
        val rawRequestedName = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: sourceFallbackName
        val nameWithExt = if (rawRequestedName.contains('.') || !sourceFallbackName.contains('.')) {
            rawRequestedName
        } else {
            "$rawRequestedName.${sourceFallbackName.substringAfterLast('.')}"
        }
        val safeName = AppFileExport.sanitizeName(nameWithExt)
        val mime = if (localFile != null) {
            inferGalleryMime(context, localFile, safeName)
        } else {
            resolveMime(context, sourceUri, safeName)
        }
        val albumName = sanitizeAlbumName(album)

        val (collection, baseDir) = when {
            mime.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_MOVIES
            mime.startsWith("image/") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_PICTURES
            mime.startsWith("audio/") -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_MUSIC
            else -> {
                if (localFile != null) {
                    return AppFileExport.export(
                        context = context,
                        name = safeName,
                        text = null,
                        base64 = null,
                        mimeType = mime,
                        sourceFile = localFile,
                    )
                }
                throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "无法识别该内容的媒体类型（$mime），无法保存到相册。"))
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val relPathNoSlash = "$baseDir/$albumName"
            val relPathWithSlash = "$relPathNoSlash/"

            // When overwrite=true, try updating our app's existing MediaStore entry in-place
            // (IS_PENDING=1 -> openOutputStream(existingUri, "wt") -> IS_PENDING=0) so Android
            // never creates duplicate "clip (1).mp4" entries in Gallery. If the existing file is
            // owned by another app (SecurityException), fall back cleanly to a fresh insert.
            var uri: Uri? = null
            var replacedExisting = false
            var writtenBytes = 0L

            if (overwrite) {
                val existingUri = findExistingGalleryEntryQ(resolver, collection, safeName, relPathNoSlash, relPathWithSlash)
                if (existingUri != null) {
                    val pendingValues = ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val updatedOk = runCatching {
                        resolver.update(existingUri, pendingValues, null, null)
                        var bytes = 0L
                        resolver.openOutputStream(existingUri, "wt")?.use { out ->
                            openStream(context, sourceUri).use { input ->
                                val buf = ByteArray(COPY_BUFFER_BYTES)
                                while (true) {
                                    if (job?.isCancelled == true) {
                                        throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "保存到相册已取消。"))
                                    }
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    if (n > 0) {
                                        out.write(buf, 0, n)
                                        bytes += n.toLong()
                                    }
                                }
                            }
                        } ?: error("无法打开已存在相册条目的输出流")
                        if (job?.isCancelled == true) {
                            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "保存到相册已取消。"))
                        }
                        val finalizeValues = ContentValues().apply {
                            put(MediaStore.MediaColumns.IS_PENDING, 0)
                            put(MediaStore.MediaColumns.MIME_TYPE, mime)
                            put(MediaStore.MediaColumns.DATE_MODIFIED, System.currentTimeMillis() / 1000L)
                        }
                        resolver.update(existingUri, finalizeValues, null, null)
                        writtenBytes = bytes
                        true
                    }.onFailure { err ->
                        runCatching {
                            val clearPending = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                            resolver.update(existingUri, clearPending, null, null)
                        }
                        if (err is DeviceActionException) throw err
                    }.getOrDefault(false)
                    if (updatedOk) {
                        uri = existingUri
                        replacedExisting = true
                    }
                }
            }

            if (uri == null) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relPathNoSlash)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val insertedUri = resolver.insert(collection, values)
                    ?: throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "无法写入系统相册：$safeName"))
                try {
                    resolver.openOutputStream(insertedUri)?.use { out ->
                        openStream(context, sourceUri).use { input ->
                            val buf = ByteArray(COPY_BUFFER_BYTES)
                            while (true) {
                                if (job?.isCancelled == true) {
                                    throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "保存到相册已取消。"))
                                }
                                val n = input.read(buf)
                                if (n < 0) break
                                if (n > 0) {
                                    out.write(buf, 0, n)
                                    writtenBytes += n.toLong()
                                }
                            }
                        }
                    } ?: throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "无法打开相册输出流。"))
                    if (job?.isCancelled == true) {
                        throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "保存到相册已取消。"))
                    }
                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    resolver.update(insertedUri, values, null, null)
                    uri = insertedUri
                } catch (error: Exception) {
                    runCatching { resolver.delete(insertedUri, null, null) }
                    if (error is DeviceActionException) throw error
                    throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "写入系统相册失败：${error.message}"))
                }
            }

            val finalUri = checkNotNull(uri) { "MediaStore insert succeeded without returning a URI" }
            // Query back actual DISPLAY_NAME & DATA path because MediaStore auto-renames unowned collisions (e.g. "clip (1).mp4").
            var actualDisplayName = safeName
            var resolvedMediaPath: String? = null
            runCatching {
                @Suppress("DEPRECATION")
                resolver.query(
                    finalUri,
                    arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATA),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        cursor.getString(0)?.takeIf { it.isNotBlank() }?.let { actualDisplayName = it }
                        cursor.getString(1)?.takeIf { it.isNotBlank() }?.let { resolvedMediaPath = it }
                    }
                }
            }
            val galleryPath = resolvedMediaPath ?: "/storage/emulated/0/$relPathNoSlash/$actualDisplayName"
            return JSONObject().apply {
                put("uri", finalUri.toString())
                put("path", galleryPath)
                put("displayName", actualDisplayName)
                put("requestedDisplayName", safeName)
                put("mimeType", mime)
                put("location", relPathNoSlash)
                put("bytes", localFile?.length() ?: writtenBytes)
                put("replaced", replacedExisting)
            }
        }

        @Suppress("DEPRECATION")
        val targetDir = File(Environment.getExternalStoragePublicDirectory(baseDir), albumName)
        var target: File? = null
        return try {
            targetDir.mkdirs()
            val outFile = if (overwrite) File(targetDir, safeName) else resolveUniqueFile(targetDir, safeName)
            val replacedExisting = overwrite && outFile.exists()
            val tmpFile = File(targetDir, ".${outFile.name}.${System.nanoTime()}.tmp")
            target = tmpFile
            openStream(context, sourceUri).use { input ->
                FileOutputStream(tmpFile).use { out ->
                    val buf = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        if (job?.isCancelled == true) {
                            throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "保存到相册已取消。"))
                        }
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n > 0) out.write(buf, 0, n)
                    }
                }
            }
            if (job?.isCancelled == true) {
                runCatching { tmpFile.delete() }
                throw DeviceActionException(DeviceDenial(DeviceDenial.ERROR, "保存到相册已取消。"))
            }
            if (outFile.exists()) outFile.delete()
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
            target = outFile
            MediaScannerConnection.scanFile(
                context.applicationContext,
                arrayOf(outFile.absolutePath),
                arrayOf(mime),
                null,
            )
            JSONObject().apply {
                put("uri", Uri.fromFile(outFile).toString())
                put("path", outFile.absolutePath)
                put("displayName", outFile.name)
                put("requestedDisplayName", safeName)
                put("mimeType", mime)
                put("location", outFile.absolutePath)
                put("bytes", outFile.length())
                put("replaced", replacedExisting)
            }
        } catch (error: DeviceActionException) {
            runCatching { target?.delete() }
            throw error
        } catch (error: SecurityException) {
            runCatching { target?.delete() }
            throw DeviceActionException(
                DeviceDenial(
                    code = DeviceDenial.NO_PERMISSION,
                    reason = "Android ${Build.VERSION.RELEASE} 写入相册需要存储权限：${error.message}",
                    hint = "请在系统设置中授予存储权限后重试。",
                ),
            )
        } catch (error: IOException) {
            runCatching { target?.delete() }
            throw DeviceActionException(
                DeviceDenial(DeviceDenial.ERROR, "写入系统相册失败：${error.message}"),
            )
        }
    }

    private fun findExistingGalleryEntryQ(
        resolver: android.content.ContentResolver,
        collection: Uri,
        displayName: String,
        relPathNoSlash: String,
        relPathWithSlash: String,
    ): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return runCatching {
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND (${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} = ?)"
            val args = arrayOf(displayName, relPathWithSlash, relPathNoSlash)
            resolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                selection,
                args,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC",
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    android.content.ContentUris.withAppendedId(collection, id)
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    /**
     * Asynchronous save-to-gallery job (`kind = "media_save"`) so publishing large rendered MP4s
     * to MediaStore never blocks HTTP request timeouts.
     */
    fun startSaveToGalleryJob(
        context: Context,
        sourcePath: String,
        displayName: String?,
        album: String?,
        overwrite: Boolean = true,
    ): JSONObject {
        val appContext = context.applicationContext
        val capturedCwd = MediaPathResolver.currentRequestCwd()
        // Validate input exists synchronously before returning job handle.
        MediaPathResolver.resolveInputUri(appContext, sourcePath)
        val job = MediaJobManager.create("media_save")
        job.updateProgress(10, "saving_to_gallery")
        framePool.execute {
            if (job.isCancelled) return@execute
            try {
                val result = MediaPathResolver.withRequestCwd(appContext, capturedCwd) {
                    saveToGallery(appContext, sourcePath, displayName, album, job = job, overwrite = overwrite)
                }.apply { put("ok", true) }
                if (!job.isCancelled) {
                    job.complete(result)
                }
            } catch (error: DeviceActionException) {
                if (!job.isCancelled) job.fail(error.denial.toMessage(), error.denial.details)
            } catch (error: Throwable) {
                if (!job.isCancelled) job.fail("写入系统相册失败：${error.message ?: error::class.java.simpleName}")
            }
        }
        return job.toJson()
    }

    private fun inferGalleryMime(context: Context, file: File, safeName: String): String {
        val fromFile = AppFileExport.mimeTypeForFile(file)
        if (fromFile.startsWith("video/") || fromFile.startsWith("image/") || fromFile.startsWith("audio/")) {
            return fromFile
        }
        val fromName = AppFileExport.mimeTypeForFileName(safeName)
        if (fromName.startsWith("video/") || fromName.startsWith("image/") || fromName.startsWith("audio/")) {
            return fromName
        }
        // Sniff image header via BitmapFactory.
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }
        val imgMime = opts.outMimeType
        if (!imgMime.isNullOrBlank() && imgMime.startsWith("image/")) {
            return imgMime
        }
        // Sniff video/audio container via MediaMetadataRetriever.
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(context, Uri.fromFile(file))
            val probed = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
            if (!probed.isNullOrBlank() && (probed.startsWith("video/") || probed.startsWith("audio/"))) {
                return probed
            }
        } catch (_: Exception) {
            // Fall back to generic MIME.
        } finally {
            runCatching { mmr.release() }
        }
        return fromName
    }

    private fun extractTracksMetadataCompat(context: Context, uri: Uri): JSONArray {
        val result = JSONArray()
        val compat = MediaExtractorCompat(context.applicationContext)
        try {
            compat.setDataSource(context, uri, null)
            val count = compat.trackCount
            for (index in 0 until count) {
                result.put(formatToTrackJson(index, compat.getTrackFormat(index)))
            }
            if (result.length() > 0) return result
        } catch (_: Exception) {
            // Fall through to platform MediaExtractor.
        } finally {
            runCatching { compat.release() }
        }

        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            for (index in 0 until extractor.trackCount) {
                result.put(formatToTrackJson(index, extractor.getTrackFormat(index)))
            }
        } catch (_: Exception) {
            // Container unsupported.
        } finally {
            runCatching { extractor.release() }
        }
        return result
    }

    private fun formatToTrackJson(index: Int, fmt: MediaFormat): JSONObject {
        val mime = if (fmt.containsKey(MediaFormat.KEY_MIME)) fmt.getString(MediaFormat.KEY_MIME).orEmpty() else ""
        val lowerMime = mime.lowercase()
        val trackType = when {
            lowerMime.startsWith("video/") -> "video"
            lowerMime.startsWith("audio/") -> "audio"
            lowerMime.startsWith("text/") ||
                lowerMime.contains("sub") ||
                lowerMime.contains("caption") ||
                lowerMime.contains("cea-608") ||
                lowerMime.contains("cea-708") ||
                lowerMime.contains("ttml") ||
                lowerMime.contains("pgs") -> "subtitle"
            else -> "other"
        }
        val bitrate = readIntOrNull(fmt, MediaFormat.KEY_BIT_RATE)?.takeIf { it > 0 }
        val frameRate = readNumericOrNull(fmt, MediaFormat.KEY_FRAME_RATE)?.takeIf { it > 0.0 }
        val sampleRate = readIntOrNull(fmt, MediaFormat.KEY_SAMPLE_RATE)?.takeIf { it > 0 }
        val channelCount = readIntOrNull(fmt, MediaFormat.KEY_CHANNEL_COUNT)?.takeIf { it > 0 }
        val language = if (fmt.containsKey(MediaFormat.KEY_LANGUAGE)) {
            runCatching { fmt.getString(MediaFormat.KEY_LANGUAGE)?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        return JSONObject().apply {
            put("index", index)
            put("type", trackType)
            put("mime", mime)
            put("codec", codecNameFromMime(lowerMime))
            if (bitrate != null) put("bitrate", bitrate)
            if (frameRate != null) put("frameRate", Math.round(frameRate * 100.0) / 100.0)
            if (sampleRate != null) put("sampleRate", sampleRate)
            if (channelCount != null) put("channelCount", channelCount)
            if (language != null) put("language", language)
        }
    }

    private fun codecNameFromMime(lowerMime: String): String = when (lowerMime) {
        MediaFormat.MIMETYPE_VIDEO_AVC -> "h264"
        MediaFormat.MIMETYPE_VIDEO_HEVC -> "h265"
        MediaFormat.MIMETYPE_VIDEO_VP8 -> "vp8"
        MediaFormat.MIMETYPE_VIDEO_VP9 -> "vp9"
        MediaFormat.MIMETYPE_VIDEO_MPEG4 -> "mpeg4"
        "video/av01" -> "av1"
        MediaFormat.MIMETYPE_AUDIO_AAC -> "aac"
        MediaFormat.MIMETYPE_AUDIO_MPEG -> "mp3"
        MediaFormat.MIMETYPE_AUDIO_OPUS -> "opus"
        MediaFormat.MIMETYPE_AUDIO_VORBIS -> "vorbis"
        MediaFormat.MIMETYPE_AUDIO_FLAC -> "flac"
        MediaFormat.MIMETYPE_AUDIO_AC3 -> "ac3"
        MediaFormat.MIMETYPE_AUDIO_EAC3 -> "eac3"
        MediaFormat.MIMETYPE_AUDIO_RAW -> "pcm"
        MediaFormat.MIMETYPE_TEXT_SUBRIP -> "srt"
        MediaFormat.MIMETYPE_TEXT_VTT -> "webvtt"
        MediaFormat.MIMETYPE_TEXT_CEA_608 -> "cea608"
        "text/cea-708" -> "cea708"
        else -> lowerMime.substringAfter('/', lowerMime)
    }

    private fun readIntOrNull(format: MediaFormat, key: String): Int? {
        if (!format.containsKey(key)) return null
        return runCatching { format.getInteger(key) }
            .recoverCatching { format.getLong(key).toInt() }
            .getOrNull()
    }

    private fun readNumericOrNull(format: MediaFormat, key: String): Double? {
        if (!format.containsKey(key)) return null
        return runCatching { format.getFloat(key).toDouble() }
            .recoverCatching { format.getInteger(key).toDouble() }
            .getOrNull()
    }

    private fun escapeLike(raw: String): String =
        raw.replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")

    private fun detectUltraHdrGainmap(context: Context, uri: Uri): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        return runCatching {
            val source = if (uri.scheme == "file") {
                ImageDecoder.createSource(File(requireNotNull(uri.path)))
            } else {
                ImageDecoder.createSource(context.contentResolver, uri)
            }
            val sample = ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetSize(64, 64)
            }
            try {
                sample.hasGainmap()
            } finally {
                runCatching { if (!sample.isRecycled) sample.recycle() }
            }
        }.getOrDefault(false)
    }

    private fun readImageExif(context: Context, uri: Uri): Pair<Int, JSONObject> {
        val obj = JSONObject()
        var rotation = 0
        runCatching {
            openStream(context, uri).use { input ->
                val exif = ExifInterface(input)
                val orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                rotation = when (orientation) {
                    ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_TRANSPOSE -> 90
                    ExifInterface.ORIENTATION_ROTATE_180, ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180
                    ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_TRANSVERSE -> 270
                    else -> 0
                }
                fun putStr(key: String, tag: String) {
                    exif.getAttribute(tag)?.trim()?.takeIf { it.isNotEmpty() }?.let { obj.put(key, it) }
                }
                putStr("make", ExifInterface.TAG_MAKE)
                putStr("model", ExifInterface.TAG_MODEL)
                putStr("software", ExifInterface.TAG_SOFTWARE)
                putStr("dateTime", ExifInterface.TAG_DATETIME_ORIGINAL)
                if (!obj.has("dateTime")) putStr("dateTime", ExifInterface.TAG_DATETIME)
                putStr("exposureTime", ExifInterface.TAG_EXPOSURE_TIME)
                putStr("fNumber", ExifInterface.TAG_F_NUMBER)
                putStr("iso", "PhotographicSensitivity")
                if (!obj.has("iso")) putStr("iso", "ISOSpeedRatings")
                putStr("focalLength", ExifInterface.TAG_FOCAL_LENGTH)
                putStr("artist", ExifInterface.TAG_ARTIST)
                putStr("copyright", ExifInterface.TAG_COPYRIGHT)
                putStr("userComment", ExifInterface.TAG_USER_COMMENT)
                putStr("description", ExifInterface.TAG_IMAGE_DESCRIPTION)
                exif.latLong?.let { latLong ->
                    obj.put("latitude", latLong[0])
                    obj.put("longitude", latLong[1])
                }
                val alt = exif.getAltitude(Double.NaN)
                if (!alt.isNaN()) obj.put("altitudeMeters", alt)
            }
            // Overlay lossless UTF-8 values stored in standard XMP packet (capped at 2 MiB to prevent OOM on huge RAW/PNG).
            val xmpTags = runCatching {
                openStream(context, uri).use { stream ->
                    val maxXmpBytes = 2 * 1024 * 1024
                    val baos = java.io.ByteArrayOutputStream(minOf(64 * 1024, maxXmpBytes))
                    val buf = ByteArray(16 * 1024)
                    var remaining = maxXmpBytes
                    while (remaining > 0) {
                        val n = stream.read(buf, 0, minOf(buf.size, remaining))
                        if (n <= 0) break
                        baos.write(buf, 0, n)
                        remaining -= n
                    }
                    app.pi.bridge.media.MediaExifUtf8.readXmpTags(baos.toByteArray())
                }
            }.getOrDefault(emptyMap())
            for ((k, v) in xmpTags) {
                if (v.isNotEmpty()) obj.put(k, v)
            }
        }
        return rotation to obj
    }

    private fun sanitizeAlbumName(album: String?): String {
        val raw = album?.trim().orEmpty()
        if (raw.isEmpty()) return "Pi"
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            if (ch.code < 0x20 || ch.code == 0x7F || ch in "/\\:*?\"<>|") {
                sb.append('_')
            } else {
                sb.append(ch)
            }
        }
        val cleaned = sb.toString()
            .replace("..", "_")
            .trim('.', ' ', '_')
            .take(64)
        return cleaned.ifEmpty { "Pi" }
    }

    private fun resolveUniqueFile(dir: File, fileName: String): File {
        val initial = File(dir, fileName)
        if (!initial.exists()) return initial
        val dotIdx = fileName.lastIndexOf('.')
        val (stem, ext) = if (dotIdx > 0 && dotIdx < fileName.length - 1) {
            fileName.substring(0, dotIdx) to fileName.substring(dotIdx)
        } else {
            fileName to ""
        }
        var index = 1
        while (index < 10_000) {
            val candidate = File(dir, "${stem}_$index$ext")
            if (!candidate.exists()) return candidate
            index++
        }
        return File(dir, "${stem}_${System.currentTimeMillis()}$ext")
    }

    private fun openStream(context: Context, uri: Uri) =
        if (uri.scheme == "file") {
            File(uri.path ?: "").inputStream()
        } else {
            context.contentResolver.openInputStream(uri)
                ?: throw DeviceActionException(DeviceDenial(DeviceDenial.NOT_FOUND, "无法打开媒体流：$uri"))
        }

    private fun resolveMime(context: Context, uri: Uri, raw: String): String {
        if (uri.scheme == "content") {
            context.contentResolver.getType(uri)?.let { if (it.isNotBlank()) return it }
        }
        return AppFileExport.mimeTypeForFileName(uri.path ?: raw)
    }

    private fun resolveSize(context: Context, uri: Uri): Long {
        if (uri.scheme == "file") return File(uri.path ?: "").length()
        return runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        }.getOrDefault(-1L)
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        if (uri.scheme != "content") return null
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
    }

    private fun scaleDown(src: Bitmap, maxWidth: Int): Bitmap {
        if (src.width <= maxWidth) return src
        val ratio = maxWidth.toFloat() / src.width.toFloat()
        val dst = Bitmap.createScaledBitmap(src, maxWidth, (src.height * ratio).toInt().coerceAtLeast(1), true)
        if (dst !== src) src.recycle()
        return dst
    }
}
