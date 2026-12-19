package app.pi.runtime.termux

import android.content.Context
import android.os.Build
import android.util.Log
import app.pi.engine.AndroidHostAssetSource
import app.pi.engine.SdkHostInstaller
import app.pi.engine.SdkHostLaunch
import app.pi.runtime.RuntimeProvisioner
import app.pi.runtime.RuntimeSpaceBudget
import app.pi.runtime.ShellQuote
import app.pi.runtime.TarExtractor
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Staged, idempotent, dual-channel provisioner for the built-in Termux Second System (`<files>/tmx/`).
 *
 * ## Two installation channels (deterministic-first, online-fallback)
 *
 * 1. **Prebuilt Single-Bundle Channel (preferred when published)**:
 *    Probes GitHub Release (`termux-runtime-latest/termux-pi-aarch64.tar.gz` + `.sha256`),
 *    downloads the single pre-relocated archive, verifies SHA-256, and extracts atomically into
 *    a staging directory before swapping into `$PREFIX`. Avoids multi-step on-device `apt` +
 *    `dpkg-deb` repacking entirely.
 *
 * 2. **Staged Idempotent Online Channel (automatic fallback)**:
 *    Splits provisioning into independently stamped, resumable stages:
 *      - Stage 1 (`bootstrap`): download `bootstrap-aarch64.zip` across mirrors, extract, apply
 *        dual 16-byte relocation (`com.termux/files` + `com.termux/cache`), write `apt.conf`.
 *        If an older `v1` bootstrap (missing cache relocation / `apt.conf`) is detected, upgrades
 *        it in-place in ~1 second without re-downloading.
 *      - Stage 2 (`toolchain`): clean partial cache, probe apt mirrors, download & dual-relocate
 *        `nodejs-lts`, `git`, `ripgrep`, `fd`, install offline, install `apt` hook, stamp.
 *      - Stage 3 (`engine`): unpack bundled `assets/runtime/pi-engine.tgz` offline, write `bin/pi`.
 *      - Stage 4 (`sdk-host`): install `host.bundle.mjs` and user skeleton dirs.
 *      - Stage 5 (`verify`): prove native `bash` and `node --version` execute cleanly, stamp ready.
 *
 * ## Data Safety & Isolation
 *
 *  - NEVER touches `<files>/pi/` (Ubuntu 24.04 rootfs, workspaces, sessions, or credentials).
 *  - `rebuild = true` wipes ONLY volatile Termux system files (`usr/`, `<cache>/tmx/`, stage stamps)
 *    and preserves `$HOME/.pi/agent` and `$HOME/projects`.
 *  - Retry (`rebuild = false`) skips already-stamped healthy stages and resumes ONLY the failed stage.
 */
