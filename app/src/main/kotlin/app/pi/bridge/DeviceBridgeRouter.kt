package app.pi.bridge

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/**
 * Thrown by any bridge handler when a call cannot be satisfied cleanly.
 * The router turns it into a structured JSON error response.
 */
class DeviceActionException(val denial: DeviceDenial) : RuntimeException(denial.reason)

/**
 * HTTP router for the local native media & GPU bridge (`127.0.0.1:3175`).
 * Every media/render endpoint passes through [DeviceCapabilityStore.check].
 */
class DeviceBridgeRouter(
    private val context: Context,
    private val port: Int = DEFAULT_PORT,
    private val tokenFileLabelProvider: () -> String = { DeviceBridgeController.GUEST_TOKEN_FILE },
    private val auditLog: DeviceAuditLog? = null,
) {
    private val store: DeviceCapabilityStore = DeviceCapabilityStore.get(context)

    fun route(request: BridgeHttpRequest): BridgeHttpResponse {
        val path = request.path
        val params = request.json()
        val reqCwd = optNullableString(params, "cwd")
        return try {
            MediaPathResolver.withRequestCwd(context, reqCwd) {
                routeInternal(path, params)
            }
        } catch (error: DeviceActionException) {
            BridgeHttpResponse.denial(error.denial)
        } catch (error: Exception) {
            BridgeHttpResponse.denial(
                DeviceDenial(
                    code = DeviceDenial.ERROR,
                    reason = "${error::class.java.simpleName}: ${error.message ?: "内部错误"}",
                ),
            )
        }
    }

    private fun routeInternal(path: String, params: JSONObject): BridgeHttpResponse {
        return when (path) {
            "/app/health" -> BridgeHttpResponse.okRaw(health())
            "/app/capabilities" -> BridgeHttpResponse.okRaw(JSONObject().put("capabilities", capabilityArray()))
            "/app/audit" -> BridgeHttpResponse.okRaw(audit(params.optInt("lines", 100)))

            // --- MediaLibrary (MediaStore + Media3 Inspector + FrameExtractor + ExifInterface + XMP) ---
            "/app/media/list" -> withCapability(DeviceCapability.MediaLibrary) {
                MediaLibraryEngine.list(
                    context = context,
                    type = optNullableString(params, "type") ?: "all",
                    query = optNullableString(params, "query"),
                    album = optNullableString(params, "album"),
                    limit = params.optInt("limit", 40),
                    offset = params.optInt("offset", 0),
                    sortBy = optNullableString(params, "sortBy") ?: "dateModified",
                    sortOrder = optNullableString(params, "sortOrder") ?: "desc",
                    minDurationMs = optNullableLong(params, "minDurationMs"),
                    maxDurationMs = optNullableLong(params, "maxDurationMs"),
                    minWidth = optNullableInt(params, "minWidth"),
                    afterSec = optNullableLong(params, "afterSec"),
                    beforeSec = optNullableLong(params, "beforeSec"),
                    favoriteOnly = params.optBoolean("favoriteOnly", false),
                    sinceGeneration = optNullableLong(params, "sinceGeneration"),
                    volume = optNullableString(params, "volume"),
                )
            }
            "/app/media/browse" -> withCapability(DeviceCapability.MediaLibrary) {
                MediaLibraryEngine.browse(
                    context = context,
                    type = optNullableString(params, "type") ?: "all",
                    query = optNullableString(params, "query"),
                    album = optNullableString(params, "album"),
                    limit = params.optInt("limit", 16),
                    offset = params.optInt("offset", 0),
                    sortBy = optNullableString(params, "sortBy") ?: "dateModified",
                    sortOrder = optNullableString(params, "sortOrder") ?: "desc",
                    minDurationMs = optNullableLong(params, "minDurationMs"),
                    maxDurationMs = optNullableLong(params, "maxDurationMs"),
                    minWidth = optNullableInt(params, "minWidth"),
                    afterSec = optNullableLong(params, "afterSec"),
                    beforeSec = optNullableLong(params, "beforeSec"),
                    favoriteOnly = params.optBoolean("favoriteOnly", false),
                    sinceGeneration = optNullableLong(params, "sinceGeneration"),
                    volume = optNullableString(params, "volume"),
                    columns = if (params.has("columns") && !params.isNull("columns")) params.optInt("columns", 0) else 0,
                    tileWidth = params.optInt("tileWidth", 240),
                    showTimestamps = params.optBoolean("showTimestamps", true),
                    format = optNullableString(params, "format") ?: "jpg",
                    quality = params.optInt("quality", 85),
                    outputPath = optNullableString(params, "outputPath"),
                )
            }
            "/app/media/thumbnail" -> withCapability(DeviceCapability.MediaLibrary) {
                val sourcesArr = params.optJSONArray("sources")
                val sourcesList = ArrayList<String>()
                if (sourcesArr != null) {
                    for (i in 0 until sourcesArr.length()) {
                        if (!sourcesArr.isNull(i)) {
                            val s = sourcesArr.optString(i, "").trim()
                            if (s.isNotEmpty()) sourcesList.add(s)
                        }
                    }
                }
                if (sourcesList.isEmpty()) {
                    val single = resolveMediaSourceParam(params)
                    if (single.isNotEmpty()) sourcesList.add(single)
                }
                MediaLibraryEngine.extractThumbnails(
                    context = context,
                    sources = sourcesList,
                    maxWidth = params.optInt("maxWidth", params.optInt("tileWidth", 320)),
                    format = optNullableString(params, "format") ?: "jpg",
                    quality = params.optInt("quality", 85),
                    outputDir = optNullableString(params, "outputDir"),
                )
            }
            "/app/media/stats" -> withCapability(DeviceCapability.MediaLibrary) {
                MediaLibraryEngine.stats(
                    context = context,
                    volume = optNullableString(params, "volume"),
                )
            }
            "/app/media/albums" -> withCapability(DeviceCapability.MediaLibrary) {
                MediaLibraryEngine.listAlbums(
                    context = context,
                    type = optNullableString(params, "type") ?: "all",
                    volume = optNullableString(params, "volume"),
                )
            }
            "/app/media/inspect" -> withCapability(DeviceCapability.MediaLibrary) {
                val project = optNullableString(params, "project")
                val sourcesArr = params.optJSONArray("sources")
                val sourcesList = ArrayList<String>()
                if (sourcesArr != null) {
                    for (i in 0 until sourcesArr.length()) {
                        if (!sourcesArr.isNull(i)) {
                            val s = sourcesArr.optString(i, "").trim()
                            if (s.isNotEmpty()) sourcesList.add(s)
                        }
                    }
                }
                val compact = params.optBoolean("compact", false)
                if (sourcesList.isNotEmpty()) {
                    MediaLibraryEngine.inspectBatch(context, sourcesList, projectPath = project, compact = compact)
                } else {
                    MediaLibraryEngine.inspect(context, resolveMediaSourceParam(params), projectPath = project)
                }
            }
            "/app/media/exif" -> withCapability(DeviceCapability.MediaLibrary) {
                MediaLibraryEngine.editExif(
                    context = context,
                    source = resolveMediaSourceParam(params),
                    stripAll = params.optBoolean("stripAll", false),
                    tags = params.optJSONObject("tags"),
                    outputPath = optNullableString(params, "outputPath") ?: optNullableString(params, "destPath"),
                    inPlace = params.optBoolean("inPlace", false),
                )
            }
            "/app/media/frames" -> withCapability(DeviceCapability.MediaLibrary) {
                val tsJson = params.optJSONArray("timestampsMs")
                val timestamps = ArrayList<Long>()
                if (tsJson != null) {
                    for (i in 0 until tsJson.length()) {
                        timestamps.add(tsJson.optLong(i, 0L))
                    }
                }
                val sourcesArr = params.optJSONArray("sources")
                val sourcesList = ArrayList<String>()
                if (sourcesArr != null) {
                    for (i in 0 until sourcesArr.length()) {
                        if (!sourcesArr.isNull(i)) {
                            val s = sourcesArr.optString(i, "").trim()
                            if (s.isNotEmpty()) sourcesList.add(s)
                        }
                    }
                }
                val itemsArr = params.optJSONArray("items")
                val frameItems = ArrayList<MediaLibraryEngine.FrameExtractItem>()
                if (itemsArr != null) {
                    for (i in 0 until itemsArr.length()) {
                        val obj = itemsArr.optJSONObject(i) ?: continue
                        val src = resolveMediaSourceParam(obj)
                        if (src.isEmpty()) continue
                        val itemTs = ArrayList<Long>()
                        val itemTsArr = obj.optJSONArray("timestampsMs")
                        if (itemTsArr != null) {
                            for (j in 0 until itemTsArr.length()) itemTs.add(itemTsArr.optLong(j, 0L))
                        } else if (obj.has("timestampMs") && !obj.isNull("timestampMs")) {
                            itemTs.add(obj.optLong("timestampMs", 0L))
                        }
                        frameItems.add(
                            MediaLibraryEngine.FrameExtractItem(
                                source = src,
                                timestampsMs = if (itemTs.isNotEmpty()) itemTs else timestamps,
                                intervalMs = obj.optLong("intervalMs", params.optLong("intervalMs", 0L)),
                                exact = if (obj.has("exact") && !obj.isNull("exact")) obj.optBoolean("exact", false) else null,
                                maxWidth = if (obj.has("maxWidth") && !obj.isNull("maxWidth")) obj.optInt("maxWidth", 720) else null,
                                format = optNullableString(obj, "format"),
                                quality = if (obj.has("quality") && !obj.isNull("quality")) obj.optInt("quality", 86) else null,
                                thumbnail = if (obj.has("thumbnail") && !obj.isNull("thumbnail")) obj.optBoolean("thumbnail", false) else null,
                            ),
                        )
                    }
                }
                val intervalMs = params.optLong("intervalMs", 0L)
                val exact = if (params.has("exact") && !params.isNull("exact")) {
                    params.optBoolean("exact", false)
                } else {
                    intervalMs > 0L || timestamps.size > 1 || frameItems.any { it.intervalMs > 0L || it.timestampsMs.size > 1 }
                }
                val maxWidth = params.optInt("maxWidth", 720)
                val outputDir = optNullableString(params, "outputDir")
                val format = optNullableString(params, "format") ?: "jpg"
                val quality = if (params.has("quality") && !params.isNull("quality")) params.optInt("quality", 86) else null
                val thumbnail = params.optBoolean("thumbnail", false)
                val strictTimestamps = params.optBoolean("strictTimestamps", false)
                val failOnMissing = params.optBoolean("failOnMissing", false)
                val async = params.optBoolean("async", false)
                if (frameItems.isNotEmpty()) {
                    if (async) {
                        MediaLibraryEngine.startExtractFramesItemsJob(
                            context = context,
                            items = frameItems,
                            defaultExact = exact,
                            defaultMaxWidth = maxWidth,
                            outputDir = outputDir,
                            defaultFormat = format,
                            defaultQuality = quality,
                            defaultThumbnail = thumbnail,
                            strictTimestamps = strictTimestamps,
                            failOnMissing = failOnMissing,
                        )
                    } else {
                        MediaLibraryEngine.extractFramesItems(
                            context = context,
                            items = frameItems,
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
                } else if (sourcesList.isNotEmpty()) {
                    if (async) {
                        MediaLibraryEngine.startExtractFramesBatchJob(
                            context = context,
                            sources = sourcesList,
                            timestampsMs = timestamps,
                            intervalMs = intervalMs,
                            exact = exact,
                            maxWidth = maxWidth,
                            outputDir = outputDir,
                            format = format,
                            quality = quality,
                            thumbnail = thumbnail,
                            strictTimestamps = strictTimestamps,
                            failOnMissing = failOnMissing,
                        )
                    } else {
                        MediaLibraryEngine.extractFramesBatch(
                            context = context,
                            sources = sourcesList,
                            timestampsMs = timestamps,
                            intervalMs = intervalMs,
                            exact = exact,
                            maxWidth = maxWidth,
                            outputDir = outputDir,
                            format = format,
                            quality = quality,
                            thumbnail = thumbnail,
                            strictTimestamps = strictTimestamps,
                            failOnMissing = failOnMissing,
                        )
                    }
                } else {
                    val source = resolveMediaSourceParam(params)
                    if (async) {
                        MediaLibraryEngine.startExtractFramesJob(
                            context = context,
                            source = source,
                            timestampsMs = timestamps,
                            intervalMs = intervalMs,
                            exact = exact,
                            maxWidth = maxWidth,
                            outputDir = outputDir,
                            format = format,
                            quality = quality,
                            thumbnail = thumbnail,
                            strictTimestamps = strictTimestamps,
                            failOnMissing = failOnMissing,
                        )
                    } else {
                        MediaLibraryEngine.extractFrames(
                            context = context,
                            source = source,
                            timestampsMs = timestamps,
                            intervalMs = intervalMs,
                            exact = exact,
                            maxWidth = maxWidth,
                            outputDir = outputDir,
                            format = format,
                            quality = quality,
                            thumbnail = thumbnail,
                            strictTimestamps = strictTimestamps,
                            failOnMissing = failOnMissing,
                        )
                    }
                }
            }
            "/app/media/strip" -> withCapability(DeviceCapability.MediaLibrary) {
                val tsArr = params.optJSONArray("timestampsMs")
                val tsList = ArrayList<Long>()
                if (tsArr != null) {
                    for (i in 0 until tsArr.length()) tsList.add(tsArr.optLong(i, 0L))
                }
                app.pi.bridge.media.MediaAnalyzerEngine.generateTimelineStrip(
                    context = context,
                    source = resolveMediaSourceParam(params),
                    buckets = params.optInt("buckets", 12),
                    timestampsMs = tsList,
                    beatAligned = params.optBoolean("beatAligned", false),
                    tileWidth = params.optInt("tileWidth", 240),
                    columns = if (params.has("columns") && !params.isNull("columns")) params.optInt("columns", 0) else 0,
                    showTimestamps = params.optBoolean("showTimestamps", true),
                    measureLuma = params.optBoolean("measureLuma", false),
                    exact = params.optBoolean("exact", false),
                    format = optNullableString(params, "format") ?: "jpg",
                    quality = params.optInt("quality", 88),
                    outputPath = optNullableString(params, "outputPath"),
                    outputDir = optNullableString(params, "outputDir"),
                )
            }
            "/app/media/analyze" -> withCapability(DeviceCapability.MediaLibrary) {
                val incArr = params.optJSONArray("include")
                val include = if (incArr != null && incArr.length() > 0) {
                    val s = LinkedHashSet<String>()
                    for (i in 0 until incArr.length()) {
                        if (!incArr.isNull(i)) {
                            val v = incArr.optString(i, "").trim().lowercase()
                            if (v.isNotEmpty()) s.add(v)
                        }
                    }
                    s
                } else {
                    setOf("inspect", "strip", "scene_cuts", "audio")
                }
                app.pi.bridge.media.MediaAnalyzerEngine.analyzeVideoUnified(
                    context = context,
                    source = resolveMediaSourceParam(params),
                    include = include,
                    buckets = params.optInt("buckets", 12),
                    tileWidth = params.optInt("tileWidth", 240),
                    columns = if (params.has("columns") && !params.isNull("columns")) params.optInt("columns", 0) else 0,
                    showTimestamps = params.optBoolean("showTimestamps", true),
                    threshold = params.optDouble("threshold", 0.36),
                    minShotDurationMs = params.optLong("minShotDurationMs", 800L),
                    maxSamples = params.optInt("maxSamples", 180),
                    computeBeats = params.optBoolean("computeBeats", true),
                    speechDetectionMode = optNullableString(params, "speechDetectionMode") ?: "auto",
                    format = optNullableString(params, "format") ?: "jpg",
                    quality = params.optInt("quality", 86),
                    outputPath = optNullableString(params, "outputPath"),
                )
            }
            "/app/media/import" -> withCapability(DeviceCapability.MediaLibrary) {
                MediaLibraryEngine.importToWorkspace(
                    context = context,
                    sourceUri = resolveMediaSourceParam(params),
                    destPath = optNullableString(params, "destPath") ?: optNullableString(params, "outputPath"),
                    outputDir = optNullableString(params, "outputDir"),
                    displayName = optNullableString(params, "displayName"),
                    album = optNullableString(params, "album"),
                )
            }
            "/app/media/save" -> withCapability(DeviceCapability.MediaLibrary) {
                val rawDest = optNullableString(params, "destPath") ?: optNullableString(params, "outputPath")
                val destName = rawDest?.let { p -> java.io.File(p).name.takeIf { it.isNotBlank() } }
                val explicitDisplayName = optNullableString(params, "displayName")
                    ?: optNullableString(params, "fileName")
                    ?: optNullableString(params, "name")
                    ?: destName
                val explicitAlbum = optNullableString(params, "album") ?: rawDest?.let { p ->
                    val parent = java.io.File(p).parent?.trim('/')
                    if (!parent.isNullOrBlank() && !p.startsWith("/") && !parent.contains("..")) {
                        parent.substringAfterLast('/')
                    } else {
                        null
                    }
                }
                val src = resolveMediaSourceParam(params)
                val overwrite = !params.has("overwrite") || params.isNull("overwrite") || params.optBoolean("overwrite", true)
                val res = if (params.optBoolean("async", false)) {
                    MediaLibraryEngine.startSaveToGalleryJob(
                        context = context,
                        sourcePath = src,
                        displayName = explicitDisplayName,
                        album = explicitAlbum,
                        overwrite = overwrite,
                    )
                } else {
                    MediaLibraryEngine.saveToGallery(
                        context = context,
                        sourcePath = src,
                        displayName = explicitDisplayName,
                        album = explicitAlbum,
                        overwrite = overwrite,
                    )
                }
                if (!rawDest.isNullOrBlank() && rawDest.startsWith("/")) {
                    val warnings = res.optJSONArray("warnings") ?: JSONArray()
                    warnings.put(
                        "Android 相册保存受 Scoped Storage 限制，已忽略绝对路径 destPath='$rawDest'，实际写入系统相册（location=${res.optString("location", "")}，path=${res.optString("path", "")}）。",
                    )
                    res.put("warnings", warnings)
                }
                res
            }
            "/app/media/analyze_audio" -> withCapability(DeviceCapability.MediaLibrary) {
                val sourcesArr = params.optJSONArray("sources")
                val sourcesList = ArrayList<String>()
                if (sourcesArr != null) {
                    for (i in 0 until sourcesArr.length()) {
                        if (!sourcesArr.isNull(i)) {
                            val s = sourcesArr.optString(i, "").trim()
                            if (s.isNotEmpty()) sourcesList.add(s)
                        }
                    }
                }
                // Default to compact summary to prevent flooding agent context with thousands of raw timestamps;
                // requesting maxBeats / includeBeats only opts into beats without turning off summary mode or
                // dumping unrelated onsets/waveform arrays.
                val summary = if (params.has("summary") && !params.isNull("summary")) {
                    params.optBoolean("summary", true)
                } else {
                    true
                }
                val maxBeats = if (params.has("maxBeats") && !params.isNull("maxBeats")) params.optInt("maxBeats", 0) else null
                val maxOnsets = if (params.has("maxOnsets") && !params.isNull("maxOnsets")) params.optInt("maxOnsets", 0) else null
                val maxTimelinePoints = if (params.has("maxTimelinePoints") && !params.isNull("maxTimelinePoints")) {
                    params.optInt("maxTimelinePoints", 120)
                } else {
                    null
                }
                val includeBeats = when {
                    params.has("includeBeats") && !params.isNull("includeBeats") -> params.optBoolean("includeBeats", !summary)
                    maxBeats != null -> true
                    else -> !summary
                }
                val includeOnsets = when {
                    params.has("includeOnsets") && !params.isNull("includeOnsets") -> params.optBoolean("includeOnsets", !summary)
                    maxOnsets != null -> true
                    else -> !summary
                }
                val includeWaveform = if (params.has("includeWaveform") && !params.isNull("includeWaveform")) {
                    params.optBoolean("includeWaveform", !summary)
                } else {
                    !summary
                }
                val startMs = if (params.has("startMs") && !params.isNull("startMs")) params.optLong("startMs", -1L) else -1L
                val endMs = if (params.has("endMs") && !params.isNull("endMs")) params.optLong("endMs", -1L) else -1L
                val speechDetectionMode = optNullableString(params, "speechDetectionMode") ?: "auto"
                val silenceThresholdDb = params.optDouble("silenceThresholdDb", -38.0)
                val minSilenceMs = params.optLong("minSilenceMs", 350L)
                val paddingMs = params.optLong("paddingMs", 60L)
                val waveformBuckets = params.optInt("waveformBuckets", 96)
                val computeBeats = params.optBoolean("computeBeats", true)
                val includeTimeline = params.optBoolean("timeline", false) ||
                    params.optBoolean("includeTimeline", false) ||
                    params.optBoolean("audioScan", false)

                if (sourcesList.isNotEmpty()) {
                    app.pi.bridge.media.MediaAnalyzerEngine.analyzeAudioBatch(
                        context = context,
                        sources = sourcesList,
                        startMs = startMs,
                        endMs = endMs,
                        silenceThresholdDb = silenceThresholdDb,
                        minSilenceMs = minSilenceMs,
                        paddingMs = paddingMs,
                        waveformBuckets = waveformBuckets,
                        computeBeats = computeBeats,
                        speechDetectionMode = speechDetectionMode,
                        summary = summary,
                        maxBeats = maxBeats,
                        maxOnsets = maxOnsets,
                        includeBeats = includeBeats,
                        includeOnsets = includeOnsets,
                        includeWaveform = includeWaveform,
                        includeTimeline = includeTimeline,
                        maxTimelinePoints = maxTimelinePoints,
                    )
                } else {
                    val source = resolveMediaSourceParam(params)
                    val report = app.pi.bridge.media.MediaAnalyzerEngine.analyzeAudio(
                        context = context,
                        source = source,
                        startMs = startMs,
                        endMs = endMs,
                        silenceThresholdDb = silenceThresholdDb,
                        minSilenceMs = minSilenceMs,
                        paddingMs = paddingMs,
                        waveformBuckets = waveformBuckets,
                        computeBeats = computeBeats,
                        speechDetectionMode = speechDetectionMode,
                    )
                    val out = report.toJson(
                        summary = summary,
                        maxBeats = maxBeats,
                        maxOnsets = maxOnsets,
                        includeBeats = includeBeats,
                        includeOnsets = includeOnsets,
                        includeWaveform = includeWaveform,
                        includeTimeline = includeTimeline,
                        maxTimelinePoints = maxTimelinePoints,
                    ).put("source", source)
                    if (startMs >= 0L) {
                        out.put("startMs", startMs)
                        out.put("windowOffsetMs", startMs)
                    }
                    if (endMs > 0L) out.put("endMs", endMs)
                    out
                }
            }
            "/app/media/scan" -> withCapability(DeviceCapability.MediaLibrary) {
                val rawStep = params.opt("stepMs")
                val stepMs = when {
                    rawStep is String && rawStep.equals("everyFrame", ignoreCase = true) -> 0L
                    rawStep is Number -> rawStep.toLong().coerceAtLeast(0L)
                    else -> 33L
                }
                val detArr = params.optJSONArray("detectors")
                val detectors = if (detArr != null) {
                    val s = LinkedHashSet<String>()
                    for (i in 0 until detArr.length()) {
                        if (detArr.isNull(i)) continue
                        val v = detArr.optString(i, "").trim().lowercase()
                        if (v.isNotEmpty()) s.add(v)
                    }
                    s
                } else {
                    setOf("black", "freeze", "scene")
                }
                val maxW = if (params.has("maxWidth") && !params.isNull("maxWidth")) {
                    params.optInt("maxWidth", 480)
                } else {
                    480
                }
                app.pi.bridge.media.MediaAnalyzerEngine.scanVideo(
                    context = context,
                    source = resolveMediaSourceParam(params),
                    stepMs = stepMs,
                    regionSpec = params.opt("region"),
                    maxWidth = maxW,
                    detectors = detectors,
                    zThreshold = params.optDouble("zThreshold", 3.5),
                    startMs = if (params.has("startMs") && !params.isNull("startMs")) params.optLong("startMs", -1L) else -1L,
                    endMs = if (params.has("endMs") && !params.isNull("endMs")) params.optLong("endMs", -1L) else -1L,
                    darkThreshold = params.optInt("darkThreshold", 16),
                    brightThreshold = params.optInt("brightThreshold", 240),
                    blackLumaThreshold = params.optDouble("blackLumaThreshold", 12.0),
                    minBlackMs = params.optLong("minBlackMs", 250L),
                    freezeDiffThreshold = params.optDouble("freezeDiffThreshold", 0.8),
                    minFreezeMs = params.optLong("minFreezeMs", 400L),
                    sceneDiffThreshold = params.optDouble("sceneDiffThreshold", 18.0),
                    minShotMs = params.optLong("minShotMs", 500L),
                    maxSamples = params.optInt("maxSamples", 180),
                )
            }
            "/app/media/contact_sheet" -> withCapability(DeviceCapability.MediaLibrary) {
                val sourcesArr = params.optJSONArray("sources")
                val sourcesList = ArrayList<String>()
                if (sourcesArr != null) {
                    for (i in 0 until sourcesArr.length()) {
                        if (!sourcesArr.isNull(i)) {
                            val s = sourcesArr.optString(i, "").trim()
                            if (s.isNotEmpty()) sourcesList.add(s)
                        }
                    }
                }
                val showTimestamps = params.optBoolean("showTimestamps", true)
                if (sourcesList.isNotEmpty()) {
                    app.pi.bridge.media.MediaAnalyzerEngine.generateBatchContactSheet(
                        context = context,
                        sources = sourcesList,
                        framesPerSource = params.optInt("framesPerSource", 1),
                        columns = if (params.has("columns") && !params.isNull("columns")) params.optInt("columns", 0) else 0,
                        tileWidth = params.optInt("tileWidth", 240),
                        showTimestamps = showTimestamps,
                        format = optNullableString(params, "format") ?: "jpg",
                        quality = params.optInt("quality", 86),
                        outputPath = optNullableString(params, "outputPath"),
                    )
                } else {
                    val tsArr = params.optJSONArray("timestampsMs")
                    val tsList = ArrayList<Long>()
                    if (tsArr != null) {
                        for (i in 0 until tsArr.length()) tsList.add(tsArr.optLong(i, 0L))
                    }
                    val requestedFrames = params.optInt("framesPerSource", 0).coerceAtLeast(0)
                    val hasExplicitCols = params.has("columns") && !params.isNull("columns")
                    val hasExplicitRows = params.has("rows") && !params.isNull("rows")
                    val cols = when {
                        hasExplicitCols -> params.optInt("columns", 4)
                        requestedFrames > 0 -> app.pi.bridge.media.MediaAnalyzerEngine.computeBalancedStripColumns(requestedFrames)
                        else -> 4
                    }
                    val rows = when {
                        hasExplicitRows -> params.optInt("rows", 4)
                        requestedFrames > 0 -> kotlin.math.ceil(requestedFrames.toDouble() / cols.coerceAtLeast(1).toDouble()).toInt().coerceAtLeast(1)
                        else -> 4
                    }
                    app.pi.bridge.media.MediaAnalyzerEngine.generateContactSheet(
                        context = context,
                        source = resolveMediaSourceParam(params),
                        columns = cols,
                        rows = rows,
                        tileWidth = params.optInt("tileWidth", 320),
                        startMs = params.optLong("startMs", 0L),
                        endMs = params.optLong("endMs", -1L),
                        timestampsMs = tsList,
                        showTimestamps = showTimestamps,
                        exact = if (params.has("exact") && !params.isNull("exact")) params.optBoolean("exact", false) else false,
                        format = optNullableString(params, "format") ?: "jpg",
                        quality = params.optInt("quality", 86),
                        outputPath = optNullableString(params, "outputPath"),
                        frameCount = requestedFrames,
                    )
                }
            }
            "/app/media/scene_cuts" -> withCapability(DeviceCapability.MediaLibrary) {
                app.pi.bridge.media.MediaAnalyzerEngine.detectSceneCuts(
                    context = context,
                    source = resolveMediaSourceParam(params),
                    sampleIntervalMs = params.optLong("sampleIntervalMs", 0L),
                    threshold = params.optDouble("threshold", 0.36),
                    minShotDurationMs = params.optLong("minShotDurationMs", 800L),
                    maxSamples = params.optInt("maxSamples", 180),
                    generateSheet = params.optBoolean("contactSheet", false),
                    showTimestamps = params.optBoolean("showTimestamps", true),
                    exact = if (params.has("exact") && !params.isNull("exact")) params.optBoolean("exact", false) else null,
                    columns = if (params.has("columns") && !params.isNull("columns")) params.optInt("columns", 0) else 0,
                    tileWidth = params.optInt("tileWidth", 320),
                    format = optNullableString(params, "format") ?: "jpg",
                    quality = params.optInt("quality", 86),
                    outputPath = optNullableString(params, "outputPath"),
                )
            }

            // --- Studio Engine (3-Tier Media3 Hardware Pipeline + Zero-Copy HyperFrames WebView OES) ---
            "/app/studio/check", "/app/render/check" -> withStudioCapability {
                app.pi.bridge.studio.PiStudioEngine.check(context, params)
            }
            "/app/studio/still", "/app/render/still" -> withStudioCapability {
                app.pi.bridge.studio.PiStudioEngine.still(context, params)
            }
            "/app/studio/preview", "/app/render/preview" -> withStudioCapability {
                app.pi.bridge.studio.PiStudioEngine.startRender(context, params, previewMode = true)
            }
            "/app/studio/render", "/app/render/video", "/app/video/compose" -> withStudioCapability {
                app.pi.bridge.studio.PiStudioEngine.startRender(context, params, previewMode = false)
            }
            "/app/studio/pdf" -> withStudioCapability {
                app.pi.bridge.studio.PiStudioEngine.pdf(context, params)
            }
            "/app/studio/cache_clear" -> withStudioCapability {
                app.pi.bridge.studio.PiStudioEngine.clearCache(context)
            }

                // --- Headless Browser Sessions (WebView + ProfileStore + WebMessageListener) ---
                "/app/browser/open" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.open(context, params)
                }
                "/app/browser/snapshot" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.snapshot(params)
                }
                "/app/browser/eval" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.eval(params)
                }
                "/app/browser/click" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.click(params)
                }
                "/app/browser/hover" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.hover(params)
                }
                "/app/browser/check" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.checkUncheck(params, wantChecked = true)
                }
                "/app/browser/uncheck" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.checkUncheck(params, wantChecked = false)
                }
                "/app/browser/type" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.type(params)
                }
                "/app/browser/select" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.select(params)
                }
                "/app/browser/press_key" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.pressKey(params)
                }
                "/app/browser/wait" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.wait(params)
                }
                "/app/browser/back" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.navigateHistory(params, "back")
                }
                "/app/browser/forward" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.navigateHistory(params, "forward")
                }
                "/app/browser/reload" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.navigateHistory(params, "reload")
                }
                "/app/browser/scroll" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.scroll(params)
                }
                "/app/browser/extract" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.extract(params)
                }
                "/app/browser/screenshot" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.screenshot(context, params)
                }
                "/app/browser/pdf" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.pdf(context, params)
                }
                "/app/browser/network" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.network(params)
                }
                "/app/browser/cookies" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.cookies(params)
                }
                "/app/browser/download" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.download(context, params)
                }
                "/app/browser/downloads" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.downloads(context, params)
                }
                "/app/browser/upload" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.upload(context, params)
                }
                "/app/browser/drag" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.drag(params)
                }
                "/app/browser/fill_form" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.fillForm(params)
                }
                "/app/browser/handle_dialog" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.handleDialog(params)
                }
                "/app/browser/storage" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.storage(params)
                }
                "/app/browser/state" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.state(context, params)
                }
                "/app/browser/route" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.route(params)
                }
                "/app/browser/console" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.console(params)
                }
                "/app/browser/offline" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.offline(params)
                }
                "/app/browser/batch" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.batch(context, params)
                }
                "/app/browser/tab" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.tab(context, params)
                }
                "/app/browser/close" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.close(params)
                }
                "/app/browser/sessions" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.listSessions()
                }
                "/app/browser/request_user" -> withCapability(DeviceCapability.GpuRenderer) {
                    HeadlessBrowserEngine.requestUser(context, params)
                }
                "/app/browser/freeze" -> {
                    val frozen = HeadlessBrowserEngine.freezeAllHeadlessSessions()
                    BridgeHttpResponse.okRaw(JSONObject().put("frozen", frozen))
                }
                "/app/browser/session_switch" -> {
                    val closed = HeadlessBrowserEngine.onChatSessionSwitched()
                    BridgeHttpResponse.okRaw(JSONObject().put("closed", closed))
                }
                "/app/browser/close_all" -> {
                    val closed = HeadlessBrowserEngine.closeAllSessions()
                    BridgeHttpResponse.okRaw(JSONObject().put("closed", closed))
                }

                // --- Shizuku Official UserService (uid=2000 / root) ---
                "/app/shizuku/status" -> BridgeHttpResponse.okRaw(DeviceShizuku.status(context))
                "/app/shizuku/exec" -> withCapability(DeviceCapability.ShizukuShell) {
                    val command = optNullableString(params, "command").orEmpty()
                    if (command.isEmpty()) {
                        throw DeviceActionException(
                            DeviceDenial(DeviceDenial.BAD_REQUEST, "shizuku/exec 缺少必填参数 command"),
                        )
                    }
                    val cwd = optNullableString(params, "cwd")
                    val stdin = if (params.has("stdin") && !params.isNull("stdin")) params.optString("stdin") else null
                    val env = params.optJSONObject("env")
                    val timeoutMs = params.optInt("timeoutMs", 30_000)
                    val maxOutputBytes = params.optInt("maxOutputBytes", 512 * 1024)
                    val async = params.optBoolean("async", false)
                    if (async || timeoutMs > 30_000) {
                        DeviceShizuku.startExecJob(context, command, cwd, stdin, env, timeoutMs, maxOutputBytes)
                    } else {
                        DeviceShizuku.execSync(context, command, cwd, stdin, env, timeoutMs, maxOutputBytes)
                    }
                }
                "/app/shizuku/packages" -> withCapability(DeviceCapability.ShizukuShell) {
                    DeviceShizuku.queryPackages(
                        context = context,
                        filter = optNullableString(params, "filter"),
                        includeSystem = params.optBoolean("includeSystem", false),
                        limit = params.optInt("limit", 100),
                    )
                }
                "/app/shizuku/prop" -> withCapability(DeviceCapability.ShizukuShell) {
                    val key = optNullableString(params, "key").orEmpty()
                    val value = if (params.has("value") && !params.isNull("value")) params.optString("value") else null
                    DeviceShizuku.systemProp(context, key, value)
                }
                "/app/shizuku/settings" -> withCapability(DeviceCapability.ShizukuShell) {
                    DeviceShizuku.settings(
                        context = context,
                        op = optNullableString(params, "op"),
                        namespace = optNullableString(params, "namespace"),
                        key = optNullableString(params, "key"),
                        value = if (params.has("value") && !params.isNull("value")) params.optString("value") else null,
                        filter = optNullableString(params, "filter"),
                        limit = params.optInt("limit", 100),
                    )
                }
                "/app/shizuku/appops" -> withCapability(DeviceCapability.ShizukuShell) {
                    DeviceShizuku.appOps(
                        context = context,
                        op = optNullableString(params, "op"),
                        packageName = optNullableString(params, "packageName"),
                        appOp = optNullableString(params, "appOp"),
                        mode = optNullableString(params, "mode"),
                    )
                }
                "/app/shizuku/permission" -> withCapability(DeviceCapability.ShizukuShell) {
                    DeviceShizuku.permission(
                        context = context,
                        op = optNullableString(params, "op"),
                        packageName = optNullableString(params, "packageName"),
                        permissionName = optNullableString(params, "permission"),
                    )
                }
                "/app/shizuku/services" -> withCapability(DeviceCapability.ShizukuShell) {
                    DeviceShizuku.systemServices(
                        context = context,
                        serviceName = optNullableString(params, "service"),
                        filter = optNullableString(params, "filter"),
                        limit = params.optInt("limit", 100),
                    )
                }
                "/app/shizuku/rebind" -> {
                    BridgeHttpResponse.okRaw(DeviceShizuku.rebind(context))
                }
                "/app/shizuku/unbind" -> {
                    DeviceShizuku.unbindIfBound(context)
                    BridgeHttpResponse.okRaw(JSONObject().put("unbound", true))
                }

                // --- Async Job Tracking ---
                "/app/jobs" -> BridgeHttpResponse.okRaw(
                    JSONObject().put("jobs", MediaJobManager.list(params.optInt("limit", 20))),
                )
                "/app/jobs/status" -> {
                    val jobId = optNullableString(params, "jobId").orEmpty()
                    if (jobId.isEmpty()) {
                        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "缺少 jobId 参数。"))
                    }
                    val job = MediaJobManager.get(jobId)
                        ?: throw DeviceActionException(DeviceDenial(DeviceDenial.NOT_FOUND, "找不到任务：$jobId"))
                    BridgeHttpResponse.okRaw(job.toJson())
                }
                "/app/jobs/cancel" -> {
                    val jobId = optNullableString(params, "jobId").orEmpty()
                    if (jobId.isEmpty()) {
                        throw DeviceActionException(DeviceDenial(DeviceDenial.BAD_REQUEST, "缺少 jobId 参数。"))
                    }
                    BridgeHttpResponse.okRaw(MediaJobManager.cancel(jobId))
                }

            else -> BridgeHttpResponse.denial(
                DeviceDenial(DeviceDenial.NOT_FOUND, "未知端点：$path"),
            )
        }
    }

    private fun withCapability(
        capability: DeviceCapability,
        block: () -> JSONObject,
    ): BridgeHttpResponse {
        store.check(capability)?.let { denial ->
            return BridgeHttpResponse.denial(denial, capability)
        }
        return BridgeHttpResponse.okRaw(block())
    }

    private fun withStudioCapability(block: () -> JSONObject): BridgeHttpResponse {
        val videoDenial = store.check(DeviceCapability.VideoEngine)
        if (videoDenial == null) return BridgeHttpResponse.okRaw(block())
        return BridgeHttpResponse.denial(videoDenial, DeviceCapability.VideoEngine)
    }

    private fun health(): JSONObject = JSONObject().apply {
        val activeTokenFile = runCatching {
            app.pi.runtime.PiPaths(
                filesDir = context.filesDir,
                nativeLibDir = java.io.File(context.applicationInfo.nativeLibraryDir),
            ).layout().guestBridgeFile
        }.getOrDefault(tokenFileLabelProvider())
        val liveWorkspace = MediaPathResolver.currentRequestCwd()
            ?.let { MediaPathResolver.toGuestPath(context, java.io.File(it)) }
            ?: runCatching { DeviceWorkspace.resolveGuestPath(context) }.getOrDefault(DeviceWorkspace.guestPath())
        put("ok", true)
        put("service", "pi-android-media-bridge")
        put("version", BRIDGE_VERSION)
        put("port", port)
        put("tokenFile", activeTokenFile)
        put("sdkInt", Build.VERSION.SDK_INT)
        put("agslSupported", store.supportsAgsl())
        put("mediaReadGranted", store.hasMediaReadPermission())
        put("mediaFullGranted", store.hasFullMediaReadPermission())
        put("shizuku", DeviceShizuku.status(context))
        put("workspace", liveWorkspace)
        put("capabilities", capabilityArray())
        DeviceBridgeController.lastUnpairedReport()?.let { put("lastUnpaired", it) }
    }

    private fun capabilityArray(): JSONArray = JSONArray().apply {
        for (state in store.states()) {
            put(
                JSONObject().apply {
                    put("id", state.capability.id)
                    put("title", state.capability.title)
                    put("summary", state.capability.summary)
                    put("enabled", state.enabled)
                    put("enabledForSession", state.enabledForSession)
                    put("usable", state.usable)
                    put("reason", state.reason ?: JSONObject.NULL)
                },
            )
        }
    }

    private fun audit(lines: Int): JSONObject = JSONObject().apply {
        val tail = auditLog?.tail(lines.coerceIn(1, 500)) ?: emptyList()
        put("count", tail.size)
        put("lines", JSONArray(tail))
    }

    companion object {
        const val DEFAULT_PORT = 3175
        const val BRIDGE_VERSION = 4

        val ENDPOINTS: List<String> = listOf(
            "/app/health",
            "/app/capabilities",
            "/app/audit",
            "/app/media/list",
            "/app/media/browse",
            "/app/media/thumbnail",
            "/app/media/stats",
            "/app/media/albums",
            "/app/media/inspect",
            "/app/media/exif",
            "/app/media/frames",
            "/app/media/strip",
            "/app/media/analyze",
            "/app/media/analyze_audio",
            "/app/media/contact_sheet",
            "/app/media/scene_cuts",
            "/app/media/scan",
            "/app/media/import",
            "/app/media/save",
            "/app/studio/check",
            "/app/studio/still",
            "/app/studio/preview",
            "/app/studio/render",
            "/app/studio/pdf",
            "/app/studio/cache_clear",
            "/app/render/check",
            "/app/render/still",
            "/app/render/preview",
            "/app/render/video",
            "/app/video/compose",
            "/app/browser/open",
            "/app/browser/snapshot",
            "/app/browser/eval",
            "/app/browser/click",
            "/app/browser/hover",
            "/app/browser/check",
            "/app/browser/uncheck",
            "/app/browser/type",
            "/app/browser/select",
            "/app/browser/press_key",
            "/app/browser/wait",
            "/app/browser/back",
            "/app/browser/forward",
            "/app/browser/reload",
            "/app/browser/scroll",
            "/app/browser/extract",
            "/app/browser/screenshot",
            "/app/browser/pdf",
            "/app/browser/network",
            "/app/browser/cookies",
            "/app/browser/download",
            "/app/browser/downloads",
            "/app/browser/upload",
            "/app/browser/drag",
            "/app/browser/fill_form",
            "/app/browser/handle_dialog",
            "/app/browser/storage",
            "/app/browser/state",
            "/app/browser/route",
            "/app/browser/console",
            "/app/browser/offline",
            "/app/browser/batch",
            "/app/browser/tab",
            "/app/browser/request_user",
            "/app/browser/close",
            "/app/browser/sessions",
            "/app/browser/freeze",
            "/app/browser/session_switch",
            "/app/browser/close_all",
            "/app/shizuku/status",
            "/app/shizuku/exec",
            "/app/shizuku/packages",
            "/app/shizuku/prop",
            "/app/shizuku/unbind",
            "/app/jobs",
            "/app/jobs/status",
            "/app/jobs/cancel",
        )

        internal fun optNullableString(obj: JSONObject, key: String): String? {
            if (!obj.has(key) || obj.isNull(key)) return null
            return obj.optString(key, "").trim().takeIf { it.isNotEmpty() }
        }

        internal fun optNullableLong(obj: JSONObject, key: String): Long? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val v = obj.opt(key)
            return when (v) {
                is Number -> v.toLong()
                is String -> v.trim().toLongOrNull()
                else -> null
            }
        }

        internal fun optNullableInt(obj: JSONObject, key: String): Int? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val v = obj.opt(key)
            return when (v) {
                is Number -> v.toInt()
                is String -> v.trim().toIntOrNull()
                else -> null
            }
        }

        /**
         * Unified input locator resolution across all `media_library` actions (`inspect`, `exif`,
         * `frames`, `import`, `save`), accepting `source`, `path`, or `uri` interchangeably.
         */
        internal fun resolveMediaSourceParam(params: JSONObject): String =
            resolveMediaSource(
                source = optNullableString(params, "source"),
                path = optNullableString(params, "path"),
                uri = optNullableString(params, "uri"),
            )

        internal fun resolveMediaSource(source: String?, path: String?, uri: String?): String =
            source?.trim().orEmpty()
                .ifEmpty { path?.trim().orEmpty() }
                .ifEmpty { uri?.trim().orEmpty() }
    }
}
