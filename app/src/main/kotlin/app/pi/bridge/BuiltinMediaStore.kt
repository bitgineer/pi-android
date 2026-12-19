package app.pi.bridge

import android.content.Context
import app.pi.engine.AndroidHostAssetSource
import app.pi.engine.HostAssetSource
import app.pi.runtime.ActiveSystemLayout
import app.pi.runtime.AppApkFingerprint
import app.pi.runtime.AtomicFiles
import app.pi.runtime.PiPaths
import app.pi.runtime.termux.GuestSystem
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Immutable, content-addressed store for App-owned media assets (`pimedia.mjs` + builtin skills).
 *
 * ## Why this replaces legacy `.builtin-skills` / `.bridge` staging
 * 1. **System layer, not user home**: staged at `<rootfs>/opt/pi/media` (Ubuntu) and
 *    `$PREFIX/opt/pi/media` (Termux) — right beside `/opt/pi/sdk-host` and `/opt/pi/node_modules`.
 *    User config `~/.pi/agent/` stays 100% clean, and `MediaPathResolver` no longer needs any
 *    read-only exception hole inside `agentDir`.
 * 2. **Zero manual version stamps**: Gradle's `GenerateMediaManifestTask` emits
 *    `assets/pi-media-v2/manifest.txt` (`v1 <16-hex-sha256>` + sorted file list) at build time.
 *    Any added, edited, or deleted file under `assets/pi-media-v2/` automatically changes the
 *    digest.
 * 3. **Zero legacy cleanup lists**: updates extract into a sibling `.media.staging-<token>`
 *    directory and atomically swap into `media/` via plain `rename(2)` (no symlinks, safe on
 *    HarmonyOS / Android 10), then delete the previous `.media.prev-<token>` asynchronously.
 *    Removed skills/files vanish automatically with zero `RETIRED_MEDIA_SKILLS` maintenance.
 * 4. **3-tier O(1) cold-start path**:
 *    - Tier 0 (in-process memo + 2 `stat()` checks): `< 0.05 ms`, 0 reads, self-heals if wiped.
 *    - Tier 1 (disk `.state` matches `apkStamp` + wrapper exists): `< 0.2 ms`, 0 APK reads.
 *    - Tier 2 (APK upgraded, `manifest.txt` digest unchanged): `~1 ms`, 0 file extractions.
 *    - Tier 3 (digest changed or first install): flat extraction from `manifest.txt` (zero
 *      recursive `AssetManager.list()` IPC) + atomic directory swap.
 * 5. **No cross-boundary bind mounts**: Ubuntu Proroot's `scandir`/`mkstemp` break on host
 *    binds from `<files>/...`; placing the store inside `<rootfs>/opt/pi/media` works natively
 *    across Proot, Proroot, Tawcroot, Chroot, and Termux with zero extra mount points.
 */
object BuiltinMediaStore {
    const val ASSET_ROOT = "pi-media-v2"
    const val MANIFEST_ASSET = "$ASSET_ROOT/manifest.txt"
    const val STATE_FILE_NAME = ".state"
    const val PIMEDIA_SCRIPT_NAME = "pimedia.mjs"

    private const val MANIFEST_PREFIX = "v1 "
    private const val DIGEST_LENGTH = 16

    data class Manifest(
        val digest: String,
        val files: List<String>,
    )

    data class Target(
        val system: GuestSystem,
        val hostMediaDir: File,
        val guestMediaDir: String,
        val hostCliBinDir: File,
        val guestNode: String,
        val shellPath: String,
    ) {
        val stateFile: File get() = File(hostMediaDir, STATE_FILE_NAME)
        val wrapperFile: File get() = File(hostCliBinDir, "pimedia")
        val guestPimediaScript: String get() = "$guestMediaDir/$PIMEDIA_SCRIPT_NAME"
    }

    enum class SyncOutcome {
        /** In-process memo hit (0 reads, 2 stat checks). */
        MemoHit,

