package app.pi.engine

import app.pi.i18n.tr
import app.pi.runtime.RuntimeProvisioner
import app.pi.runtime.termux.GuestSystem
import app.pi.runtime.termux.TermuxProvisioner
import androidx.compose.runtime.Immutable

/**
 * Dual-system-aware failure classification for the boot and recovery screen.
 *
 * Every failure carries:
 *  - [system]: which guest environment (`Ubuntu 24.04` or `Termux`) actually failed.
 *  - [kind]: the exact root category so copy and recovery buttons match reality.
 *  - Plain-text [title], [explanation], and [footnote] with ZERO raw Markdown asterisks (`**`)
 *    and ZERO cross-system wording (Termux never mentions Ubuntu containers or ephemeral trees).
 */
enum class EngineFailureKind {
    /** Network or mirror download error (e.g. Termux bootstrap / apt mirror sync). */
    NetworkMirror,

    /** Termux toolchain install, 16-byte relocation, or verification failure. */
    TermuxToolchain,

    /** Ubuntu 24.04 container payload unpack, tree audit, or runtime self-check failure. */
    UbuntuRuntime,

    /** Insufficient free disk space on the device. */
    InsufficientStorage,

    /** Device ABI or APK targetSdk does not support the chosen system (e.g. modern36 for Termux). */
    UnsupportedSystem,

    /** Workspace switch failed on both the target workspace and the rollback workspace. */
    WorkspaceSwitch,

    /** Process terminated by Android signal (LMK / phantom process killer / SIGKILL / SIGTERM). */
    KilledBySystem,

    /** Node.js V8 heap exhausted (exit 134 or V8 FATAL ERROR). */
    OutOfMemory,

    /** Startup flags, extension load error, or invalid model configuration. */
    Configuration,

    /** Unexpected engine exit while the underlying environment itself is intact. */
    Crashed,
}

/**
 * Structured presentation model rendered by `BootScreen` on `Boot.Failed`.
 */
@Immutable
data class EngineFailure(
    val kind: EngineFailureKind,
    val system: GuestSystem = GuestSystem.Ubuntu,
    val title: String,
    val explanation: String,
    val detail: String?,
    val stageLabel: String? = null,
    val primaryActionLabel: String = tr("重试启动", "Retry"),
    val secondaryAction: SecondaryAction? = null,
    val footnote: String? = null,
    val rebuildOffered: Boolean = secondaryAction?.destructive == true,
) {
    data class SecondaryAction(
        val label: String,
        val destructive: Boolean,
        val mode: RecoveryAction,
    )

    enum class RecoveryAction {
        Retry,
        Repair,
        ResetSystem,
    }

    /**
     * Decide whether tapping the primary retry button runs a non-destructive repair pass.
     *
     *  - Ubuntu runtime failures run a single non-destructive [RetryMode.Repair] on the first retry
     *    (re-extracts payloads over the tree without deleting user packages), then fall back to
     *    [RetryMode.Plain].
     *  - Termux provisioning is already staged & idempotent, so [RetryMode.Plain] automatically
     *    resumes only the failed stage and repairs missing `apt.conf` / cache relocation.
     *  - Process-exit failures (OOM, killed, config, crash) never re-unpack the runtime.
     */
    fun retryMode(repairAttempted: Boolean): RetryMode =
        if (system == GuestSystem.Ubuntu && kind == EngineFailureKind.UbuntuRuntime && !repairAttempted) {
            RetryMode.Repair
        } else {
            RetryMode.Plain
        }
}

/** Retry intensity resolved by [EngineFailure.retryMode]. */
enum class RetryMode {
    /** Standard boot / resumable staged retry. */
    Plain,

    /** Non-destructive Ubuntu payload repair (re-extracts over tree, preserves user packages). */
    Repair,
}

object EngineFailureClassify {

