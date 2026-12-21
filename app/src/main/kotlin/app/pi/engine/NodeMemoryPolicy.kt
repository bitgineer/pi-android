package app.pi.engine

import android.app.ActivityManager
import android.content.Context

/**
 * Memory & thread-pool ceilings applied identically to BOTH **Ubuntu 24.04** and **Termux Native**
 * Node.js SDK hosts.
 *
 * ## Why this is required on Android 12–16 / HyperOS
 *
 * On 12–16 GB phones, uncapped V8 sets its default old-space heap limit to ~4 GB and delays full
 * GC until RSS climbs dangerously high — causing OEM native memory sentinels (`MiuiSentinelMemoryManager`
 * / `lmkd`) to snipe the Node child process with `SIGKILL (137)` while leaving the Android UI shell alive.
 *
 * Bounding `--max-old-space-size` to 12% of physical RAM (clamped to `512..1536 MB`, rounded to
 * 64 MB steps) plus `--max-semi-space-size=16` and `UV_THREADPOOL_SIZE=4` keeps V8's working set
 * compact without starving large coding sessions or triggering OOM.
 */
object NodeMemoryPolicy {

    const val MIN_OLD_SPACE_MB: Int = 512
    const val MAX_OLD_SPACE_MB: Int = 1536
    const val FALLBACK_OLD_SPACE_MB: Int = 768
    const val SEMI_SPACE_MB: Int = 16
    const val UV_THREADPOOL_SIZE: String = "4"

    /** Pure calculation (unit-tested on bare JVM). */
    fun computeMaxOldSpaceMb(totalRamMb: Long): Int {
        if (totalRamMb <= 0L) return FALLBACK_OLD_SPACE_MB
        val raw = (totalRamMb * 12L / 100L).toInt()
        val clamped = raw.coerceIn(MIN_OLD_SPACE_MB, MAX_OLD_SPACE_MB)
        // Round down to nearest 64 MB step for clean V8 page alignment.
        return ((clamped / 64) * 64).coerceAtLeast(MIN_OLD_SPACE_MB)
    }

    /** V8 flags injected directly after `node` and before the JS entry script. */
    fun nodeV8Flags(totalRamMb: Long): List<String> = listOf(
        "--max-old-space-size=${computeMaxOldSpaceMb(totalRamMb)}",
        "--max-semi-space-size=$SEMI_SPACE_MB",
    )

    /** Shared Node runtime env variables applied to both Ubuntu and Termux hosts. */
    fun runtimeEnv(): Map<String, String> = mapOf(
        "UV_THREADPOOL_SIZE" to UV_THREADPOOL_SIZE,
        "NODE_NO_WARNINGS" to "1",
    )

    /** Reads total device physical RAM in MiB, or `-1L` if unavailable. */
    fun readDeviceTotalRamMb(context: Context): Long = runCatching {
        val am = context.applicationContext.getSystemService(ActivityManager::class.java)
            ?: return@runCatching -1L
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        if (info.totalMem > 0L) info.totalMem / (1024L * 1024L) else -1L
    }.getOrDefault(-1L)
}