        /** Disk `.state` already matched `apkStamp` (0 APK reads). */
        ApkStampHit,

        /** APK upgraded, but media manifest digest was unchanged (0 extractions). */
        DigestUnchanged,

        /** Full flat extraction + atomic directory swap completed. */
        ExtractedAndSwapped,
    }

    private val verifiedBySystem = ConcurrentHashMap<GuestSystem, String>()
    private val syncLock = Any()

    private val cleanupExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(
            {
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
                runnable.run()
            },
            "PiMediaStoreCleanup",
        ).apply { isDaemon = true }
    }

    /** Clear in-process verification memo for [system] (called when a runtime tree is wiped). */
    fun invalidate(system: GuestSystem? = null) {
        if (system == null) {
            verifiedBySystem.clear()
        } else {
            verifiedBySystem.remove(system)
        }
    }

    /**
     * Ensure every ready guest system (Ubuntu and/or Termux) has an up-to-date immutable
     * media store and native `pimedia` CLI wrapper.
     */
    fun ensureStaged(context: Context, paths: PiPaths) {
        val appContext = context.applicationContext
        val apkStamp = AppApkFingerprint.of(appContext)
        val assets = AndroidHostAssetSource(appContext.assets)
        val stageable = paths.allLayouts().filter { isLayoutStageable(it) }
        if (stageable.isEmpty()) return

        for (layout in stageable) {
            val target = targetFor(layout)
            runCatching {
                syncTarget(
                    target = target,
                    assets = assets,
                    apkStamp = apkStamp,
                    retireAsync = { oldDir ->
                        cleanupExecutor.submit { runCatching { oldDir.deleteRecursively() } }
                    },
                )
            }
        }
    }

    /**
     * Pure-JVM synchronization entrypoint used by both Android runtime and unit tests.
     *
     * Thread-safe via [syncLock] so concurrent bridge starts/reloads never race on staging
     * or swapping the same target directory.
     */
    internal fun syncTarget(
        target: Target,
        assets: HostAssetSource,
        apkStamp: String,
        retireAsync: (File) -> Unit = { old -> runCatching { old.deleteRecursively() } },
    ): SyncOutcome {
        val wrapperBody = buildPimediaWrapperScript(
            shellPath = target.shellPath,
            guestNode = target.guestNode,
            guestScriptPath = target.guestPimediaScript,
        )

        // Tier 0: lock-free in-process memo + 2 fast stat() probes (self-heals if tree was wiped).
        if (verifiedBySystem[target.system] == apkStamp &&
            target.stateFile.isFile &&
            target.wrapperFile.isFile
        ) {
            return SyncOutcome.MemoHit
        }

        synchronized(syncLock) {
            if (verifiedBySystem[target.system] == apkStamp &&
                target.stateFile.isFile &&
                target.wrapperFile.isFile
            ) {
                return SyncOutcome.MemoHit
            }

            // Tier 1: disk `.state` matches apkStamp AND core script + wrapper exist -> 0 APK reads.
            val installedState = readState(target.stateFile)
            val scriptFile = File(target.hostMediaDir, PIMEDIA_SCRIPT_NAME)
            if (installedState != null &&
                installedState.apkStamp == apkStamp &&
                scriptFile.isFile &&
                isWrapperCurrent(target.wrapperFile, wrapperBody)
            ) {
                verifiedBySystem[target.system] = apkStamp
                return SyncOutcome.ApkStampHit
            }

            // Sweep any orphaned staging/previous directories left by an interrupted crash.
            sweepOrphans(target.hostMediaDir, retireAsync)

            // Tier 2: APK changed (or fresh install) -> read single ~4 KB manifest.txt.
            val manifest = loadManifest(assets)
            val hasCoreSkill = File(target.hostMediaDir, "skills/hyperframes/SKILL.md").isFile
            if (installedState != null &&
                installedState.digest == manifest.digest &&
                scriptFile.isFile &&
                hasCoreSkill
            ) {
                ensureWrapper(target.wrapperFile, wrapperBody)
                AtomicFiles.writeText(
                    target = target.stateFile,
                    text = formatState(apkStamp, manifest.digest),
                    worldReadable = true,
                )
                verifiedBySystem[target.system] = apkStamp
                return SyncOutcome.DigestUnchanged
            }

            // Tier 3: content digest changed or first install -> flat extract + atomic directory swap.
            val parent = target.hostMediaDir.parentFile
                ?: throw IOException("Media store target has no parent: ${target.hostMediaDir.path}")
            if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                throw IOException("Cannot create media store parent: ${parent.path}")
            }

            val stagingDir = File(parent, ".${target.hostMediaDir.name}.staging-${AtomicFiles.nextToken()}")
            try {
                if (!stagingDir.mkdirs()) {
                    throw IOException("Cannot create media staging dir: ${stagingDir.path}")
                }
                for (rel in manifest.files) {
                    val safeRel = sanitizeRelativePath(rel)
                        ?: throw IOException("Refusing unsafe manifest entry: $rel")
                    val dest = File(stagingDir, safeRel)
                    dest.parentFile?.mkdirs()
                    val bytes = assets.read("$ASSET_ROOT/$safeRel")
                    dest.writeBytes(bytes)
                    runCatching { dest.setReadable(true, false) }
                }
                AtomicFiles.writeText(
                    target = File(stagingDir, STATE_FILE_NAME),
                    text = formatState(apkStamp, manifest.digest),
                    worldReadable = true,
                )
                val previousDir = AtomicFiles.swapDirectory(stagingDir, target.hostMediaDir)
                if (previousDir != null) {
                    retireAsync(previousDir)
                }
            } catch (err: Throwable) {
                if (stagingDir.exists()) {
                    runCatching { stagingDir.deleteRecursively() }
                }
                throw err
            }

            ensureWrapper(target.wrapperFile, wrapperBody)
            verifiedBySystem[target.system] = apkStamp
            return SyncOutcome.ExtractedAndSwapped
        }
    }

    internal fun targetFor(layout: ActiveSystemLayout): Target {
        val shellPath = when (layout.system) {
            GuestSystem.Ubuntu -> "/bin/sh"
            GuestSystem.Termux -> {
                val prefix = layout.guestNode.substringBeforeLast("/bin/", missingDelimiterValue = "")
                val hasHostSh = File(layout.hostCliBinDir, "sh").exists()
                val termuxSh = if (prefix.isNotEmpty()) "$prefix/bin/sh" else ""
                if (termuxSh.isNotEmpty() && (hasHostSh || File(termuxSh).exists())) {
                    termuxSh
                } else {
                    "/system/bin/sh"
                }
            }
        }
        return Target(
            system = layout.system,
            hostMediaDir = layout.hostMediaDir,
            guestMediaDir = layout.guestMediaDir,
            hostCliBinDir = layout.hostCliBinDir,
            guestNode = layout.guestNode,
            shellPath = shellPath,
        )
    }

    internal fun buildPimediaWrapperScript(
        shellPath: String,
        guestNode: String,
        guestScriptPath: String,
    ): String = "#!$shellPath\nexec \"$guestNode\" \"$guestScriptPath\" \"\$@\"\n"

    internal fun parseManifest(raw: String): Manifest? {
        val lines = raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        if (lines.isEmpty()) return null
        val header = lines.first()
        if (!header.startsWith(MANIFEST_PREFIX)) return null
        val digest = header.removePrefix(MANIFEST_PREFIX).trim()
        if (digest.length != DIGEST_LENGTH || !digest.all { it in '0'..'9' || it in 'a'..'f' }) {
            return null
        }
        val files = lines.drop(1).mapNotNull { sanitizeRelativePath(it) }
        if (files.isEmpty()) return null
        return Manifest(digest = digest, files = files)
    }

    private fun loadManifest(assets: HostAssetSource): Manifest {
        val packaged = runCatching {
            assets.read(MANIFEST_ASSET).decodeToString()
        }.getOrNull()?.let { parseManifest(it) }
        if (packaged != null) return packaged

        // Fallback for non-Gradle test harnesses that did not run GenerateMediaManifestTask:
        // enumerate HostAssetSource and compute the identical SHA-256 digest.
        val collected = ArrayList<String>()
        collectFallback(assets, "", collected)
        val sorted = collected.sorted()
        if (sorted.isEmpty()) {
            throw IOException("APK missing $ASSET_ROOT assets and $MANIFEST_ASSET")
        }
        val sha = MessageDigest.getInstance("SHA-256")
        for (rel in sorted) {
            sha.update(rel.toByteArray(Charsets.UTF_8))
            sha.update(0)
            sha.update(assets.read("$ASSET_ROOT/$rel"))
            sha.update(0)
        }
        val digest = sha.digest().take(8).joinToString("") { "%02x".format(it) }
        return Manifest(digest = digest, files = sorted)
    }

    private fun collectFallback(assets: HostAssetSource, rel: String, out: MutableList<String>) {
        val dirPath = if (rel.isEmpty()) ASSET_ROOT else "$ASSET_ROOT/$rel"
        for (name in assets.list(dirPath)) {
            if (name == "manifest.txt" || name.startsWith(".")) continue
            val childRel = if (rel.isEmpty()) name else "$rel/$name"
            val childPath = "$ASSET_ROOT/$childRel"
            if (assets.isDirectory(childPath)) {
                collectFallback(assets, childRel, out)
            } else {
                out.add(childRel)
            }
        }
    }

    private fun isLayoutStageable(layout: ActiveSystemLayout): Boolean = when (layout.system) {
        GuestSystem.Ubuntu -> layout.isRuntimeReady() || File(layout.paths.rootfs, "opt/pi").isDirectory
        GuestSystem.Termux -> layout.isRuntimeReady() || layout.hostCliBinDir.isDirectory
    }

    private data class InstalledState(val apkStamp: String, val digest: String)

    private fun readState(stateFile: File): InstalledState? {
        if (!stateFile.isFile) return null
        val lines = runCatching {
            stateFile.readText(Charsets.UTF_8).lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        }.getOrNull() ?: return null
        if (lines.size < 2) return null
        return InstalledState(apkStamp = lines[0], digest = lines[1])
    }

    private fun formatState(apkStamp: String, digest: String): String = "$apkStamp\n$digest\n"

    private fun isWrapperCurrent(wrapperFile: File, expectedBody: String): Boolean {
        val isSymlink = runCatching { java.nio.file.Files.isSymbolicLink(wrapperFile.toPath()) }.getOrDefault(false)
        if (isSymlink || !wrapperFile.isFile || !wrapperFile.canExecute()) return false
        return runCatching { wrapperFile.readText(Charsets.UTF_8) == expectedBody }.getOrDefault(false)
    }

    private fun ensureWrapper(wrapperFile: File, expectedBody: String) {
        AtomicFiles.writeTextIfChanged(
            target = wrapperFile,
            text = expectedBody,
            executable = true,
            worldReadable = true,
        )
    }

    private fun sweepOrphans(targetMediaDir: File, retireAsync: (File) -> Unit) {
        val parent = targetMediaDir.parentFile ?: return
        if (!parent.isDirectory) return
        val stagingPrefix = ".${targetMediaDir.name}.staging-"
        val prevPrefix = ".${targetMediaDir.name}.prev-"
        parent.listFiles { f ->
            f.name.startsWith(stagingPrefix) || f.name.startsWith(prevPrefix)
        }?.forEach { orphan ->
            retireAsync(orphan)
        }
    }

    private fun sanitizeRelativePath(raw: String): String? {
        val normalized = raw.replace('\\', '/').trim()
        if (normalized.isEmpty() || normalized.startsWith("/")) return null
        val segments = normalized.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        return normalized
    }
}