    /**
     * Classify a runtime provisioning or startup-preparation failure for [system].
     *
     * Prefers structured exception types ([TermuxProvisioner.TermuxProvisionException] and
     * [RuntimeProvisioner.ProvisioningException]) and falls back to message inspection when
     * only text is available.
     */
    fun provisioning(
        system: GuestSystem = GuestSystem.Ubuntu,
        message: String,
        detail: String?,
        cause: Throwable? = null,
        stageLabel: String? = null,
    ): EngineFailure {
        val combined = listOfNotNull(message, detail, cause?.message).joinToString("\n")

        // 1. Storage shortage (both Ubuntu and Termux)
        val isStorage = (cause as? TermuxProvisioner.TermuxProvisionException)?.reason ==
            TermuxProvisioner.FailureReason.InsufficientStorage ||
            (cause as? RuntimeProvisioner.ProvisioningException)?.failureKind ==
            RuntimeProvisioner.FailureKind.InsufficientStorage ||
            looksLikeStorageShortage(combined)

        if (isStorage) {
            return EngineFailure(
                kind = EngineFailureKind.InsufficientStorage,
                system = system,
                title = tr("可用存储空间不足", "Insufficient Storage Space"),
                explanation = if (system == GuestSystem.Termux) {
                    tr(
                        "设备剩余空间不足，无法完成 Termux 原生环境的下载与解压。请清理出至少 350 MB 空间后点「重试当前步骤」，已完成的阶段会自动保留。",
                        "Not enough free storage to download and unpack the Termux native environment. Free at least 350 MB and tap Retry; completed stages are preserved.",
                    )
                } else {
                    tr(
                        "设备剩余空间不足，无法完成 Ubuntu 24.04 运行时解压。请清理出足够空间后点「重试启动」，已有会话与工作区不会丢失。",
                        "Not enough free storage to unpack the Ubuntu 24.04 runtime. Free up space and tap Retry; your sessions and workspaces are safe.",
                    )
                },
                detail = detail ?: message.takeIf { it.isNotBlank() },
                stageLabel = stageLabel ?: tr("存储空间检查", "Storage Check"),
                primaryActionLabel = if (system == GuestSystem.Termux) {
                    tr("重试当前步骤", "Retry Step")
                } else {
                    tr("重试启动", "Retry")
                },
                secondaryAction = null,
                footnote = tr(
                    "清理系统缓存或不需要的大文件即可释放空间；无需重置运行环境。",
                    "Clearing app caches or unused files frees space; resetting the runtime is not needed.",
                ),
            )
        }

        // 2. Termux-specific structured failures
        if (system == GuestSystem.Termux) {
            val termuxCause = cause as? TermuxProvisioner.TermuxProvisionException
            val resolvedStage = stageLabel ?: termuxCause?.stage?.let(::termuxStageLabel)

            if (termuxCause?.reason == TermuxProvisioner.FailureReason.UnsupportedDevice ||
                looksLikeUnsupportedTermux(combined)
            ) {
                return EngineFailure(
                    kind = EngineFailureKind.UnsupportedSystem,
                    system = GuestSystem.Termux,
                    title = tr("当前构建不支持 Termux", "Termux Not Supported"),
                    explanation = tr(
                        "内置 Termux 原生环境需要 arm64-v8a 设备以及 sideload28 安装包（targetSdk 28）以允许直接执行本地二进制。你可以直接切回离线内置的 Ubuntu 24.04 环境。",
                        "Built-in Termux native mode requires an arm64-v8a device and the sideload28 build (targetSdk 28). You can switch straight to the bundled Ubuntu 24.04 environment.",
                    ),
                    detail = detail ?: message.takeIf { it.isNotBlank() },
                    stageLabel = resolvedStage ?: tr("兼容性检查", "Compatibility"),
                    primaryActionLabel = tr("重新检测", "Check Again"),
                    secondaryAction = null,
                    footnote = tr(
                        "Ubuntu 24.04 完全离线内置在安装包中，可在所有构建上直接使用。",
                        "Ubuntu 24.04 is bundled offline inside the APK and works on every build.",
                    ),
                )
            }

            val isNetwork = termuxCause?.reason == TermuxProvisioner.FailureReason.NetworkMirror ||
                looksLikeNetworkError(combined)
            if (isNetwork) {
                return EngineFailure(
                    kind = EngineFailureKind.NetworkMirror,
                    system = GuestSystem.Termux,
                    title = tr("Termux 镜像下载失败", "Termux Download Failed"),
                    explanation = tr(
                        "从镜像源下载 Termux 基础包或软件源索引时连接中断。已完成的安装阶段会自动保留，请检查网络或代理设置后点击「重试当前步骤」继续。",
                        "Downloading the Termux archive or syncing package mirrors was interrupted. Completed stages are preserved — check your connection and tap Retry Step.",
                    ),
                    detail = detail ?: message.takeIf { it.isNotBlank() },
                    stageLabel = resolvedStage ?: tr("网络与镜像源", "Network & Mirrors"),
                    primaryActionLabel = tr("重试当前步骤", "Retry Step"),
                    secondaryAction = EngineFailure.SecondaryAction(
                        label = tr("重装 Termux 环境", "Reinstall Termux"),
                        destructive = true,
                        mode = EngineFailure.RecoveryAction.ResetSystem,
                    ),
                    footnote = tr(
                        "重装仅清理 Termux 系统文件与下载缓存，不会影响 Ubuntu 环境，也完整保留你的工作区、会话与登录凭证。",
                        "Reinstalling only resets Termux system files and cache. Ubuntu and your workspaces, sessions, and credentials remain intact.",
                    ),
                )
            }

            return EngineFailure(
                kind = EngineFailureKind.TermuxToolchain,
                system = GuestSystem.Termux,
                title = tr("Termux 环境准备失败", "Termux Setup Failed"),
                explanation = tr(
                    "Termux 原生工具链安装、路径重定位或自检未能完成。点击「重试当前步骤」会自动修复配置并续跑失败阶段；若反复失败，可选择「重装 Termux 环境」。",
                    "Installing, relocating, or verifying the Termux native toolchain failed. Tap Retry Step to repair configuration and resume, or choose Reinstall Termux for a clean setup.",
                ),
                detail = detail ?: message.takeIf { it.isNotBlank() },
                stageLabel = resolvedStage ?: tr("工具链与自检", "Toolchain & Check"),
                primaryActionLabel = tr("重试当前步骤", "Retry Step"),
                secondaryAction = EngineFailure.SecondaryAction(
                    label = tr("重装 Termux 环境", "Reinstall Termux"),
                    destructive = true,
                    mode = EngineFailure.RecoveryAction.ResetSystem,
                ),
                footnote = tr(
                    "重装仅清理 Termux 系统文件，不会影响 Ubuntu 环境，你的工作区、会话、设置和登录凭证均完整保留。",
                    "Reinstalling only clears Termux system files. Ubuntu and your workspaces, sessions, settings, and credentials stay intact.",
                ),
            )
        }

        // 3. Ubuntu 24.04 container runtime failure
        val ubuntuKind = (cause as? RuntimeProvisioner.ProvisioningException)?.failureKind
        val ubuntuStage = stageLabel ?: when (ubuntuKind) {
            RuntimeProvisioner.FailureKind.CorruptPayload -> tr("安装包载荷校验", "APK Payload Audit")
            RuntimeProvisioner.FailureKind.ExtractionFailed -> tr("镜像解压", "Archive Extraction")
            RuntimeProvisioner.FailureKind.TreeAuditFailed -> tr("目录完整性检查", "Tree Audit")
            RuntimeProvisioner.FailureKind.MountsActive -> tr("挂载点保护", "Active Mount Guard")
            RuntimeProvisioner.FailureKind.DurableRestoreFailed -> tr("用户数据归位", "Data Restore")
            else -> tr("Ubuntu 24.04 运行时", "Ubuntu 24.04 Runtime")
        }
        val canResetUbuntu = ubuntuKind != RuntimeProvisioner.FailureKind.CorruptPayload &&
            ubuntuKind != RuntimeProvisioner.FailureKind.MountsActive

        val ubuntuExplanation = when (ubuntuKind) {
            RuntimeProvisioner.FailureKind.CorruptPayload -> tr(
                "安装包内的 Ubuntu 24.04 离线载荷无法读取或损坏，重新解压可能无法解决。建议重新下载安装完整 APK 后再试。",
                "The bundled Ubuntu 24.04 payload inside this APK is unreadable or damaged. Re-downloading and installing the full APK is recommended.",
            )
            RuntimeProvisioner.FailureKind.MountsActive -> tr(
                "检测到 Ubuntu 根目录下仍有活跃的 Chroot 挂载点，为防止误删挂载目录已中止操作。请先关闭终端或重启 App 后再试。",
                "Active chroot mount points were detected under the Ubuntu rootfs. Operation was aborted to protect mounted storage. Close terminals or restart the app and try again.",
            )
            else -> tr(
                "Ubuntu 24.04 运行环境未能准备就绪。点击「修复并重试」会无损补齐缺失的系统与引擎文件，保留你已安装的 apt、pip、npm 包与全部数据；若仍失败，再使用「重置 Ubuntu」。",
                "The Ubuntu 24.04 runtime could not be prepared. Tap Repair & Retry to restore runtime files without deleting installed packages or data; use Reset Ubuntu only if repair still fails.",
            )
        }

        return EngineFailure(
            kind = EngineFailureKind.UbuntuRuntime,
            system = GuestSystem.Ubuntu,
            title = tr("Ubuntu 运行环境启动失败", "Ubuntu Runtime Failed"),
            explanation = ubuntuExplanation,
            detail = detail ?: message.takeIf { it.isNotBlank() },
            stageLabel = ubuntuStage,
            primaryActionLabel = if (canResetUbuntu) {
                tr("修复并重试", "Repair & Retry")
            } else {
                tr("重试启动", "Retry")
            },
            secondaryAction = if (canResetUbuntu) {
                EngineFailure.SecondaryAction(
                    label = tr("重置 Ubuntu", "Reset Ubuntu"),
                    destructive = true,
                    mode = EngineFailure.RecoveryAction.ResetSystem,
                )
            } else {
                null
            },
            footnote = tr(
                "重置仅重新部署 Ubuntu 24.04 系统文件，不影响 Termux 环境，你的工作区、会话、设置和登录凭证均完整保留。",
                "Resetting only reinstalls Ubuntu 24.04 system files. Termux and your workspaces, sessions, settings, and credentials remain intact.",
            ),
        )
    }