class TermuxProvisioner(
    private val appContext: Context,
    private val paths: TermuxPaths,
) {
    enum class ProvisionStage(val phaseKey: String) {
        Preflight("termux.preflight"),
        PrebuiltBundle("termux.prebuilt"),
        Bootstrap("termux.bootstrap"),
        Toolchain("termux.toolchain"),
        PiEngine("termux.engine"),
        SdkHost("termux.sdkhost"),
        Verify("termux.verify"),
    }

    enum class FailureReason {
        UnsupportedDevice,
        InsufficientStorage,
        NetworkMirror,
        ToolchainRelocation,
        EnginePayload,
        VerificationFailed,
    }

    class TermuxProvisionException(
        val stage: ProvisionStage,
        val reason: FailureReason,
        message: String,
        cause: Throwable? = null,
    ) : RuntimeProvisioner.ProvisioningException(message, cause)

    data class MirrorSpec(
        val name: String,
        val url: String,
    )

    private data class CommandResult(
        val exitCode: Int,
        val output: String,
        val timedOut: Boolean = false,
    )

    fun ensureReady(
        revision: String,
        apkStamp: String,
        rebuild: Boolean = false,
        repair: Boolean = false,
        onStep: (RuntimeProvisioner.Step) -> Unit = {},
    ) {
        val mode = when {
            rebuild -> RuntimeProvisioner.InstallMode.Rebuild
            repair || isReady(paths) -> RuntimeProvisioner.InstallMode.Update
            else -> RuntimeProvisioner.InstallMode.FirstInstall
        }
        // Track pi-engine.tgz independently of Ubuntu-only payload bumps (ubuntu-base/node/git/proroot).
        val engineDigest = RuntimeProvisioner.packagedPayloadDigest(appContext.assets, "pi-engine") ?: revision
        val expectedStamp = expectedReadyStamp(engineDigest, apkStamp)

        if (!rebuild && !repair && isReady(paths)) {
            val currentStamp = runCatching { paths.readyStampFile.readText().trim() }.getOrNull()
            if (currentStamp == expectedStamp) {
                paths.prepareSkeleton()
                if (!paths.aptConfFile.isFile) {
                    TermuxRelocation.installAptRelocationHook(paths)
                }
                File(paths.projectsRoot, "default").mkdirs()
                return
            }

            // O(1) APK-only fast upgrade path: when an APK update only changed UI/bridge/sdk-host
            // and Termux bootstrap + native toolchain + pi-engine.tgz digest are already intact,
            // refresh sdk-host in ~2ms without spawning bash/node or flashing the 6-step setup UI.
            if (canFastRefreshApkOnly(paths, engineDigest)) {
                paths.prepareSkeleton()
                runCatching {
                    SdkHostInstaller(AndroidHostAssetSource(appContext.assets)).install(paths.sdkHostDir)
                }.onFailure { err ->
                    throw TermuxProvisionException(
                        stage = ProvisionStage.SdkHost,
                        reason = FailureReason.EnginePayload,
                        message = "同步 Termux SDK Host 失败：${err.message ?: err::class.java.simpleName}",
                        cause = err,
                    )
                }
                if (!paths.aptConfFile.isFile) {
                    TermuxRelocation.installAptRelocationHook(paths)
                }
                File(paths.projectsRoot, "default").mkdirs()
                if (writeStampAtomically(paths.readyStampFile, expectedStamp)) {
                    return
                }
            }
        }

        val totalSteps = 6
        fun emit(index: Int, label: String, detail: String? = null, sub: Float? = null, key: String? = null) {
            onStep(
                RuntimeProvisioner.Step(
                    label = label,
                    index = index,
                    total = totalSteps,
                    detail = detail,
                    subProgress = sub,
                    mode = mode,
                    phaseKey = key,
                ),
            )
        }

        emit(0, "检查 Termux 运行条件", "验证 ABI、存储空间与 16 字节双重定位约束", 0.15f, ProvisionStage.Preflight.phaseKey)
        val targetSdk = appContext.applicationInfo.targetSdkVersion
        val cap = TermuxCapability.check(targetSdk, Build.SUPPORTED_ABIS)
        if (!cap.supported) {
            throw TermuxProvisionException(
                stage = ProvisionStage.Preflight,
                reason = FailureReason.UnsupportedDevice,
                message = cap.reason ?: "当前设备或构建不支持内置 Termux 第二系统",
            )
        }
        paths.verifyRelocationInvariant()

        // Reclaim leftover temporary download / staging artifacts before measuring free space.
        cleanupStaleScratchFiles()

        val needsFreshRuntime = rebuild || !TermuxBootstrapInstaller.isInstalled(paths) || !hasNativeToolchain(paths)
        checkStorageBudget(freshRuntime = needsFreshRuntime)

        if (rebuild) {
            wipeVolatileTermuxTree()
        } else if (repair) {
            // Non-destructive repair: re-extract Pi engine, sdk-host, and APT relocation hook
            // while preserving bootstrap, installed pkg packages, and $HOME user data.
            runCatching { paths.engineStampFile.delete() }
            runCatching { paths.readyStampFile.delete() }
        }
        paths.prepareSkeleton()
        if (TermuxBootstrapInstaller.isInstalled(paths) && (repair || !hasNativeToolchain(paths))) {
            // Self-heal broken 0600/0711 permissions (e.g. from older prebuilt unpacks) BEFORE
            // checking toolchain readiness so Retry immediately repairs without a full reinstall.
            runCatching { TermuxRelocation.normalizePrefixPermissions(paths.prefix) }
            if (repair) {
                runCatching { TermuxRelocation.installAptRelocationHook(paths) }
            }
        }

        // Fast-path: if neither bootstrap nor toolchain is complete, try CI prebuilt single-bundle first.
        var installedFromPrebuilt = false
        if (!TermuxBootstrapInstaller.isInstalled(paths) || !isToolchainReady(paths)) {
            if (!TermuxBootstrapInstaller.isInstalled(paths)) {
                emit(1, "检测 Termux 预构建运行包", "优先尝试单包极速通道（失败自动回退镜像源）", 0.05f, ProvisionStage.PrebuiltBundle.phaseKey)
                installedFromPrebuilt = tryInstallPrebuiltBundle { sub, detail ->
                    emit(1, "下载并部署 Termux 预构建包", detail, sub, ProvisionStage.PrebuiltBundle.phaseKey)
                }
            }
        }

        if (!installedFromPrebuilt) {
            // Stage 1: Bootstrap (idempotent; auto-upgrades legacy v1 stamps in-place).
            if (!TermuxBootstrapInstaller.isInstalled(paths)) {
                emit(1, "下载并安装 Termux 基础系统", "自动选择最快镜像源下载 bootstrap-aarch64.zip", 0.02f, ProvisionStage.Bootstrap.phaseKey)
                installBootstrapMultiMirror { sub, detail ->
                    emit(1, "下载并安装 Termux 基础系统", detail, sub, ProvisionStage.Bootstrap.phaseKey)
                }
            } else {
                upgradeBootstrapRelocationIfNeeded { detail ->
                    emit(1, "校验并修复 Termux 基础系统", detail, 0.75f, ProvisionStage.Bootstrap.phaseKey)
                }
                emit(1, "Termux 基础系统已就绪", "跳过重复下载，继续下一步", 0.99f, ProvisionStage.Bootstrap.phaseKey)
            }

            // Stage 2: Native Node.js + git + ripgrep + fd toolchain (resumable).
            if (!isToolchainReady(paths)) {
                emit(2, "安装 Termux 原生 Node.js 与工具链", "自动配置镜像源与缓存路径并重定位安装包", 0.05f, ProvisionStage.Toolchain.phaseKey)
                installNativeToolchain { sub, detail ->
                    emit(2, "安装 Termux 原生 Node.js 与工具链", detail, sub, ProvisionStage.Toolchain.phaseKey)
                }
            } else {
                TermuxRelocation.installAptRelocationHook(paths)
                emit(2, "Termux 原生工具链已就绪", "Node.js、git、ripgrep 与 fd 已安装", 0.99f, ProvisionStage.Toolchain.phaseKey)
            }
        } else {
            emit(2, "Termux 原生工具链已就绪", "已通过预构建单包一键部署完成", 0.99f, ProvisionStage.Toolchain.phaseKey)
        }

        // Stage 3: Bundled Pi Core Engine (offline from APK).
        val engineNeedsExtract = rebuild ||
            !File(paths.piEngineDir, "dist/bundle/index.js").isFile ||
            readStampValue(paths.engineStampFile) != engineDigest
        if (engineNeedsExtract) {
            emit(3, "部署 Pi 核心引擎到 Termux", "从安装包离线解包 pi-engine.tgz（免重复下载）", 0.2f, ProvisionStage.PiEngine.phaseKey)
            installBundledPiEngine(engineDigest)
        } else {
            emit(3, "Pi 核心引擎已就绪", "当前版本与安装包一致", 0.99f, ProvisionStage.PiEngine.phaseKey)
        }

        // Stage 4: SDK Host & isolated Termux workspace skeleton.
        emit(4, "同步 SDK Host 与 Termux 工作区", "准备独立 .pi/agent 与默认项目目录", 0.4f, ProvisionStage.SdkHost.phaseKey)
        runCatching {
            SdkHostInstaller(AndroidHostAssetSource(appContext.assets)).install(paths.sdkHostDir)
        }.onFailure { err ->
            throw TermuxProvisionException(
                stage = ProvisionStage.SdkHost,
                reason = FailureReason.EnginePayload,
                message = "同步 Termux SDK Host 失败：${err.message ?: err::class.java.simpleName}",
                cause = err,
            )
        }
        paths.agentDir.mkdirs()
        File(paths.projectsRoot, "default").mkdirs()

        // Stage 5: Real end-to-end execution verification.
        emit(5, "验证 Termux 原生运行环境", "检查 Shell 与原生 Node.js 执行能力", 0.5f, ProvisionStage.Verify.phaseKey)
        verifyReady()

        if (!writeStampAtomically(paths.readyStampFile, expectedStamp)) {
            throw TermuxProvisionException(
                stage = ProvisionStage.Verify,
                reason = FailureReason.VerificationFailed,
                message = "无法写入 Termux 就绪标记：${paths.readyStampFile.path}",
            )
        }
        emit(5, "Termux 第二系统已就绪", "原生 Bionic 环境验证通过", 0.99f, ProvisionStage.Verify.phaseKey)
    }

    /**
     * Wipe ONLY volatile Termux system files (`usr/`, `<cache>/tmx/`, and stage stamps).
     * Never touches `$HOME/.pi/agent`, `$HOME/projects`, or Ubuntu `<files>/pi/`.
     */
    private fun wipeVolatileTermuxTree() {
        paths.readyStampFile.delete()
        paths.engineStampFile.delete()
        paths.toolchainStampFile.delete()
        paths.stampFile.delete()
        if (paths.prefix.exists()) {
            paths.prefix.deleteRecursively()
        }
        if (paths.cacheRoot.exists()) {
            paths.cacheRoot.deleteRecursively()
        }
        app.pi.bridge.BuiltinMediaStore.invalidate(GuestSystem.Termux)
    }

    private fun cleanupStaleScratchFiles() {
        paths.root.listFiles { f ->
            f.name.startsWith(".bootstrap-download") ||
                f.name.startsWith(".prebuilt-bundle") ||
                f.name.startsWith(".prefix-stage")
        }?.forEach { runCatching { it.deleteRecursively() } }

        paths.aptArchivesPartialDir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
        paths.tmp.listFiles { f -> f.name.startsWith("pi-deb-reloc-") }?.forEach {
            runCatching { it.deleteRecursively() }
        }
    }

    private fun checkStorageBudget(freshRuntime: Boolean) {
        val probeDir = paths.filesDir.takeIf { it.exists() } ?: paths.filesDir.parentFile ?: return
        val available = probeDir.usableSpace
        if (available <= 0L) return
        val required = if (freshRuntime) MIN_FRESH_STORAGE_BYTES else MIN_INCREMENTAL_STORAGE_BYTES
        if (available < required) {
            val missing = (required - available).coerceAtLeast(0L)
            throw TermuxProvisionException(
                stage = ProvisionStage.Preflight,
                reason = FailureReason.InsufficientStorage,
                message = "存储空间不足：准备 Termux 原生环境至少需要 ${RuntimeSpaceBudget.megabytes(required)} MB 可用空间，" +
                    "当前剩余 ${RuntimeSpaceBudget.megabytes(available)} MB，还差 ${RuntimeSpaceBudget.megabytes(missing)} MB。" +
                    "请清理出足够空间后重试。",
            )
        }
    }

    /**
     * Ensure an existing bootstrap tree has BOTH `files` and `cache` 16-byte relocations and
     * a valid `$PREFIX/etc/apt/apt.conf`. Self-heals older `v1` installs in-place without
     * re-downloading `bootstrap-aarch64.zip`.
     */
    private fun upgradeBootstrapRelocationIfNeeded(onDetail: (String) -> Unit) {
        val stamp = runCatching { paths.stampFile.readText().trim() }.getOrNull().orEmpty()
        val needsCacheReloc = !stamp.startsWith("v2:") || !paths.aptConfFile.isFile
        if (!needsCacheReloc) {
            paths.prepareSkeleton()
            return
        }
        onDetail("补齐缓存路径 16 字节重定位与 apt.conf…")
        paths.prepareSkeleton()
        TermuxRelocation.relocateTree(
            rootDir = paths.prefix,
            pairs = TermuxRelocation.pairsFor(paths),
        )
        TermuxRelocation.installAptRelocationHook(paths)
        val newStamp = "v2:upgraded:${paths.targetMarker()}:${paths.targetCacheMarker()}"
        writeStampAtomically(paths.stampFile, newStamp)
    }

    /**
     * Try the CI prebuilt single-bundle fast path (`termux-pi-aarch64.tar.gz` + `.sha256`).
     *
     * Returns `true` if installed and verified completely, or `false` to fall back seamlessly
     * to the staged online `apt` path (e.g. if the release asset is not published yet or unreachable).
     */
    private fun tryInstallPrebuiltBundle(onProgress: (Float, String) -> Unit): Boolean {
        val mirrors = orderedPrebuiltBundleMirrors()
        val tempTar = File(paths.root, ".prebuilt-bundle.tar.gz.part")
        val stageRoot = File(paths.root, ".prefix-stage")

        try {
            for ((idx, mirror) in mirrors.withIndex()) {
                val shaUrl = "${mirror.url}.sha256"
                onProgress(0.06f + idx * 0.02f, "探测预构建包（${mirror.name}）…")
                val expectedSha = fetchSmallText(shaUrl, connectTimeoutMs = PROBE_CONNECT_TIMEOUT_MS, readTimeoutMs = PROBE_READ_TIMEOUT_MS)
                    ?.trim()
                    ?.split(Regex("\\s+"))
                    ?.firstOrNull()
                    ?.takeIf { it.length == 64 && it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F' } }
                    ?: continue

                Log.i(TAG, "Found prebuilt Termux bundle via ${mirror.name}, sha256=${expectedSha.take(12)}")
                try {
                    downloadWithRedirects(mirror.url, tempTar) { bytesRead, contentLength ->
                        if (contentLength > 0L) {
                            val dlFrac = (bytesRead.toFloat() / contentLength.toFloat()).coerceIn(0f, 1f)
                            val mbDone = bytesRead / (1024f * 1024f)
                            val mbTotal = contentLength / (1024f * 1024f)
                            onProgress(
                                0.12f + dlFrac * 0.55f,
                                String.format(Locale.US, "下载预构建运行包（%s）：%.1f / %.1f MB", mirror.name, mbDone, mbTotal),
                            )
                        } else {
                            val mbDone = bytesRead / (1024f * 1024f)
                            onProgress(
                                0.35f,
                                String.format(Locale.US, "下载预构建运行包（%s）：已接收 %.1f MB", mirror.name, mbDone),
                            )
                        }
                    }

                    onProgress(0.70f, "校验预构建包 SHA-256 完整性…")
                    val actualSha = sha256OfFile(tempTar)
                    if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                        Log.w(TAG, "Prebuilt bundle SHA-256 mismatch from ${mirror.name}: expected $expectedSha got $actualSha")
                        tempTar.delete()
                        continue
                    }

                    onProgress(0.78f, "解压预构建运行包到暂存区…")
                    if (stageRoot.exists()) stageRoot.deleteRecursively()
                    stageRoot.mkdirs()
                    FileInputStream(tempTar).buffered(64 * 1024).use { stream ->
                        TarExtractor(stageRoot).extractGzip(stream)
                    }

                    val stagedUsr = File(stageRoot, "usr").takeIf { it.isDirectory } ?: stageRoot
                    val stagedBash = File(stagedUsr, "bin/bash")
                    val stagedNode = File(stagedUsr, "bin/node")
                    if (!stagedBash.exists() || !stagedNode.exists()) {
                        Log.w(TAG, "Prebuilt bundle missing bin/bash or bin/node; falling back to online apt")
                        stageRoot.deleteRecursively()
                        return false
                    }

                    onProgress(0.90f, "切换并配置预构建 Termux 前缀…")
                    if (paths.prefix.exists() && !paths.prefix.deleteRecursively()) {
                        throw IOException("无法清理旧的 Termux 前缀目录：${paths.prefix.path}")
                    }
                    moveOrCopyTreePreservingLinks(stagedUsr, paths.prefix)
                    paths.prepareSkeleton()
                    // Normalize all directory/binary/shared-lib modes (heals 0700/0600/0711 quirks).
                    TermuxRelocation.normalizePrefixPermissions(paths.prefix)
                    if (!hasNativeToolchain(paths)) {
                        Log.w(TAG, "Prebuilt bundle bin/node is still not executable after permission normalization")
                        return false
                    }
                    // Write explicit apt.conf & auto-relocation hook for the current package paths.
                    TermuxRelocation.installAptRelocationHook(paths)

                    writeStampAtomically(paths.stampFile, "v2:prebuilt:$actualSha")
                    writeStampAtomically(paths.toolchainStampFile, "v2:prebuilt:$actualSha")
                    onProgress(0.99f, "预构建 Termux 运行包部署完成")
                    return true
                } catch (e: Throwable) {
                    Log.w(TAG, "Prebuilt bundle attempt failed on ${mirror.name}: ${e.message}")
                    tempTar.delete()
                    stageRoot.deleteRecursively()
                }
            }
        } finally {
            runCatching { tempTar.delete() }
            runCatching { if (stageRoot.exists()) stageRoot.deleteRecursively() }
        }
        return false
    }

    private fun installBootstrapMultiMirror(onProgress: (Float, String) -> Unit) {
        val mirrors = orderedBootstrapMirrors()
        val tempZip = File(paths.root, ".bootstrap-download.zip.part")
        val errors = mutableListOf<String>()
        var downloaded = false

        try {
            for ((idx, mirror) in mirrors.withIndex()) {
                val mirrorLabel = "${mirror.name} (${idx + 1}/${mirrors.size})"
                onProgress(0.05f, "正在连接 $mirrorLabel…")
                try {
                    downloadWithRedirects(mirror.url, tempZip) { bytesRead, contentLength ->
                        if (contentLength > 0L) {
                            val dlFrac = (bytesRead.toFloat() / contentLength.toFloat()).coerceIn(0f, 1f)
                            val mbDone = bytesRead / (1024f * 1024f)
                            val mbTotal = contentLength / (1024f * 1024f)
                            onProgress(
                                0.05f + dlFrac * 0.55f,
                                String.format(Locale.US, "下载 %s：%.1f / %.1f MB", mirror.name, mbDone, mbTotal),
                            )
                        } else {
                            val mbDone = bytesRead / (1024f * 1024f)
                            onProgress(
                                0.25f,
                                String.format(Locale.US, "下载 %s：已接收 %.1f MB", mirror.name, mbDone),
                            )
                        }
                    }
                    if (tempZip.length() < MIN_BOOTSTRAP_BYTES) {
                        throw IOException("文件过小（${tempZip.length()} 字节），可能被拦截或返回了错误页")
                    }
                    if (!hasZipMagic(tempZip)) {
                        throw IOException("下载内容不是有效的 ZIP 归档（可能镜像返回了 HTML 错误页）")
                    }
                    downloaded = true
                    break
                } catch (e: Throwable) {
                    val msg = "${mirror.name}: ${e.message ?: e::class.java.simpleName}"
                    Log.w(TAG, "Termux bootstrap mirror failed: $msg")
                    errors += msg
                    tempZip.delete()
                }
            }

            if (!downloaded) {
                throw TermuxProvisionException(
                    stage = ProvisionStage.Bootstrap,
                    reason = FailureReason.NetworkMirror,
                    message = "所有 Termux 引导包镜像均下载失败：\n" + errors.joinToString("\n"),
                )
            }

            try {
                FileInputStream(tempZip).buffered(64 * 1024).use { stream ->
                    TermuxBootstrapInstaller.installFromZipStream(
                        paths = paths,
                        zipStream = stream,
                        onProgress = { progress ->
                            val mapped = 0.60f + progress.fraction.coerceIn(0f, 1f) * 0.38f
                            onProgress(mapped, progress.detail)
                        },
                    )
                }
            } catch (e: Throwable) {
                throw TermuxProvisionException(
                    stage = ProvisionStage.Bootstrap,
                    reason = FailureReason.ToolchainRelocation,
                    message = "解压或重定位 Termux 基础系统失败：${e.message ?: e::class.java.simpleName}",
                    cause = e,
                )
            }
        } finally {
            runCatching { tempZip.delete() }
        }
    }

    private fun installNativeToolchain(onProgress: (Float, String) -> Unit) {
        paths.prepareSkeleton()
        // Always write explicit apt.conf (pointing Dir::Cache to app.pi/cache/tmx/apt) BEFORE
        // invoking apt-get, and temporarily remove pre-install hook while we batch-relocate debs.
        TermuxRelocation.writeAptConf(paths)
        paths.aptHookConf.delete()
        // Clean stale partial downloads so a retry never chokes on truncated .deb files.
        paths.aptArchivesPartialDir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }

        val mirrors = orderedAptMirrors()
        val mirrorErrors = mutableListOf<String>()
        var activeMirror: MirrorSpec? = null

        for ((idx, mirror) in mirrors.withIndex()) {
            onProgress(0.08f + idx * 0.03f, "同步软件源索引：${mirror.name}…")
            writeSourcesList(mirror.url)
            val upd = runTermuxShell(
                "apt-get update -o Acquire::Retries=2 -o Acquire::http::Timeout=25 -o Acquire::https::Timeout=25",
                timeoutMs = 120_000L,
            )
            if (upd.exitCode == 0) {
                activeMirror = mirror
                break
            }
            val detail = "${mirror.name}: exit ${upd.exitCode} ${upd.output.takeLast(240).trim()}"
            Log.w(TAG, "Termux apt mirror failed: $detail")
            mirrorErrors += detail
        }

        if (activeMirror == null) {
            throw TermuxProvisionException(
                stage = ProvisionStage.Toolchain,
                reason = FailureReason.NetworkMirror,
                message = "所有 Termux 软件源镜像同步失败：\n" + mirrorErrors.joinToString("\n"),
            )
        }

        onProgress(0.25f, "正在从 ${activeMirror.name} 下载 Node.js、git、ripgrep、fd…")
        val chosenPackages = downloadToolchainPackages()

        val debs = paths.aptArchivesDir
            .listFiles { file -> file.isFile && file.name.endsWith(".deb") }
            ?.sortedBy { it.name }
            .orEmpty()
        if (debs.isEmpty()) {
            if (paths.nodeBinary.isFile) {
                TermuxRelocation.normalizePrefixPermissions(paths.prefix)
                if (hasNativeToolchain(paths)) {
                    onProgress(0.96f, "配置 apt 自动重定位钩子…")
                    TermuxRelocation.installAptRelocationHook(paths)
                    writeStampAtomically(paths.toolchainStampFile, "v2:apt:${chosenPackages.joinToString(",")}")
                    return
                }
            }
            throw TermuxProvisionException(
                stage = ProvisionStage.Toolchain,
                reason = FailureReason.NetworkMirror,
                message = "apt 未在 ${paths.aptArchivesDir.path} 下载到任何 .deb 安装包（软件源索引或缓存目录异常）",
            )
        }

        val pairs = TermuxRelocation.pairsFor(paths)
        val workRoot = File(paths.tmp, "pi-deb-reloc-${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            for ((index, deb) in debs.withIndex()) {
                val frac = 0.50f + (index.toFloat() / debs.size.toFloat()) * 0.30f
                onProgress(frac, "重定位安装包 (${index + 1}/${debs.size})：${deb.nameWithoutExtension.take(36)}")
                relocateSingleDeb(deb, workRoot, pairs)
            }
        } finally {
            runCatching { workRoot.deleteRecursively() }
        }

        onProgress(0.84f, "正在安装已重定位的原生工具链…")
        // Repacking with `dpkg-deb -Znone -b` changes every .deb's file size and SHA256 relative
        // to the upstream `Packages` index, so `apt-get install --no-download` always rejects the
        // relocated archives with "Unable to fetch some archives". Install the relocated .deb
        // files directly via `dpkg -i` (which unpacks all archives together, then configures in
        // dependency order without validating remote index hashes).
        val installCmd = buildOfflineDebInstallCommand(debs)
        val installRes = runTermuxShell(installCmd, timeoutMs = 240_000L)
        if (installRes.exitCode != 0) {
            throw TermuxProvisionException(
                stage = ProvisionStage.Toolchain,
                reason = FailureReason.ToolchainRelocation,
                message = "安装 Termux 工具链失败（exit ${installRes.exitCode}）：${installRes.output.takeLast(600).trim()}",
            )
        }

        paths.aptArchivesDir.listFiles { f -> f.isFile && f.name.endsWith(".deb") }?.forEach {
            runCatching { it.delete() }
        }

        onProgress(0.94f, "校验并规范工具链执行权限…")
        TermuxRelocation.normalizePrefixPermissions(paths.prefix)

        onProgress(0.96f, "配置 apt 自动重定位钩子…")
        TermuxRelocation.installAptRelocationHook(paths)
        writeStampAtomically(paths.toolchainStampFile, "v2:apt:${chosenPackages.joinToString(",")}")
    }

    private fun downloadToolchainPackages(): List<String> {
        // Upstream Termux split `npm` out of `nodejs-lts` (>24.13.0) into a standalone package
        // (`Recommends: npm`, not `Depends: npm`). Try installing `npm` alongside `nodejs-lts`
        // first, falling back smoothly on older mirrors where `nodejs-lts` still bundles `npm`.
        val candidates = listOf(
            listOf("nodejs-lts", "npm", "git", "ripgrep", "fd"),
            listOf("nodejs", "npm", "git", "ripgrep", "fd"),
            listOf("nodejs-lts", "git", "ripgrep", "fd"),
            listOf("nodejs", "git", "ripgrep", "fd"),
            listOf("nodejs-lts", "git"),
            listOf("nodejs", "git"),
        )
        var lastError = ""
        for (pkgs in candidates) {
            clearCachedDebArchives()
            val cmd = "DEBIAN_FRONTEND=noninteractive apt-get install -y -d " +
                "-o Acquire::Retries=2 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 " +
                pkgs.joinToString(" ")
            val res = runTermuxShell(cmd, timeoutMs = 300_000L)
            if (res.exitCode == 0) {
                return pkgs
            }
            lastError = "pkgs=${pkgs.joinToString(",")}: exit=${res.exitCode} ${res.output.takeLast(320).trim()}"
            Log.w(TAG, "Termux apt download candidate failed: $lastError")
        }
        val reason = if (lastError.contains("Permission denied", ignoreCase = true) ||
            lastError.contains("dpkg", ignoreCase = true)
        ) {
            FailureReason.ToolchainRelocation
        } else {
            FailureReason.NetworkMirror
        }
        throw TermuxProvisionException(
            stage = ProvisionStage.Toolchain,
            reason = reason,
            message = "下载 Termux Node.js/git 工具链失败：$lastError",
        )
    }

    private fun clearCachedDebArchives() {
        paths.aptArchivesDir.listFiles { f -> f.isFile && f.name.endsWith(".deb") }?.forEach {
            runCatching { it.delete() }
        }
        paths.aptArchivesPartialDir.listFiles()?.forEach {
            runCatching { it.deleteRecursively() }
        }
    }

    private fun relocateSingleDeb(
        deb: File,
        workRoot: File,
        pairs: List<TermuxRelocation.ReplacementPair>,
    ) {
        val pkgDir = File(workRoot, "pkg")
        val outDeb = File(workRoot, "out.deb")
        if (pkgDir.exists()) pkgDir.deleteRecursively()
        if (outDeb.exists()) outDeb.delete()

        val debPath = TermuxPaths.normalizeAndroidDataPath(deb.path)
        val pkgPath = TermuxPaths.normalizeAndroidDataPath(pkgDir.path)
        val outPath = TermuxPaths.normalizeAndroidDataPath(outDeb.path)

        val unpackRes = runTermuxShell(
            "dpkg-deb -R ${ShellQuote.quote(debPath)} ${ShellQuote.quote(pkgPath)}",
            timeoutMs = 90_000L,
        )
        if (unpackRes.exitCode != 0) {
            // Delete corrupt .deb so the next retry downloads a fresh copy instead of repeating the failure.
            runCatching { deb.delete() }
            throw TermuxProvisionException(
                stage = ProvisionStage.Toolchain,
                reason = FailureReason.ToolchainRelocation,
                message = "解包 ${deb.name} 失败（exit ${unpackRes.exitCode}）：${unpackRes.output.takeLast(300).trim()}",
            )
        }

        TermuxRelocation.relocateDebTree(pkgDir, pairs)

        val repackRes = runTermuxShell(
            "dpkg-deb -Znone -b ${ShellQuote.quote(pkgPath)} ${ShellQuote.quote(outPath)}",
            timeoutMs = 90_000L,
        )
        if (repackRes.exitCode != 0) {
            throw TermuxProvisionException(
                stage = ProvisionStage.Toolchain,
                reason = FailureReason.ToolchainRelocation,
                message = "重打包 ${deb.name} 失败（exit ${repackRes.exitCode}）：${repackRes.output.takeLast(300).trim()}",
            )
        }

        if (!outDeb.renameTo(deb)) {
            outDeb.copyTo(deb, overwrite = true)
            outDeb.delete()
        }
        pkgDir.deleteRecursively()
    }

    private fun installBundledPiEngine(revision: String) {
        val assetPath = "runtime/${RuntimeProvisioner.ENGINE_ARCHIVE}"
        paths.piOpt.mkdirs()
        try {
            appContext.assets.open(assetPath).use { raw ->
                BufferedInputStream(raw, 64 * 1024).use { stream ->
                    TarExtractor(paths.piOpt).extractGzip(stream)
                }
            }
        } catch (e: IOException) {
            throw TermuxProvisionException(
                stage = ProvisionStage.PiEngine,
                reason = FailureReason.EnginePayload,
                message = "无法从安装包解包 Pi 引擎（$assetPath）：${e.message}",
                cause = e,
            )
        }

        val cliBundle = File(paths.piEngineDir, "dist/bundle/cli.js")
        val cliFallback = File(paths.piEngineDir, "dist/cli.js")
        val cliPath = when {
            cliBundle.isFile -> "${paths.canonicalPiDirPath()}/dist/bundle/cli.js"
            cliFallback.isFile -> "${paths.canonicalPiDirPath()}/dist/cli.js"
            else -> throw TermuxProvisionException(
                stage = ProvisionStage.PiEngine,
                reason = FailureReason.EnginePayload,
                message = "Termux 解包 Pi 引擎后未找到入口文件：${cliBundle.path}",
            )
        }

        val prefix = paths.canonicalPrefixPath()
        val node = paths.canonicalNodePath()
        val piWrapper = File(paths.bin, "pi")
        app.pi.runtime.AtomicFiles.writeTextIfChanged(
            target = piWrapper,
            text = """
            #!$prefix/bin/sh
            exec "$node" "$cliPath" "${'$'}@"
            """.trimIndent() + "\n",
            executable = true,
            worldReadable = true,
        )
        TermuxRelocation.setPosixMode(piWrapper, "rwxr-xr-x", executable = true)
        writeStampAtomically(paths.engineStampFile, revision)
    }

    /**
     * Move [sourceDir] into [targetDir], falling back to a symlink- and POSIX-mode-preserving
     * recursive copy (never Kotlin `copyRecursively`, which dereferences symlinks and drops modes).
     */
    private fun moveOrCopyTreePreservingLinks(sourceDir: File, targetDir: File) {
        if (sourceDir.renameTo(targetDir)) return
        val moved = runCatching {
            Files.move(sourceDir.toPath(), targetDir.toPath(), StandardCopyOption.REPLACE_EXISTING)
            true
        }.getOrDefault(false)
        if (moved) return

        copyTreePreservingLinks(sourceDir, targetDir)
    }

    private fun copyTreePreservingLinks(sourceDir: File, targetDir: File) {
        targetDir.mkdirs()
        TermuxRelocation.setPosixMode(targetDir, "rwxr-xr-x", executable = true)
        val children = sourceDir.listFiles() ?: return
        for (child in children) {
            val srcPath = child.toPath()
            val dstFile = File(targetDir, child.name)
            val dstPath = dstFile.toPath()
            if (Files.isSymbolicLink(srcPath)) {
                val linkTarget = Files.readSymbolicLink(srcPath)
                if (Files.exists(dstPath, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(dstPath)) {
                    Files.delete(dstPath)
                }
                Files.createSymbolicLink(dstPath, linkTarget)
            } else if (Files.isDirectory(srcPath, LinkOption.NOFOLLOW_LINKS)) {
                copyTreePreservingLinks(child, dstFile)
            } else if (Files.isRegularFile(srcPath, LinkOption.NOFOLLOW_LINKS)) {
                Files.copy(
                    srcPath,
                    dstPath,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.COPY_ATTRIBUTES,
                )
            }
        }
    }

    private fun verifyReady() {
        val shellCheck = TermuxBootstrapInstaller.verify(paths)
        if (!shellCheck.ok) {
            throw TermuxProvisionException(
                stage = ProvisionStage.Verify,
                reason = FailureReason.VerificationFailed,
                message = shellCheck.detail,
            )
        }
        val nodeCheck = runTermuxShell("node --version", timeoutMs = 15_000L)
        if (nodeCheck.exitCode != 0 || !nodeCheck.output.trim().startsWith("v")) {
            throw TermuxProvisionException(
                stage = ProvisionStage.Verify,
                reason = FailureReason.VerificationFailed,
                message = "Termux 原生 Node.js 自检失败（exit ${nodeCheck.exitCode}）：${nodeCheck.output.take(240)}",
            )
        }
    }

    private fun writeSourcesList(mirrorUrl: String) {
        app.pi.runtime.AtomicFiles.writeTextIfChanged(
            target = paths.aptSourcesList,
            text = "deb $mirrorUrl stable main\n",
            worldReadable = true,
        )
        val listDir = paths.aptSourcesListDir
        if (listDir.isDirectory) {
            listDir.listFiles { f -> f.isFile && f.name.endsWith(".list") }?.forEach {
                runCatching { it.delete() }
            }
        }
    }

    private fun writeStampAtomically(target: File, content: String): Boolean {
        return runCatching {
            app.pi.runtime.AtomicFiles.writeText(target, content + "\n", fsync = true)
            true
        }.getOrDefault(false)
    }

    private fun runTermuxShell(command: String, timeoutMs: Long): CommandResult {
        val argv = TermuxEnvironment.buildShellCommand(paths, "umask 0022\n$command")
        val builder = TermuxEnvironment.configureProcessBuilder(
            ProcessBuilder(argv).redirectErrorStream(true),
            paths,
            cwd = paths.home,
        )
        val proc = builder.start()
        val outBuf = StringBuilder()
        val readerThread = Thread {
            runCatching {
                proc.inputStream.bufferedReader().use { reader ->
                    val buf = CharArray(4096)
                    while (true) {
                        val n = reader.read(buf)
                        if (n < 0) break
                        if (outBuf.length < MAX_CAPTURED_OUTPUT) {
                            outBuf.append(buf, 0, n)
                        }
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
        val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            proc.destroyForcibly()
            runCatching { proc.inputStream.close() }
            runCatching { proc.outputStream.close() }
            readerThread.join(1000L)
            return CommandResult(exitCode = -1, output = outBuf.toString(), timedOut = true)
        }
        runCatching { proc.outputStream.close() }
        readerThread.join(2000L)
        return CommandResult(exitCode = proc.exitValue(), output = outBuf.toString())
    }

    private fun fetchSmallText(
        startUrl: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): String? {
        return runCatching {
            var currentUrl = startUrl
            var redirects = 0
            while (redirects < MAX_REDIRECTS) {
                val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "PiAndroid-TermuxProvisioner/2.0")
                    setRequestProperty("Accept", "text/plain, */*")
                }
                try {
                    val code = conn.responseCode
                    if (code in 301..308 && code != 304) {
                        val location = conn.getHeaderField("Location") ?: return null
                        currentUrl = URL(URL(currentUrl), location).toString()
                        redirects++
                        continue
                    }
                    if (code !in 200..299) return null
                    return conn.inputStream.bufferedReader().use { it.readText().take(4096) }
                } finally {
                    conn.disconnect()
                }
            }
            null
        }.getOrNull()
    }

    private fun downloadWithRedirects(
        startUrl: String,
        targetFile: File,
        onBytes: (read: Long, total: Long) -> Unit,
    ) {
        var currentUrl = startUrl
        var redirects = 0
        while (redirects < MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "PiAndroid-TermuxProvisioner/2.0")
                setRequestProperty("Accept", "*/*")
            }
            try {
                val code = conn.responseCode
                if (code in 301..308 && code != 304) {
                    val location = conn.getHeaderField("Location")
                        ?: throw IOException("HTTP $code without Location header")
                    currentUrl = URL(URL(currentUrl), location).toString()
                    redirects++
                    continue
                }
                if (code !in 200..299) {
                    throw IOException("HTTP $code")
                }
                val contentLength = conn.contentLengthLong
                targetFile.parentFile?.mkdirs()
                var totalRead = 0L
                var lastReportMs = 0L
                val buf = ByteArray(32 * 1024)
                conn.inputStream.use { input ->
                    FileOutputStream(targetFile).use { output ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            totalRead += n
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 200L) {
                                lastReportMs = now
                                onBytes(totalRead, contentLength)
                            }
                        }
                        output.flush()
                    }
                }
                onBytes(totalRead, contentLength)
                return
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("Too many HTTP redirects (> $MAX_REDIRECTS)")
    }

    private fun sha256OfFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun hasZipMagic(file: File): Boolean {
        if (file.length() < 4L) return false
        val header = ByteArray(4)
        FileInputStream(file).use { input ->
            if (input.read(header) < 4) return false
        }
        return header[0] == 0x50.toByte() && header[1] == 0x4B.toByte()
    }

    companion object {
        /**
         * Build the offline install command for relocated `.deb` archives.
         *
         * Must invoke `dpkg -i` directly rather than `apt-get install --no-download`: repacking
         * relocated `.deb` files alters their byte size and SHA256, which causes `apt-get` to
         * reject them against the remote `Packages` index.
         */
        internal fun buildOfflineDebInstallCommand(debFiles: List<File>): String {
            require(debFiles.isNotEmpty()) { "debFiles must not be empty" }
            val quotedPaths = debFiles.joinToString(" ") { deb ->
                ShellQuote.quote(TermuxPaths.normalizeAndroidDataPath(deb.path))
            }
            return "DEBIAN_FRONTEND=noninteractive dpkg --force-confdef --force-confnew -i $quotedPaths && " +
                "DEBIAN_FRONTEND=noninteractive dpkg --configure -a"
        }

        private const val TAG = "TermuxProvisioner"
        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 90_000
        private const val PROBE_CONNECT_TIMEOUT_MS = 6_000
        private const val PROBE_READ_TIMEOUT_MS = 8_000
        private const val MAX_REDIRECTS = 6
        private const val MIN_BOOTSTRAP_BYTES = 5L * 1024 * 1024
        private const val MIN_FRESH_STORAGE_BYTES = 320L * 1024 * 1024
        private const val MIN_INCREMENTAL_STORAGE_BYTES = 96L * 1024 * 1024
        private const val MAX_CAPTURED_OUTPUT = 64 * 1024

        private const val GITHUB_BOOTSTRAP_URL =
            TermuxBootstrapInstaller.DEFAULT_BOOTSTRAP_URL

        /** CI prebuilt single-bundle release asset (pre-relocated for `app.pi`). */
        const val PREBUILT_BUNDLE_URL: String =
            "https://github.com/heikeyangle-code/pi-android/releases/download/termux-runtime-latest/termux-pi-aarch64.tar.gz"

        val PREBUILT_MIRRORS_GLOBAL: List<MirrorSpec> = listOf(
            MirrorSpec("GitHub Release", PREBUILT_BUNDLE_URL),
            MirrorSpec("GHFast Mirror", "https://ghfast.top/$PREBUILT_BUNDLE_URL"),
            MirrorSpec("GH-Proxy Mirror", "https://gh-proxy.com/$PREBUILT_BUNDLE_URL"),
        )

        val PREBUILT_MIRRORS_CN: List<MirrorSpec> = listOf(
            MirrorSpec("GHFast 镜像", "https://ghfast.top/$PREBUILT_BUNDLE_URL"),
            MirrorSpec("GH-Proxy 镜像", "https://gh-proxy.com/$PREBUILT_BUNDLE_URL"),
            MirrorSpec("GitHub 官方源", PREBUILT_BUNDLE_URL),
        )

        val BOOTSTRAP_MIRRORS_GLOBAL: List<MirrorSpec> = listOf(
            MirrorSpec("GitHub Official", GITHUB_BOOTSTRAP_URL),
            MirrorSpec("GHFast Mirror", "https://ghfast.top/$GITHUB_BOOTSTRAP_URL"),
            MirrorSpec("GH-Proxy Mirror", "https://gh-proxy.com/$GITHUB_BOOTSTRAP_URL"),
            MirrorSpec("GHProxy Mirror", "https://mirror.ghproxy.com/$GITHUB_BOOTSTRAP_URL"),
        )

        val BOOTSTRAP_MIRRORS_CN: List<MirrorSpec> = listOf(
            MirrorSpec("GHFast 镜像", "https://ghfast.top/$GITHUB_BOOTSTRAP_URL"),
            MirrorSpec("GH-Proxy 镜像", "https://gh-proxy.com/$GITHUB_BOOTSTRAP_URL"),
            MirrorSpec("GHProxy 镜像", "https://mirror.ghproxy.com/$GITHUB_BOOTSTRAP_URL"),
            MirrorSpec("GitHub 官方源", GITHUB_BOOTSTRAP_URL),
        )

        val APT_MIRRORS_GLOBAL: List<MirrorSpec> = listOf(
            MirrorSpec("Termux Official CDN", "https://packages-cf.termux.dev/apt/termux-main"),
            MirrorSpec("Tsinghua TUNA", "https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main"),
            MirrorSpec("USTC Mirror", "https://mirrors.ustc.edu.cn/termux/apt/termux-main"),
            MirrorSpec("BFSU Mirror", "https://mirrors.bfsu.edu.cn/termux/apt/termux-main"),
        )

        val APT_MIRRORS_CN: List<MirrorSpec> = listOf(
            MirrorSpec("清华 TUNA 镜像", "https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main"),
            MirrorSpec("中科大 USTC 镜像", "https://mirrors.ustc.edu.cn/termux/apt/termux-main"),
            MirrorSpec("北外 BFSU 镜像", "https://mirrors.bfsu.edu.cn/termux/apt/termux-main"),
            MirrorSpec("Termux 官方源", "https://packages-cf.termux.dev/apt/termux-main"),
        )

        fun orderedPrebuiltBundleMirrors(locale: Locale = Locale.getDefault()): List<MirrorSpec> =
            if (locale.language.equals("zh", ignoreCase = true)) PREBUILT_MIRRORS_CN else PREBUILT_MIRRORS_GLOBAL

        fun orderedBootstrapMirrors(locale: Locale = Locale.getDefault()): List<MirrorSpec> =
            if (locale.language.equals("zh", ignoreCase = true)) BOOTSTRAP_MIRRORS_CN else BOOTSTRAP_MIRRORS_GLOBAL

        fun orderedAptMirrors(locale: Locale = Locale.getDefault()): List<MirrorSpec> =
            if (locale.language.equals("zh", ignoreCase = true)) APT_MIRRORS_CN else APT_MIRRORS_GLOBAL

        fun hasNativeToolchain(paths: TermuxPaths): Boolean =
            paths.nodeBinary.isFile && paths.nodeBinary.canExecute()

        fun isToolchainReady(paths: TermuxPaths): Boolean =
            hasNativeToolchain(paths) && paths.toolchainStampFile.isFile

        fun isReady(paths: TermuxPaths): Boolean =
            paths.readyStampFile.isFile &&
                TermuxBootstrapInstaller.isInstalled(paths) &&
                hasNativeToolchain(paths) &&
                File(paths.sdkHostDir, SdkHostLaunch.BUNDLE_FILE).isFile

        /**
         * True when an APK upgrade only needs an in-place `sdk-host` refresh and stamp bump,
         * skipping the 6-step provisioning UI and subprocess self-check.
         */
        internal fun canFastRefreshApkOnly(paths: TermuxPaths, expectedEngineDigest: String): Boolean =
            isReady(paths) &&
                isToolchainReady(paths) &&
                File(paths.piEngineDir, "dist/bundle/index.js").isFile &&
                readStampValue(paths.engineStampFile) == expectedEngineDigest

        internal fun expectedReadyStamp(revision: String, apkStamp: String): String =
            "v2|$revision|$apkStamp"

        private fun readStampValue(stampFile: File): String? {
            if (!stampFile.isFile) return null
            return runCatching { stampFile.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
        }
    }
}
