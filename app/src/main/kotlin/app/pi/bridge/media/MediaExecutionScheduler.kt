package app.pi.bridge.media

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.net.Uri
import app.pi.bridge.DeviceActionException
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.provider.MediaStore
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/**
 * Central native concurrency, hardware-instance, thermal-headroom, in-flight coalescing, and
 * memory-trimmer-aware LRU cache coordinator for `media_library`.
 *
 * Solves all 4 concurrency & scheduling pathologies observed under parallel AI tool calls:
 *  1. **No `THREAD_PRIORITY_BACKGROUND` little-core lock**: light queries run at `DEFAULT` (0),
 *     heavy media decode/DSP runs at `THREAD_PRIORITY_LESS_FAVORABLE` (+4) so threads remain
 *     eligible for big/mid SoC cores while yielding cleanly to the foreground Compose UI thread.
 *  2. **Process-wide `FrameExtractorInternal` FIFO serialization**: Media3's `FrameExtractor`
 *     shares ONE process-wide `ExoPlayer` singleton (`FrameExtractorInternal.getInstance()`).
 *     Holding [frameExtractorLock] for an entire video's frame batch eliminates cross-video
 *     `mediaItemChanged` prepare/flush ping-pong thrashing.
 *  3. **Dual independent `Transformer` analyzer loopers + bounded HW video concurrency (1..2)**:
 *     video and audio `ExperimentalAnalyzerModeFactory` pipelines never block each other on one
 *     global `HandlerThread`, while concurrent heavy video decodes are dynamically throttled
 *     to 1 slot when device codec capacity is tight or `PowerManager.getThermalHeadroom()` rises.
 *  4. **In-flight deduplication + fingerprint-keyed LRU caches** wired into `PiMemoryTrimmer`.
 */
object MediaExecutionScheduler {

    private const val MAX_HW_VIDEO_CONCURRENCY = 2
    private const val ANALYZER_LOOPER_COUNT = 2
    private const val THERMAL_POLL_INTERVAL_MS = 2_000L

    private val lightCounter = AtomicInteger(0)
    private val heavyCounter = AtomicInteger(0)