    /** Backwards-compatible two-arg overload delegating to [provisioning]. */
    fun provisioning(message: String, detail: String?): EngineFailure =
        provisioning(system = GuestSystem.Ubuntu, message = message, detail = detail)

    /** Workspace switch failure when both target and previous workspace failed to start. */
    fun workspaceSwitch(
        message: String,
        detail: String?,
        system: GuestSystem = GuestSystem.Ubuntu,
    ): EngineFailure = EngineFailure(
        kind = EngineFailureKind.WorkspaceSwitch,
        system = system,
        title = message.ifBlank { tr("切换工作区失败", "Workspace Switch Failed") },
        explanation = tr(
            "目标工作区未能启动，回退到原工作区时也未能成功。原有工作区配置未被修改，请点击重试或展开下方日志排查原因。",
            "Neither the target workspace nor the previous workspace could start. Your workspace setting was unchanged. Tap Retry or inspect the technical log below.",
        ),
        detail = detail,
        stageLabel = tr("工作区切换", "Workspace Switch"),
        primaryActionLabel = tr("重新启动引擎", "Restart Engine"),
        secondaryAction = null,
        footnote = tr(
            "运行环境本身未损坏，无需重置系统。",
            "The runtime environment itself is intact; no reset is needed.",
        ),
    )

