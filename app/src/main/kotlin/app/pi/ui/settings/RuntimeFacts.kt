package app.pi.ui.settings

import android.system.Os
import android.system.OsConstants
import app.pi.engine.PiEngineSession
import app.pi.i18n.tr
import app.pi.runtime.PiPaths
import app.pi.runtime.RuntimeUsage
import app.pi.runtime.termux.GuestSystem
import app.pi.runtime.termux.TermuxBootstrapInstaller
import app.pi.runtime.termux.TermuxProvisioner
import app.pi.service.PiEngineService
import org.json.JSONObject
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale

/**
 * Pure dual-system filesystem & service snapshot covering BOTH **Ubuntu 24.04** (`<files>/pi`)
 * and **Termux Native** (`<files>/tmx`, `<cache>/tmx`).
 *
 * Read off the main thread (`Dispatchers.IO`) by [RuntimeEngineScreen] and [DiagnosticsReport].
 * Returns `null` for any value that cannot be read instead of inventing defaults.
 */
class RuntimeFacts(
    private val paths: PiPaths,
) {

    /**
     * Sub-5ms metadata snapshot performing zero recursive filesystem walks.
     * Reflects the currently active [GuestSystem] plus dual-system readiness flags so
     * [RuntimeEngineScreen] renders immediately while [StorageBreakdown] computes asynchronously.
     */
    data class FastSnapshot(
        val activeSystem: GuestSystem,
        val piVersion: String?,
        val nodeVersion: String?,
        val engineStartupMs: Long?,
        val wakeLockHeld: Boolean,
        val serviceRunning: Boolean,
        val ubuntuUnpacked: Boolean,
        val ubuntuReady: Boolean,
        val termuxInstalled: Boolean,
        val termuxReady: Boolean,
        val termuxAptHookInstalled: Boolean,
        val stampRevision: String?,
        val ubuntuStampRevision: String?,
        val termuxStampRevision: String?,
    )

    /**
     * Single-pass, symlink-safe, hardlink-deduplicated disk breakdown across BOTH systems
     * (`<files>/pi/runtime`, `<files>/pi/persist`, `<files>/tmx`, `<cache>/tmx`, `<cache>/updates`).
     */
    data class StorageBreakdown(
        val totalBytes: Long,
        /** Ubuntu 24.04 container rootfs + bundled Node/Pi (excluding user data & caches). */
        val ubuntuSystemBytes: Long,
        /** Termux Native `$PREFIX` packages + Node/Pi (excluding user data & caches). */
        val termuxSystemBytes: Long,
        /** Durable user data preserved across rebuilds across both systems (`~/.pi`, `projects`, `persist`). */
        val userDataBytes: Long,
        /** Safely cleanable caches across both systems (apt/npm download caches, scratch, updates; excludes warm V8/jiti compile caches preserved by default). */
        val cleanableCacheBytes: Long,
        val compileCacheBytes: Long,
        val pkgCacheBytes: Long,
        val scratchCacheBytes: Long,
        /** Total disk usage attributable to Ubuntu 24.04 (`<files>/pi/runtime`). */
        val ubuntuTotalBytes: Long,
        /** Total disk usage attributable to Termux Native (`<files>/tmx` + `<cache>/tmx`). */
        val termuxTotalBytes: Long,
        val deviceAvailableBytes: Long,
        val deviceTotalBytes: Long,
        val unmeasured: Int,
        val unreadableDirectories: Int,
    ) {
        val complete: Boolean get() = unmeasured == 0 && unreadableDirectories == 0
    }

    data class CacheCleanResult(
        val freedBytes: Long,
        val removedConfigs: Int,
        val removedProotTmp: Int,
    )

    data class Snapshot(
        val activeSystem: GuestSystem,
        val piVersion: String?,
        val nodeVersion: String?,
        val runtimeUsage: String?,
        val ubuntuUsage: String?,
        val termuxUsage: String?,
        val engineStartupMs: Long?,
        val wakeLockHeld: Boolean,
        val serviceRunning: Boolean,
        val ubuntuUnpacked: Boolean,
        val ubuntuReady: Boolean,
        val termuxInstalled: Boolean,
        val termuxReady: Boolean,
        val termuxAptHookInstalled: Boolean,
        val stampRevision: String?,
        val ubuntuStampRevision: String?,
        val termuxStampRevision: String?,
        val compileCacheUsage: String?,
    )

    fun readFast(system: GuestSystem = paths.activeSystem): FastSnapshot {
        val ubuntuLayout = paths.layoutFor(GuestSystem.Ubuntu)
        val ubuntuStamp = paths.stampRevision()
        val termuxStamp = readTermuxStamp()
        return FastSnapshot(
            activeSystem = system,
            piVersion = piVersion(system),
            nodeVersion = nodeVersion(system),
            engineStartupMs = PiEngineSession.lastServingMs,
            wakeLockHeld = PiEngineService.isWakeLockHeld(),
            serviceRunning = PiEngineService.isRunning(),
            ubuntuUnpacked = isUbuntuUnpacked(),
            ubuntuReady = ubuntuLayout.isRuntimeReady() && ubuntuLayout.isEngineInstalled(),
            termuxInstalled = TermuxBootstrapInstaller.isInstalled(paths.termux),
            termuxReady = TermuxProvisioner.isReady(paths.termux),
            termuxAptHookInstalled = paths.termux.aptHookConf.isFile && paths.termux.debRelocateHelper.isFile,
            stampRevision = if (system == GuestSystem.Termux) termuxStamp else ubuntuStamp,
            ubuntuStampRevision = ubuntuStamp,
            termuxStampRevision = termuxStamp,
        )
    }

    private fun isUbuntuUnpacked(): Boolean =
        paths.stampFile().isFile ||
            File(paths.rootfs, "usr").isDirectory ||
            File(paths.rootfs, "opt/node").isDirectory ||
            File(paths.rootfs, "opt/pi").isDirectory

    fun read(
        system: GuestSystem = paths.activeSystem,
        appCacheDir: File? = null,
    ): Snapshot {
        val fast = readFast(system)
        val breakdown = runCatching { measureStorage(appCacheDir) }.getOrNull()
        val usageStr = breakdown?.takeIf { fast.ubuntuUnpacked || fast.termuxInstalled || it.totalBytes > 0L }?.let { b ->
            val caveats = buildList {
                if (b.unmeasured > 0) add(tr("${b.unmeasured} 项未计入", "${b.unmeasured} unmeasured"))
                if (b.unreadableDirectories > 0) {
                    add(tr("${b.unreadableDirectories} 个目录不可读", "${b.unreadableDirectories} unreadable dirs"))
                }
            }
            val suffix = if (caveats.isEmpty()) "" else tr("（${caveats.joinToString("；")}）", " (${caveats.joinToString("; ")})")
            formatBytes(b.totalBytes) + suffix
        }
        val ubuntuStr = breakdown?.ubuntuTotalBytes?.takeIf { it > 0L }?.let(::formatBytes)
        val termuxStr = breakdown?.termuxTotalBytes?.takeIf { it > 0L }?.let(::formatBytes)
        val compileStr = breakdown?.compileCacheBytes?.takeIf { it > 0L }?.let(::formatBytes)
        return Snapshot(
            activeSystem = fast.activeSystem,
            piVersion = fast.piVersion,
            nodeVersion = fast.nodeVersion,
            runtimeUsage = usageStr,
            ubuntuUsage = ubuntuStr,
            termuxUsage = termuxStr,
            engineStartupMs = fast.engineStartupMs,
            wakeLockHeld = fast.wakeLockHeld,
            serviceRunning = fast.serviceRunning,
            ubuntuUnpacked = fast.ubuntuUnpacked,
            ubuntuReady = fast.ubuntuReady,
            termuxInstalled = fast.termuxInstalled,
            termuxReady = fast.termuxReady,
            termuxAptHookInstalled = fast.termuxAptHookInstalled,
            stampRevision = fast.stampRevision,
            ubuntuStampRevision = fast.ubuntuStampRevision,
            termuxStampRevision = fast.termuxStampRevision,
            compileCacheUsage = compileStr,
        )
    }

    /**
     * Measure disk allocation in a single hardlink-deduplicated pass across BOTH Ubuntu and Termux
     * trees plus durable persist & optional `<appCacheDir>/updates`. Never follows symlinks.
     */
    fun measureStorage(
        appCacheDir: File? = null,
        stat: (String) -> RuntimeUsage.Stat? = ::allocatedStat,
    ): StorageBreakdown {
        val runtimeRoot = paths.runtime
        val rootfs = paths.rootfs
        val persist = paths.persist
        val termuxRoot = paths.termux.root
        val termuxCache = paths.termux.cacheRoot
        val updatesCache = appCacheDir?.let { File(it, UPDATES_CACHE_DIR) }

        val rootfsPrefix = normalizePrefix(rootfs)
        val runtimePrefix = normalizePrefix(runtimeRoot)
        val persistPrefix = normalizePrefix(persist)
        val termuxRootPrefix = normalizePrefix(termuxRoot)
        val termuxCachePrefix = normalizePrefix(termuxCache)
        val updatesPrefix = updatesCache?.let(::normalizePrefix)

        val roots = buildList {
            if (runtimeRoot.isDirectory) add(runtimeRoot)
            if (persist.isDirectory) add(persist)
            if (termuxRoot.isDirectory) add(termuxRoot)
            if (termuxCache.isDirectory) add(termuxCache)
            if (updatesCache != null && updatesCache.isDirectory) add(updatesCache)
        }

        val measured = RuntimeUsage.measureCategorized(
            roots = roots,
            stat = stat,
            classify = { file ->
                val p = file.path
                when {
                    updatesPrefix != null && matchesPrefix(p, updatesPrefix) -> CAT_SHARED_UPDATES
                    matchesPrefix(p, persistPrefix) -> CAT_SHARED_PERSIST
                    matchesPrefix(p, termuxCachePrefix) -> classifyTermuxCacheRelative(relativeUnder(p, termuxCachePrefix))
                    matchesPrefix(p, termuxRootPrefix) -> classifyTermuxRootRelative(relativeUnder(p, termuxRootPrefix))
                    matchesPrefix(p, rootfsPrefix) -> classifyUbuntuRootfsRelative(relativeUnder(p, rootfsPrefix))
                    matchesPrefix(p, runtimePrefix) -> classifyUbuntuRuntimeRelative(relativeUnder(p, runtimePrefix))
                    else -> CAT_UBUNTU_SYS
                }
            },
        )

        val ubuntuSys = measured.byCategory[CAT_UBUNTU_SYS] ?: 0L
        val ubuntuUser = measured.byCategory[CAT_UBUNTU_USER] ?: 0L
        val ubuntuCompile = measured.byCategory[CAT_UBUNTU_CACHE_COMPILE] ?: 0L
        val ubuntuPkg = measured.byCategory[CAT_UBUNTU_CACHE_PKG] ?: 0L
        val ubuntuScratch = measured.byCategory[CAT_UBUNTU_CACHE_SCRATCH] ?: 0L

        val termuxSys = measured.byCategory[CAT_TERMUX_SYS] ?: 0L
        val termuxUser = measured.byCategory[CAT_TERMUX_USER] ?: 0L
        val termuxCompile = measured.byCategory[CAT_TERMUX_CACHE_COMPILE] ?: 0L
        val termuxPkg = measured.byCategory[CAT_TERMUX_CACHE_PKG] ?: 0L

        val sharedPersist = measured.byCategory[CAT_SHARED_PERSIST] ?: 0L
        val sharedUpdates = measured.byCategory[CAT_SHARED_UPDATES] ?: 0L

        val compileBytes = ubuntuCompile + termuxCompile
        val pkgCacheBytes = ubuntuPkg + termuxPkg
        val scratchCacheBytes = ubuntuScratch + sharedUpdates
        // Default safe cleanup preserves warm V8/jiti compile caches so clearing junk never slows
        // down subsequent cold boots; `cleanableCacheBytes` matches exact bytes cleared by default.
        val cleanableBytes = pkgCacheBytes + scratchCacheBytes
        val userBytes = ubuntuUser + termuxUser + sharedPersist

        val ubuntuTotal = ubuntuSys + ubuntuUser + ubuntuCompile + ubuntuPkg + ubuntuScratch
        val termuxTotal = termuxSys + termuxUser + termuxCompile + termuxPkg

        val homeParent = paths.home.parentFile
        val spaceProbe = when {
            paths.home.exists() -> paths.home
            homeParent != null && homeParent.exists() -> homeParent
            else -> runtimeRoot
        }
        return StorageBreakdown(
            totalBytes = measured.totalBytes,
            ubuntuSystemBytes = ubuntuSys,
            termuxSystemBytes = termuxSys,
            userDataBytes = userBytes,
            cleanableCacheBytes = cleanableBytes,
            compileCacheBytes = compileBytes,
            pkgCacheBytes = pkgCacheBytes,
            scratchCacheBytes = scratchCacheBytes,
            ubuntuTotalBytes = ubuntuTotal,
            termuxTotalBytes = termuxTotal,
            deviceAvailableBytes = runCatching { spaceProbe.usableSpace }.getOrDefault(0L),
            deviceTotalBytes = runCatching { spaceProbe.totalSpace }.getOrDefault(0L),
            unmeasured = measured.unmeasured,
            unreadableDirectories = measured.unreadableDirectories,
        )
    }

    /**
     * Safely remove volatile junk caches across BOTH Ubuntu and Termux without following symlinks
     * and without touching durable user data (`~/.pi/agent`, `projects`, `persist`) or installed
     * packages. Warm V8/jiti compile caches are preserved by default (`includeCompileCaches = false`)
     * so cache cleanup never regresses engine startup speed.
     */
    fun clearSafeCaches(
        appCacheDir: File? = null,
        sweepProrootConfigs: () -> Int = { 0 },
        includeCompileCaches: Boolean = false,
        stat: (String) -> RuntimeUsage.Stat? = ::allocatedStat,
    ): CacheCleanResult {
        var freed = 0L

        fun removeTreeNoFollow(dir: File) {
            if (!dir.exists() || isSymlink(dir)) return
            freed += RuntimeUsage.measure(dir, stat).bytes
            deleteNoFollow(dir)
        }

        fun removeDebFiles(dir: File) {
            if (!dir.isDirectory || isSymlink(dir)) return
            dir.listFiles().orEmpty().forEach { entry ->
                if (entry.name.endsWith(".deb") && !isSymlink(entry)) {
                    freed += stat(entry.path)?.allocatedBytes ?: 0L
                    runCatching { entry.delete() }
                }
            }
        }

        // --- Ubuntu caches ---
        if (includeCompileCaches) {
            removeTreeNoFollow(File(paths.rootfs, COMPILE_CACHE_REL))
            removeTreeNoFollow(File(paths.rootfs, JITI_ACCEL_CACHE_REL))
            removeTreeNoFollow(File(paths.rootfs, JITI_LEGACY_CACHE_REL))
        }
        removeDebFiles(File(paths.rootfs, APT_ARCHIVES_REL))
        removeTreeNoFollow(File(paths.rootfs, NPM_CACHE_REL))
        removeTreeNoFollow(File(paths.rootfs, ROOT_CACHE_REL))

        // --- Termux caches ---
        val tmx = paths.termux
        if (includeCompileCaches) {
            removeTreeNoFollow(File(tmx.tmp, "pi-node-compile-cache"))
            removeTreeNoFollow(File(tmx.tmp, "pi-jiti-cache-v1"))
            removeTreeNoFollow(File(tmx.tmp, "jiti"))
        }
        removeDebFiles(tmx.aptArchivesDir)
        removeTreeNoFollow(File(tmx.home, ".npm/_cacache"))
        removeTreeNoFollow(File(tmx.home, ".cache"))

        // --- App downloaded update APKs ---
        appCacheDir?.let { removeTreeNoFollow(File(it, UPDATES_CACHE_DIR)) }

        // --- Stale proot scratch dirs, stale proroot configs, and legacy probe cache leftovers ---
        val prootTmpDir = File(paths.runtime, "tmp")
        val prootTmpBefore = if (prootTmpDir.isDirectory) {
            RuntimeUsage.measure(prootTmpDir, stat).bytes
        } else {
            0L
        }
        val removedProotTmp = runCatching { paths.sweepStaleProotTmp() }.getOrDefault(0)
        if (removedProotTmp > 0 && prootTmpDir.isDirectory) {
            val prootTmpAfter = RuntimeUsage.measure(prootTmpDir, stat).bytes
            freed += (prootTmpBefore - prootTmpAfter).coerceAtLeast(0L)
        }

        val removedConfigs = runCatching { sweepProrootConfigs() }.getOrDefault(0)
        runCatching { paths.clearLegacyProbeCaches() }

        return CacheCleanResult(
            freedBytes = freed,
            removedConfigs = removedConfigs,
            removedProotTmp = removedProotTmp,
        )
    }

    private fun classifyUbuntuRootfsRelative(rel: String): String = when {
        rel.isEmpty() -> CAT_UBUNTU_SYS
        rel == "root/.pi" || rel.startsWith("root/.pi/") ||
            rel == "root/projects" || rel.startsWith("root/projects/") ||
            rel == "workspace/pi/workspaces" || rel.startsWith("workspace/pi/workspaces/") -> CAT_UBUNTU_USER

        rel == COMPILE_CACHE_REL || rel.startsWith("$COMPILE_CACHE_REL/") ||
            rel == JITI_ACCEL_CACHE_REL || rel.startsWith("$JITI_ACCEL_CACHE_REL/") ||
            rel == JITI_LEGACY_CACHE_REL || rel.startsWith("$JITI_LEGACY_CACHE_REL/") -> CAT_UBUNTU_CACHE_COMPILE

        rel == NPM_CACHE_REL || rel.startsWith("$NPM_CACHE_REL/") ||
            rel == ROOT_CACHE_REL || rel.startsWith("$ROOT_CACHE_REL/") ||
            (rel.startsWith("$APT_ARCHIVES_REL/") && rel.endsWith(".deb")) -> CAT_UBUNTU_CACHE_PKG

        else -> CAT_UBUNTU_SYS
    }

    private fun classifyUbuntuRuntimeRelative(rel: String): String = when {
        rel == "tmp" || rel.startsWith("tmp/") ||
            rel == "proroot-tmp" || rel.startsWith("proroot-tmp/") ||
            rel == ".proroot-probe" || rel == ".tawcroot-probe" || rel == ".chroot-probe" -> CAT_UBUNTU_CACHE_SCRATCH
        else -> CAT_UBUNTU_SYS
    }

    private fun classifyTermuxRootRelative(rel: String): String = when {
        rel.isEmpty() -> CAT_TERMUX_SYS
        rel == "home/.pi" || rel.startsWith("home/.pi/") ||
            rel == "home/projects" || rel.startsWith("home/projects/") -> CAT_TERMUX_USER

        rel == TERMUX_COMPILE_CACHE_REL || rel.startsWith("$TERMUX_COMPILE_CACHE_REL/") ||
            rel == TERMUX_JITI_ACCEL_REL || rel.startsWith("$TERMUX_JITI_ACCEL_REL/") ||
            rel == TERMUX_JITI_LEGACY_REL || rel.startsWith("$TERMUX_JITI_LEGACY_REL/") -> CAT_TERMUX_CACHE_COMPILE

        rel == TERMUX_NPM_CACHE_REL || rel.startsWith("$TERMUX_NPM_CACHE_REL/") ||
            rel == TERMUX_HOME_CACHE_REL || rel.startsWith("$TERMUX_HOME_CACHE_REL/") -> CAT_TERMUX_CACHE_PKG

        else -> CAT_TERMUX_SYS
    }

    private fun classifyTermuxCacheRelative(rel: String): String = when {
        rel.startsWith("apt/archives/") && rel.endsWith(".deb") -> CAT_TERMUX_CACHE_PKG
        else -> CAT_TERMUX_SYS
    }

    private fun normalizePrefix(file: File): String = file.path.trimEnd(File.separatorChar)

    private fun matchesPrefix(path: String, prefix: String): Boolean =
        path == prefix || path.startsWith(prefix + File.separatorChar)

    private fun relativeUnder(path: String, prefix: String): String =
        if (path.length <= prefix.length) "" else path.substring(prefix.length + 1).replace(File.separatorChar, '/')

    private fun isSymlink(file: File): Boolean =
        runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)

    private fun deleteNoFollow(target: File) {
        runCatching {
            val root = target.toPath()
            if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
            Files.walkFileTree(
                root,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        runCatching { Files.deleteIfExists(file) }
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): FileVisitResult {
                        runCatching { Files.deleteIfExists(dir) }
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        }
    }

    private fun piVersion(system: GuestSystem): String? = runCatching {
        val manifest = when (system) {
            GuestSystem.Ubuntu -> File(paths.rootfs, "$PI_PACKAGE_DIR/package.json")
            GuestSystem.Termux -> File(paths.termux.piEngineDir, "package.json")
        }
        if (!manifest.isFile) return null
        JSONObject(manifest.readText()).optString("version").takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun nodeVersion(system: GuestSystem): String? = when (system) {
        GuestSystem.Ubuntu -> {
            readNodeVersionFile(File(paths.rootfs, "$NODE_DIR/VERSION"))
                ?: readNodeHeaderVersion(File(paths.rootfs, "$NODE_DIR/include/node/node_version.h"))
        }
        GuestSystem.Termux -> {
            readNodeHeaderVersion(File(paths.termux.prefix, "include/node/node_version.h"))
                ?: readTermuxDpkgNodeVersion()
        }
    }

    private fun readNodeVersionFile(versionFile: File): String? = runCatching {
        if (!versionFile.isFile) return null
        val text = versionFile.readText().trim()
        if (text.isEmpty()) return null
        if (text.startsWith("v")) text else "v$text"
    }.getOrNull()

    private fun readNodeHeaderVersion(header: File): String? = runCatching {
        if (!header.isFile) return null
        val text = header.readText()
        val major = NODE_MAJOR.find(text)?.groupValues?.get(1) ?: return null
        val minor = NODE_MINOR.find(text)?.groupValues?.get(1) ?: return null
        val patch = NODE_PATCH.find(text)?.groupValues?.get(1) ?: return null
        "v$major.$minor.$patch"
    }.getOrNull()

    private fun readTermuxDpkgNodeVersion(): String? = runCatching {
        val status = File(paths.termux.prefix, "var/lib/dpkg/status")
        if (!status.isFile) return null
        parseDpkgPackageVersion(status.readText(), setOf("nodejs-lts", "nodejs"))
    }.getOrNull()

    private fun readTermuxStamp(): String? = runCatching {
        val ready = paths.termux.readyStampFile
        if (ready.isFile) {
            ready.readText().trim().takeIf { it.isNotBlank() }?.let { return it }
        }
        val base = paths.termux.stampFile
        if (base.isFile) {
            base.readText().trim().takeIf { it.isNotBlank() }
        } else {
            null
        }
    }.getOrNull()

    private fun allocatedStat(path: String): RuntimeUsage.Stat? = runCatching {
        val stat = Os.lstat(path)
        RuntimeUsage.Stat(
            allocatedBytes = stat.st_blocks * BYTES_PER_BLOCK,
            isDirectory = OsConstants.S_ISDIR(stat.st_mode),
            isRegularFile = OsConstants.S_ISREG(stat.st_mode),
            isSymlink = OsConstants.S_ISLNK(stat.st_mode),
            device = stat.st_dev,
            inode = stat.st_ino,
            linkCount = stat.st_nlink,
        )
    }.getOrNull()

    companion object {
        const val COMPILE_CACHE_REL = "tmp/pi-node-compile-cache"
        const val JITI_ACCEL_CACHE_REL = "tmp/pi-jiti-cache-v1"
        private const val JITI_LEGACY_CACHE_REL = "tmp/jiti"
        private const val APT_ARCHIVES_REL = "var/cache/apt/archives"
        private const val NPM_CACHE_REL = "root/.npm/_cacache"
        private const val ROOT_CACHE_REL = "root/.cache"

        private const val TERMUX_COMPILE_CACHE_REL = "usr/tmp/pi-node-compile-cache"
        private const val TERMUX_JITI_ACCEL_REL = "usr/tmp/pi-jiti-cache-v1"
        private const val TERMUX_JITI_LEGACY_REL = "usr/tmp/jiti"
        private const val TERMUX_NPM_CACHE_REL = "home/.npm/_cacache"
        private const val TERMUX_HOME_CACHE_REL = "home/.cache"

        private const val UPDATES_CACHE_DIR = "updates"
        private const val PI_PACKAGE_DIR = "opt/pi/node_modules/@earendil-works/pi-coding-agent"
        private const val NODE_DIR = "opt/node"
        private const val BYTES_PER_BLOCK = 512L

        private const val CAT_UBUNTU_SYS = "ubuntu_sys"
        private const val CAT_UBUNTU_USER = "ubuntu_user"
        private const val CAT_UBUNTU_CACHE_COMPILE = "ubuntu_cache_compile"
        private const val CAT_UBUNTU_CACHE_PKG = "ubuntu_cache_pkg"
        private const val CAT_UBUNTU_CACHE_SCRATCH = "ubuntu_cache_scratch"

        private const val CAT_TERMUX_SYS = "termux_sys"
        private const val CAT_TERMUX_USER = "termux_user"
        private const val CAT_TERMUX_CACHE_COMPILE = "termux_cache_compile"
        private const val CAT_TERMUX_CACHE_PKG = "termux_cache_pkg"

        private const val CAT_SHARED_PERSIST = "shared_persist"
        private const val CAT_SHARED_UPDATES = "shared_updates"

        private val NODE_MAJOR = Regex("""#define\s+NODE_MAJOR_VERSION\s+(\d+)""")
        private val NODE_MINOR = Regex("""#define\s+NODE_MINOR_VERSION\s+(\d+)""")
        private val NODE_PATCH = Regex("""#define\s+NODE_PATCH_VERSION\s+(\d+)""")

        /**
         * Parse a Debian/Termux `dpkg/status` file for the first installed package matching
         * [packageNames] and return a normalized `v<major>.<minor>.<patch>` string.
         */
        internal fun parseDpkgPackageVersion(statusText: String, packageNames: Set<String>): String? {
            var currentPkg: String? = null
            var installed = false
            var version: String? = null

            fun finishBlock(): String? {
                val pkg = currentPkg
                val ver = version
                val isInstalled = installed
                currentPkg = null
                installed = false
                version = null
                if (pkg == null || pkg !in packageNames || !isInstalled || ver.isNullOrBlank()) return null
                // Strip Debian epoch (`1:22.14.0-1` -> `22.14.0`) and package revision (`-1`)
                val clean = ver.substringAfter(':').substringBefore('-').trim()
                if (clean.isEmpty()) return null
                return if (clean.startsWith("v")) clean else "v$clean"
            }

            for (rawLine in statusText.lineSequence()) {
                val line = rawLine.trimEnd()
                if (line.isEmpty()) {
                    finishBlock()?.let { return it }
                    continue
                }
                when {
                    line.startsWith("Package:") -> currentPkg = line.removePrefix("Package:").trim()
                    line.startsWith("Status:") -> installed = line.contains("installed")
                    line.startsWith("Version:") -> version = line.removePrefix("Version:").trim()
                }
            }
            return finishBlock()
        }

        fun formatBytes(bytes: Long): String = when {
            bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", bytes / 1073741824.0)
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
            bytes >= 1024L -> "${bytes / 1024L} KB"
            else -> "$bytes B"
        }
    }
}