    /** 4-thread high-responsiveness pool for MediaStore metadata, batch inspect, and thumbnails. */
    val lightPool = Executors.newFixedThreadPool(4) { runnable ->
        Thread(
            {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT) }
                runnable.run()
            },
            "pi-media-light-${lightCounter.incrementAndGet()}",
        ).apply { isDaemon = true }
    }

    /** 3-thread pool for background media jobs (async frames / gallery save) at balanced priority. */
    val jobPool = Executors.newFixedThreadPool(3) { runnable ->
        Thread(
            {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_LESS_FAVORABLE) }
                runnable.run()
            },
            "pi-media-job-${heavyCounter.incrementAndGet()}",
        ).apply { isDaemon = true }
    }

    /** Caps concurrent heavy hardware video decode passes to avoid MediaCodec exhaustion / OOM. */
    private val hwVideoPermits = Semaphore(MAX_HW_VIDEO_CONCURRENCY, true)

    /** Extra single-lane gate acquired when thermal headroom or codec instance capacity is tight. */
    private val thermalSingleLaneLock = ReentrantLock(true)

    /**
     * Fair FIFO lock protecting Media3's process-wide singleton `FrameExtractorInternal`.
     * Always acquired for the entire video's frame batch so two videos never interleave seeks.
     */
    private val frameExtractorLock = ReentrantLock(true)

    /**
     * MIME types whose hardware `FrameExtractor(MediaCodecSelector.DEFAULT)` threw a codec/GL
     * error on this device (upstream Media3 b/350498258); avoids wasting retries on subsequent calls.
     */
    private val hwSeekUnsupportedMimes = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var cachedMaxCodecInstances: Int = -1

    @Volatile
    private var lastThermalCheckMs: Long = 0L

    @Volatile
    private var lastThermalThrottled: Boolean = false

    internal class AnalyzerLooperSlot(val name: String) {
        val thread: HandlerThread = HandlerThread(name, Process.THREAD_PRIORITY_LESS_FAVORABLE).apply {
            isDaemon = true
            start()
        }
        val looper: Looper = thread.looper
        val handler: Handler = Handler(looper)
    }

    private val analyzerSlots: LinkedBlockingQueue<AnalyzerLooperSlot> by lazy {
        LinkedBlockingQueue<AnalyzerLooperSlot>(ANALYZER_LOOPER_COUNT).apply {
            for (i in 0 until ANALYZER_LOOPER_COUNT) {
                offer(AnalyzerLooperSlot("pi-media3-analyzer-$i"))
            }
        }
    }

    // --------------------------------------------------- Bounded LRU Caches ----

    internal class BoundedLru<K, V>(private val maxEntries: Int) {
        private val map = object : LinkedHashMap<K, V>(maxEntries + 1, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > maxEntries
        }

        @Synchronized
        fun get(key: K): V? = map[key]

        @Synchronized
        fun put(key: K, value: V) {
            map[key] = value
        }

        @Synchronized
        fun clear() {
            map.clear()
        }

        @Synchronized
        fun size(): Int = map.size
    }

    private val inspectCache = BoundedLru<String, String>(128)
    private val audioReportCache = BoundedLru<String, AudioAnalysisReport>(32)
    private val sceneCutsCache = BoundedLru<String, String>(32)
    private val albumsCache = BoundedLru<String, String>(8)
    private val statsCache = BoundedLru<String, String>(4)

    /** In-flight deduplication table so identical concurrent calls share one decode. */
    private val inFlight = ConcurrentHashMap<String, CompletableFuture<Any?>>()

    // --------------------------------------------------- Locking & Scheduling ----

    /**
     * Executes [block] under the bounded hardware video decode concurrency gate.
     * Automatically narrows concurrency from 2 -> 1 under thermal pressure or low codec capacity.
     */
    fun <T> withVideoDecodeSlot(context: Context?, block: () -> T): T {
        val singleLane = shouldUseSingleVideoLane(context)
        if (singleLane) {
            thermalSingleLaneLock.lock()
        }
        var acquiredPermit = false
        try {
            hwVideoPermits.acquire()
            acquiredPermit = true
            return block()
        } finally {
            if (acquiredPermit) hwVideoPermits.release()
            if (singleLane) thermalSingleLaneLock.unlock()
        }
    }

    /**
     * Serializes access to Media3's process-wide `FrameExtractorInternal` singleton per video
     * batch so concurrent requests never cause cross-video `mediaItemChanged` prepare thrashing.
     */
    fun <T> withFrameExtractorLock(block: () -> T): T {
        frameExtractorLock.lock()
        return try {
            block()
        } finally {
            frameExtractorLock.unlock()
        }
    }

    /**
     * Borrows one of the 2 independent `HandlerThread` loopers for Media3 `ExperimentalAnalyzerModeFactory`
     * (`Transformer` video scan or audio analysis) so video & audio analyzers can run in parallel.
     */
    internal fun <T> withAnalyzerLooper(block: (slot: AnalyzerLooperSlot) -> T): T {
        val slot = analyzerSlots.take()
        return try {
            block(slot)
        } finally {
            analyzerSlots.offer(slot)
        }
    }

    private val CONTAINER_VIDEO_MIMES = setOf(
        "video/mp4",
        "video/x-matroska",
        "video/quicktime",
        "video/webm",
        "video/3gpp",
        "video/3gpp2",
        "video/avi",
        "video/x-msvideo",
        "video/mp2ts",
        "video/mp2p",
        "video/mpeg",
        "video/ogg",
        "application/mp4",
        "application/octet-stream",
    )

    /**
     * Returns true when [mime] is a container MIME (e.g. `video/mp4`) rather than an elementary
     * video codec MIME (e.g. `video/avc`, `video/hevc`, `video/av01`). Container MIMEs must never
     * be placed on [hwSeekUnsupportedMimes], or a single bad MP4 would poison all H.264/HEVC MP4s.
     */
    internal fun isContainerVideoMime(mime: String?): Boolean {
        val norm = mime?.trim()?.lowercase().orEmpty()
        return norm.isEmpty() || !norm.startsWith("video/") || CONTAINER_VIDEO_MIMES.contains(norm)
    }

    /**
     * Returns true only for genuine hardware codec/GL decode failures that merit blacklisting the
     * elementary codec MIME; transient timeouts, cancellations, permission, and I/O errors return false.
     */
    internal fun isBlacklistableDecodeError(err: Throwable): Boolean {
        var cur: Throwable? = err
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is TimeoutException ||
                cur is InterruptedException ||
                cur is CancellationException ||
                cur is SecurityException ||
                cur is FileNotFoundException ||
                cur is DeviceActionException
            ) {
                return false
            }
            cur = cur.cause
            depth++
        }
        return true
    }

    fun isHwFrameExtractorMimeBlacklisted(mime: String?): Boolean {
        if (isContainerVideoMime(mime)) return false
        val norm = mime!!.trim().lowercase()
        return hwSeekUnsupportedMimes.contains(norm)
    }

    fun markHwFrameExtractorMimeUnsupported(mime: String?) {
        if (isContainerVideoMime(mime)) return
        hwSeekUnsupportedMimes.add(mime!!.trim().lowercase())
    }

    /**
     * Deduplicates identical concurrent in-flight computations keyed by [key].
     * The first caller executes [compute]; concurrent callers with the same [key] await the
     * exact same result without triggering redundant hardware decodes.
     */
    @Suppress("UNCHECKED_CAST")
    fun <T> coalesce(key: String, compute: () -> T): T {
        val mine = CompletableFuture<Any?>()
        val existing = inFlight.putIfAbsent(key, mine)
        if (existing != null) {
            return try {
                existing.get() as T
            } catch (err: ExecutionException) {
                throw err.cause ?: err
            }
        }
        return try {
            val result = compute()
            mine.complete(result)
            result
        } catch (err: Throwable) {
            mine.completeExceptionally(err)
            throw err
        } finally {
            inFlight.remove(key, mine)
        }
    }

    fun <T> submitLight(task: Callable<T>): Future<T> = lightPool.submit(task)

    fun <T> submitJob(task: Callable<T>): Future<T> = jobPool.submit(task)

    // --------------------------------------------------- Thermal & Codec Capacity ----

    internal fun shouldUseSingleVideoLane(context: Context?): Boolean {
        if (queryPrimaryDecoderMaxInstances() in 1..4) return true
        val appContext = context?.applicationContext ?: return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val now = System.currentTimeMillis()
        if (now - lastThermalCheckMs < THERMAL_POLL_INTERVAL_MS) {
            return lastThermalThrottled
        }
        lastThermalCheckMs = now
        val throttled = runCatching {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return@runCatching false
            val status = pm.currentThermalStatus
            if (status >= PowerManager.THERMAL_STATUS_MODERATE) return@runCatching true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val headroom = pm.getThermalHeadroom(5)
                if (!headroom.isNaN() && headroom >= 0.85f) return@runCatching true
            }
            false
        }.getOrDefault(false)
        lastThermalThrottled = throttled
        return throttled
    }

    internal data class DecoderInstanceProbe(
        val name: String,
        val mimeType: String,
        val isEncoder: Boolean,
        val isHardware: Boolean,
        val isSecure: Boolean,
        val maxInstances: Int,
    )

    /**
     * Pure-JVM decoder capacity aggregator: excludes encoders, software codecs, and DRM `.secure`
     * decoders (which commonly advertise only 1..4 instances and would falsely lock normal playback
     * to a single video lane). Takes the best non-secure HW decoder per primary MIME (`video/avc`,
     * `video/hevc`), then returns the conservative minimum across present primary MIMEs.
     */
    internal fun computeEffectiveVideoDecoderCapacity(candidates: List<DecoderInstanceProbe>): Int {
        val maxByMime = HashMap<String, Int>(2)
        for (c in candidates) {
            if (c.isEncoder || !c.isHardware || c.isSecure) continue
            val lowerName = c.name.trim().lowercase()
            if (lowerName.endsWith(".secure") || lowerName.contains(".secure.")) continue
            val normMime = c.mimeType.trim().lowercase()
            if (normMime != "video/avc" && normMime != "video/hevc") continue
            if (c.maxInstances <= 0) continue
            val prev = maxByMime[normMime] ?: 0
            if (c.maxInstances > prev) {
                maxByMime[normMime] = c.maxInstances
            }
        }
        return maxByMime.values.minOrNull() ?: 0
    }

    private fun queryPrimaryDecoderMaxInstances(): Int {
        val cached = cachedMaxCodecInstances
        if (cached >= 0) return cached
        val probed = runCatching {
            val candidates = ArrayList<DecoderInstanceProbe>(16)
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (info in list.codecInfos) {
                if (info.isEncoder) continue
                val lowerName = info.name.lowercase()
                val hw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isHardwareAccelerated
                } else {
                    !lowerName.startsWith("omx.google.") && !lowerName.startsWith("c2.android.")
                }
                if (!hw) continue
                for (type in info.supportedTypes) {
                    if (type.equals("video/avc", ignoreCase = true) || type.equals("video/hevc", ignoreCase = true)) {
                        val caps = runCatching { info.getCapabilitiesForType(type) }.getOrNull() ?: continue
                        val isSecure = lowerName.endsWith(".secure") ||
                            lowerName.contains(".secure.") ||
                            runCatching {
                                caps.isFeatureRequired(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback)
                            }.getOrDefault(false)
                        val maxInst = runCatching { caps.maxSupportedInstances }.getOrDefault(0)
                        if (maxInst > 0) {
                            candidates.add(
                                DecoderInstanceProbe(
                                    name = info.name,
                                    mimeType = type,
                                    isEncoder = false,
                                    isHardware = true,
                                    isSecure = isSecure,
                                    maxInstances = maxInst,
                                ),
                            )
                        }
                    }
                }
            }
            computeEffectiveVideoDecoderCapacity(candidates)
        }.getOrDefault(0)
        cachedMaxCodecInstances = probed
        return probed
    }

    // --------------------------------------------------- Fingerprints & Caches ----

    /**
     * Computes a fast, change-sensitive cache key for a local `file://` or MediaStore `content://` URI
     * without reading media payload bytes. Returns `null` if the source cannot be fingerprinted reliably.
     */
    fun computeSourceFingerprint(context: Context, uri: Uri): String? {
        if (uri.scheme == "file") {
            val path = uri.path ?: return null
            val f = File(path)
            if (!f.exists()) return null
            val canon = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
            return "f:$canon:${f.length()}:${f.lastModified()}"
        }
        if (uri.scheme == "content") {
            return runCatching {
                val cols = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    arrayOf(
                        MediaStore.MediaColumns.SIZE,
                        MediaStore.MediaColumns.DATE_MODIFIED,
                        MediaStore.MediaColumns.GENERATION_MODIFIED,
                    )
                } else {
                    arrayOf(
                        MediaStore.MediaColumns.SIZE,
                        MediaStore.MediaColumns.DATE_MODIFIED,
                    )
                }
                context.contentResolver.query(uri, cols, null, null, null)?.use { c ->
                    if (!c.moveToFirst()) return@use null
                    val size = if (!c.isNull(0)) c.getLong(0) else -1L
                    val mod = if (!c.isNull(1)) c.getLong(1) else -1L
                    val gen = if (cols.size >= 3 && !c.isNull(2)) c.getLong(2) else -1L
                    if (size < 0L && mod < 0L && gen < 0L) null else "c:$uri:$size:$mod:$gen"
                }
            }.getOrNull()
        }
        return null
    }

    /**
     * Reads MediaStore version + monotonic generation token (API 30+) for zero-cost, always-fresh
     * `albums`/`stats` caching. Returns `null` on API < 30 (where `getGeneration` is unavailable
     * and `getVersion` does not change on photo/video writes) so callers bypass stale caching.
     */
    fun mediaStoreStamp(context: Context, volume: String = MediaStore.VOLUME_EXTERNAL): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val gen = runCatching { MediaStore.getGeneration(context, volume) }.getOrDefault(-1L)
        if (gen < 0L) return null
        val version = runCatching { MediaStore.getVersion(context, volume) }.getOrDefault("")
        return "$volume|$version|$gen"
    }

    /** Actively invalidates `albums`/`stats` caches immediately after gallery writes (`save`). */
    fun invalidateGalleryCaches() {
        albumsCache.clear()
        statsCache.clear()
    }

    fun getCachedInspect(fingerprint: String): JSONObject? =
        inspectCache.get(fingerprint)?.let { runCatching { JSONObject(it) }.getOrNull() }

    fun putCachedInspect(fingerprint: String, value: JSONObject) {
        inspectCache.put(fingerprint, value.toString())
    }

    fun getCachedAudioReport(key: String): AudioAnalysisReport? = audioReportCache.get(key)

    fun putCachedAudioReport(key: String, report: AudioAnalysisReport) {
        audioReportCache.put(key, report)
    }

    fun getCachedSceneCuts(key: String): JSONObject? =
        sceneCutsCache.get(key)?.let { runCatching { JSONObject(it) }.getOrNull() }

    fun putCachedSceneCuts(key: String, value: JSONObject) {
        sceneCutsCache.put(key, value.toString())
    }

    fun getCachedAlbums(key: String): JSONObject? =
        albumsCache.get(key)?.let { runCatching { JSONObject(it) }.getOrNull() }

    fun putCachedAlbums(key: String, value: JSONObject) {
        albumsCache.put(key, value.toString())
    }

    fun getCachedStats(key: String): JSONObject? =
        statsCache.get(key)?.let { runCatching { JSONObject(it) }.getOrNull() }

    fun putCachedStats(key: String, value: JSONObject) {
        statsCache.put(key, value.toString())
    }

    /**
     * Wired into `PiMemoryTrimmer` (`onSessionReplaced` / `onTrimMemory`) so cached analysis
     * metadata never contributes to background heap pressure or Android LMK kills.
     */
    fun clearCaches(aggressive: Boolean = true) {
        albumsCache.clear()
        statsCache.clear()
        if (aggressive) {
            inspectCache.clear()
            audioReportCache.clear()
            sceneCutsCache.clear()
        }
    }
}