    /**
     * Classify an engine process exit after the runtime environment was already prepared.
     */
    fun exit(
        exitCode: Int?,
        stderr: String?,
        detail: String?,
        system: GuestSystem = GuestSystem.Ubuntu,
    ): EngineFailure {
        val text = stderr.orEmpty()
        if (isConfigurationFailure(text)) {
            return EngineFailure(
                kind = EngineFailureKind.Configuration,
                system = system,
                title = tr("启动参数或扩展配置出错", "Startup Flag or Extension Error"),
                explanation = tr(
                    "引擎在读取启动参数、模型配置或加载扩展时退出。请展开下方日志定位出错项，修正后再重新启动引擎。",
                    "The engine exited while reading startup flags, model settings, or loading an extension. Check the details below, fix the configuration, and restart.",
                ),
                detail = detail,
                stageLabel = tr("引擎配置检查", "Engine Configuration"),
                primaryActionLabel = tr("重新启动引擎", "Restart Engine"),
                secondaryAction = null,
                footnote = tr(
                    "运行环境本身完好，会话与工作区数据未受影响。",
                    "The runtime environment is intact and your sessions and workspaces are safe.",
                ),
            )
        }
        if (isOutOfMemory(exitCode, text)) {
            return EngineFailure(
                kind = EngineFailureKind.OutOfMemory,
                system = system,
                title = tr("引擎内存耗尽", "Engine Out of Memory"),
                explanation = tr(
                    "Node.js JavaScript 堆内存已用尽（退出码 134 / V8 FATAL ERROR）。同时运行多个大型构建或开发服务器容易触发此问题，请减少并行任务后重新启动。",
                    "The Node.js JavaScript heap ran out of memory (exit 134 / V8 FATAL ERROR). Reduce concurrent heavy builds or dev servers and restart.",
                ),
                detail = detail,
                stageLabel = tr("内存限制", "Memory Limit"),
                primaryActionLabel = tr("重新启动引擎", "Restart Engine"),
                secondaryAction = null,
                footnote = tr(
                    "运行环境完好，已有对话记录与文件均已安全保留。",
                    "The runtime environment is intact; your sessions and files are preserved.",
                ),
            )
        }
        if (killedBySystem(exitCode)) {
            return EngineFailure(
                kind = EngineFailureKind.KilledBySystem,
                system = system,
                title = tr("引擎进程被系统终止", "Engine Terminated by System"),
                explanation = tr(
                    "进程被 Android 或系统后台策略强杀（退出码 ${exitCode ?: "无"}），常见原因是后台电池限制、Android 子进程数量限制或系统内存不足。建议前往「设置 → 引擎与运行环境 → 后台运行权限」开启无限制保护。",
                    "Android or OEM background management terminated the engine (exit ${exitCode ?: "none"}), usually due to battery restrictions, child-process limits, or memory pressure. Open Settings → Engine & Runtime → Background Permissions to allow unrestricted execution.",
                ),
                detail = detail,
                stageLabel = tr("系统进程回收", "System Process Kill"),
                primaryActionLabel = tr("重新启动引擎", "Restart Engine"),
                secondaryAction = null,
                footnote = tr(
                    "运行环境完好，原会话与已写入的文件都完整保留，重启后会接回原会话。",
                    "The runtime environment is intact; your session and files are preserved.",
                ),
            )
        }
        return EngineFailure(
            kind = EngineFailureKind.Crashed,
            system = system,
            title = tr("引擎异常退出", "Engine Exited Unexpectedly"),
            explanation = tr(
                "引擎在运行过程中意外退出。点击「重新启动引擎」即可恢复会话，已保存的文件和对话记录不会丢失。",
                "The engine exited unexpectedly while running. Tap Restart Engine to resume — your files and sessions are intact.",
            ),
            detail = detail,
            stageLabel = tr("运行时进程", "Runtime Process"),
            primaryActionLabel = tr("重新启动引擎", "Restart Engine"),
            secondaryAction = null,
            footnote = tr(
                "运行环境本身未损坏；若反复崩溃，可展开下方技术日志复制排查。",
                "The runtime environment is intact; expand the technical log below if this repeats.",
            ),
        )
    }

    fun isConfigurationFailure(stderr: String?): Boolean = EngineCrashRecovery.isConfigurationFailure(stderr)

    fun isOutOfMemory(exitCode: Int?, stderr: String?): Boolean {
        if (exitCode != 134 && !stderr.isNullOrBlank()) {
            if (stderr.contains("heap out of memory") || stderr.contains("FATAL ERROR")) return true
        }
        return exitCode == 134
    }

    fun killedBySystem(exitCode: Int?): Boolean =
        exitCode == null || exitCode == 137 || exitCode == 143

    private fun looksLikeStorageShortage(text: String): Boolean =
        text.contains("存储空间不足") ||
            text.contains("Not enough storage", ignoreCase = true) ||
            text.contains("ENOSPC", ignoreCase = true) ||
            text.contains("No space left", ignoreCase = true)

    private fun looksLikeUnsupportedTermux(text: String): Boolean =
        text.contains("sideload28", ignoreCase = true) ||
            text.contains("targetSdk", ignoreCase = true) ||
            text.contains("arm64-v8a", ignoreCase = true)

    private fun looksLikeNetworkError(text: String): Boolean =
        text.contains("镜像") ||
            text.contains("HTTP ", ignoreCase = true) ||
            text.contains("UnknownHostException", ignoreCase = true) ||
            text.contains("SocketTimeoutException", ignoreCase = true) ||
            text.contains("ConnectException", ignoreCase = true) ||
            text.contains("SSLException", ignoreCase = true) ||
            text.contains("Temporary failure resolving", ignoreCase = true) ||
            text.contains("Could not resolve", ignoreCase = true) ||
            text.contains("Failed to fetch", ignoreCase = true)

    private fun termuxStageLabel(stage: TermuxProvisioner.ProvisionStage): String = when (stage) {
        TermuxProvisioner.ProvisionStage.Preflight -> tr("运行条件检查", "Preflight Check")
        TermuxProvisioner.ProvisionStage.PrebuiltBundle -> tr("预构建运行包", "Prebuilt Bundle")
        TermuxProvisioner.ProvisionStage.Bootstrap -> tr("基础系统引导包", "Bootstrap Archive")
        TermuxProvisioner.ProvisionStage.Toolchain -> tr("原生工具链安装", "Native Toolchain")
        TermuxProvisioner.ProvisionStage.PiEngine -> tr("Pi 引擎部署", "Pi Engine Deploy")
        TermuxProvisioner.ProvisionStage.SdkHost -> tr("SDK Host 同步", "SDK Host Sync")
        TermuxProvisioner.ProvisionStage.Verify -> tr("环境自检", "Verification")
    }
}
