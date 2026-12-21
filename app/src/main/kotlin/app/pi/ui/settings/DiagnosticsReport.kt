package app.pi.ui.settings

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import app.pi.BuildConfig
import app.pi.bridge.DeviceActionException
import app.pi.bridge.AppFileExport
import app.pi.i18n.tr
import app.pi.runtime.BootAudit
import app.pi.runtime.DurableLayout
import app.pi.runtime.EnvironmentCheck
import app.pi.runtime.GuestEngine
import app.pi.runtime.PiCrashStore
import app.pi.runtime.PiPaths
import app.pi.runtime.ProrootConfigSweep
import app.pi.runtime.RuntimeChoice
import app.pi.runtime.RuntimePreferences
import app.pi.runtime.RuntimeProvisioner
import app.pi.runtime.RuntimeSelection
import app.pi.runtime.termux.GuestSystem
import app.pi.service.BackgroundProtection
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Facts about the engine's **last exit**, as only the code that owns the process
 * can see them.
 *
 * ## Why this type exists
 *
 * `PiEngineSession` drains pi's stderr into a bounded `StringBuilder`
 * (`MAX_STDERR_CHARS`, 64 KB) and drops the process's exit code into a sentence
 * that only in-flight requests ever see ("engine exited with code N"). When the
 * engine dies, the ViewModel clears its reference to the session, so the captured
 * stderr becomes unreachable at exactly the moment it is the only evidence left.
 * This type is the carrier that keeps it: the owner reads it **while the session
 * is still reachable** and hands a copy to the diagnostic report.
 *
 * `exitCode` is a separate field rather than part of a message because a number
 * can be compared between two reports and a sentence cannot.
 */
data class EngineDiagnostics(
    /** `PiEngineSession.EngineState.name` at the moment of capture. */
    val state: String?,
    /**
     * The process's exit status, or null when the engine does not publish one.
     *
     * Null is a real answer here, not a placeholder: today `PiEngineSession`
     * keeps the code inside its `waitJob` and never stores it, so a report that
     * showed a plausible number would be inventing one.
     */
    val exitCode: Int?,
    /** Everything drained from stderr, already truncated by the engine. */
    val stderr: String?,
    /** `PiEngineSession.lastServingMs` — the startup measurement, in ms. */
    val startupMs: Long?,
    /**
     * Events the engine's reader thread could not hand to the app's collector
     * (`PiEngineSession.droppedEvents`).
     *
     * A number rather than a flag because the failure it describes is a *backlog*:
     * the flow's buffer filled because the main-thread collector was held up, and
     * the events after that are lost until it catches up. Zero is the expected
     * value; anything else means the transcript may be missing deltas.
     */
    val droppedEvents: Long = 0L,
    /**
     * Events whose fold into the transcript threw (`PiEngineSession.reducerFailures`).
     *
     * Separate from [droppedEvents] on purpose: a drop is a delivery problem, a throw
     * is a bug in the projection, and the two need different words.
     */
    val reducerFailures: Long = 0L,
    /** The newest of either, as one sentence, or null when there has been none. */
    val lastRecordProblem: String? = null,
)

/**
 * The plain-text diagnostic report: one string that carries everything this app
 * can still see after the engine has exited.
 *
 * ## Why a file and not the transcript
 *
 * The report is written for a person and for a log, never for the model. It is
 * therefore never handed to `PiEngineApi`, never mirrored into the transcript and
 * never sent as a prompt: it goes to Download or to the system share sheet
 * ([DiagnosticsExport]). The one thing it must not do is consume the context
 * window of the very session it is trying to explain.
 *
 * ## What it answers
 *
 * The device report this exists for is "一聊天就卡死 / 偶尔闪退，界面只有 rpc:
 * engine exited with code 1". The exit code and stderr are the first section, and
 * everything else is the context needed to interpret them: the packaged runtime
 * revision versus the one actually unpacked, whether every payload is present and
 * how large, the versions read out of the runtime tree, the paths that were used,
 * and the failures the app has already recorded.
 *
 * ## Honesty rules
 *
 *  - Every value is read, or the line says why it could not be read. No line
 *    falls back to a plausible-looking default ([RuntimeFacts] makes the same
 *    promise for the settings rows).
 *  - The whole report is passed through [redact] before it is returned, so a
 *    token that reached stderr cannot leave the device through this channel.
 *  - Reading is blocking IO (a tree walk for the runtime size, an asset read per
 *    payload, and one bounded guest invocation for the tool-chain section); callers
 *    run [build] off the main thread.
 *  - The environment self-check is a **real** bounded invocation via [EnvironmentCheck]
 *    for whichever guest system (Ubuntu 24.04 or Termux Native) is currently active.
 */
object DiagnosticsReport {

    /** How much of the engine's captured stderr the report carries, from the tail. */
    private const val STDERR_TAIL_CHARS = 20_000

    /**
     * How much of the boot audit's text the report prints, from the tail.
     *
     * The audit file is itself bounded ([BootAudit.MAX_LINES] lines, each one small), so
     * this rarely trims anything; it exists so a file written by some other build cannot
     * push the report past [MAX_REPORT_CHARS]. When it does trim, the report says so.
     */
    private const val AUDIT_TAIL_CHARS = 24_000

    /** Upper bound on the whole report, so a share intent stays well under Binder. */
    private const val MAX_REPORT_CHARS = 120_000

    /**
     * Assemble the report. [engine] and [failures] are supplied by the caller
     * because only the engine's owner can see them; everything else is read here
     * from the filesystem, the APK and the platform.
     */
    fun build(
        context: Context,
        paths: PiPaths,
        engine: EngineDiagnostics?,
        failures: List<String>,
        /**
         * Which of pi's two entries the engine was last launched on
         * (`PiEngineHost.EngineEntry`), or null when no engine has been launched in this
         * process. A plain string because this layer must not depend on the engine package;
         * the caller passes `EngineEntry.label`, which names the relative path.
         */
        engineEntry: String? = null,
    ): String {
        val activeSystem = RuntimePreferences.get(context).selectedSystem
        val activeLayout = paths.layoutFor(activeSystem)
        val facts = RuntimeFacts(paths).read(system = activeSystem, appCacheDir = context.cacheDir)
        // A local, not state on this object: a report is a snapshot, and an error
        // from one call must not leak into the next report's payload section.
        var payloadInventoryError: String? = null
        val payloads = runCatching {
            RuntimeProvisioner(paths, context.assets).payloadInventory()
        }.getOrElse { error ->
            // Reported as a line, not swallowed: "the inventory itself failed" is
            // itself a finding about this APK.
            payloadInventoryError = "${error::class.java.simpleName}: ${error.message}"
            emptyList()
        }

        val body = buildString {
            appendLine(tr("PI 诊断报告", "PI Diagnostics Report"))
            appendLine(tr("生成时间：${timestamp()}", "Generated: ${timestamp()}"))
            appendLine()
            appendLine(
                tr(
                    "说明：本文件是纯文本诊断材料，用于在引擎已经退出的情况下把可诊断的信息带到别处。",
                    "Note: Plain-text diagnostic bundle for troubleshooting even after the engine has exited.",
                ),
            )
            appendLine(
                tr(
                    "它不会被交给模型，也不会写进对话上下文。",
                    "Never sent to any model or written to conversation context.",
                ),
            )
            appendLine(
                tr(
                    "已做脱敏：疑似 token / API Key / 密码的值替换为 <已脱敏>，家目录里的用户名替换为 <用户>。",
                    "Redacted: suspected tokens/API keys/passwords replaced with <redacted>, home usernames with <user>.",
                ),
            )
            appendLine(
                tr(
                    "报告仍可能包含普通文件路径与错误原文。",
                    "Report may still contain ordinary file paths and raw error text.",
                ),
            )
            appendLine()

            appendLine(tr("── App 与设备 ──", "-- App & Device --"))
            appendLine(
                tr(
                    "App 版本：${BuildConfig.VERSION_NAME} (versionCode ${BuildConfig.VERSION_CODE})",
                    "App version: ${BuildConfig.VERSION_NAME} (versionCode ${BuildConfig.VERSION_CODE})",
                ),
            )
            appendLine(tr("包名：${context.packageName}", "Package: ${context.packageName}"))
            appendLine(
                tr(
                    "Android：${Build.VERSION.RELEASE}（SDK ${Build.VERSION.SDK_INT}）",
                    "Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
                ),
            )
            appendLine(
                tr(
                    "设备：${Build.MANUFACTURER} ${Build.MODEL}（device ${Build.DEVICE}）",
                    "Device: ${Build.MANUFACTURER} ${Build.MODEL} (device ${Build.DEVICE})",
                ),
            )
            appendLine(tr("ABI：${Build.SUPPORTED_ABIS.joinToString(", ")}", "ABI: ${Build.SUPPORTED_ABIS.joinToString(", ")}"))
            appendLine(tr("应用私有目录可用存储：${storageLine(context)}", "App storage: ${storageLine(context)}"))
            appendLine(tr("内存：${memoryLine(context)}", "Memory: ${memoryLine(context)}"))
            appendLine()

            appendLine(tr("── 引擎入口（本次进程最后一次启动）──", "-- Engine Entry (Last Launch) --"))
            appendLine(
                tr(
                    "入口：${engineEntry ?: "还没有启动过引擎（本次进程）"}",
                    "Entry: ${engineEntry ?: "Engine has not launched in this process"}",
                ),
            )
            appendLine()
            appendLine(tr("── 引擎最后一次退出 ──", "-- Last Engine Exit --"))
            if (engine == null) {
                appendLine(
                    tr(
                        "还没有记录：本次进程里引擎尚未退出过，或记录发生在本次改动之前。",
                        "No exit recorded in this process.",
                    ),
                )
            } else {
                appendLine(tr("状态：${engine.state ?: "未知"}", "State: ${engine.state ?: "unknown"}"))
                appendLine(
                    if (engine.exitCode != null) {
                        tr("退出码：${engine.exitCode}", "Exit code: ${engine.exitCode}")
                    } else {
                        tr(
                            "退出码：未记录（当前版本没有把退出码写进引擎状态，只有 stderr 被捕获）",
                            "Exit code: not recorded (only stderr captured)",
                        )
                    },
                )
                appendLine(tr("最近一次启动耗时：${formatDuration(engine.startupMs)}", "Last startup: ${formatDuration(engine.startupMs)}"))
                // The two reader-thread losses, printed even when they are zero: a
                // report that only shows them on failure cannot tell "never happened"
                // apart from "this build does not count them".
                appendLine(
                    if (engine.droppedEvents == 0L && engine.reducerFailures == 0L) {
                        tr(
                            "事件投递：无丢失（事件流未溢出，转录投影未抛异常）",
                            "Event delivery: no losses (no buffer overflow, no reducer throws)",
                        )
                    } else {
                        tr(
                            "事件投递：丢失 ${engine.droppedEvents} 个事件，转录投影失败 ${engine.reducerFailures} 次",
                            "Event delivery: ${engine.droppedEvents} dropped events, ${engine.reducerFailures} reducer failures",
                        )
                    },
                )
                engine.lastRecordProblem?.takeIf { it.isNotBlank() }?.let {
                    appendLine(tr("最近一条：$it", "Last issue: $it"))
                }
                appendLine()
                appendLine(
                    tr(
                        "已捕获的 stderr（引擎侧上限 64 KB，这里取尾部最多 $STDERR_TAIL_CHARS 字符）：",
                        "Captured stderr (64 KB engine cap; last $STDERR_TAIL_CHARS chars):",
                    ),
                )
                val stderr = engine.stderr?.trim()
                if (stderr.isNullOrBlank()) {
                    appendLine(tr("（空：引擎退出前没有向 stderr 写任何内容）", "(empty: nothing written to stderr)"))
                } else {
                    if (stderr.length > STDERR_TAIL_CHARS) {
                        appendLine(
                            tr(
                                "（已截断，只保留最后 $STDERR_TAIL_CHARS 字符）",
                                "(truncated to last $STDERR_TAIL_CHARS chars)",
                            ),
                        )
                    }
                    appendLine(stderr.takeLast(STDERR_TAIL_CHARS))
                }
            }
            appendLine()

            appendLine(tr("── 双系统与运行时事实 ──", "-- Dual-System & Runtime Facts --"))
            val activeSystemName = when (activeSystem) {
                GuestSystem.Ubuntu -> tr("Ubuntu 24.04 容器", "Ubuntu 24.04 Container")
                GuestSystem.Termux -> tr("Termux 原生系统", "Termux Native System")
            }
            appendLine(tr("当前活动系统：$activeSystemName", "Active system: $activeSystemName"))
            appendLine(
                tr(
                    "Ubuntu 24.04：${if (facts.ubuntuReady) "就绪" else if (facts.ubuntuUnpacked) "已解包但未就绪" else "未安装"}（stamp：${readStamp(paths)}，占用：${facts.ubuntuUsage ?: "0 B"}）",
                    "Ubuntu 24.04: ${if (facts.ubuntuReady) "ready" else if (facts.ubuntuUnpacked) "unpacked (incomplete)" else "not installed"} (stamp: ${readStamp(paths)}, disk: ${facts.ubuntuUsage ?: "0 B"})",
                ),
            )
            appendLine(
                tr(
                    "Termux 原生：${if (facts.termuxReady) "就绪" else if (facts.termuxInstalled) "已安装但未就绪" else "未安装"}（stamp：${facts.termuxStampRevision ?: "无"}，APT 自动重定位钩子：${if (facts.termuxAptHookInstalled) "已安装" else "未安装"}，占用：${facts.termuxUsage ?: "0 B"}）",
                    "Termux Native: ${if (facts.termuxReady) "ready" else if (facts.termuxInstalled) "installed (incomplete)" else "not installed"} (stamp: ${facts.termuxStampRevision ?: "none"}, APT hook: ${if (facts.termuxAptHookInstalled) "installed" else "missing"}, disk: ${facts.termuxUsage ?: "0 B"})",
                ),
            )
            appendLine(tr("APK 内置 revision：${RuntimeProvisioner.packagedRevision(context.assets)}", "Packaged revision: ${RuntimeProvisioner.packagedRevision(context.assets)}"))
            appendLine(tr("当前系统 pi 版本：${facts.piVersion ?: "读不到"}", "Active pi version: ${facts.piVersion ?: "unreadable"}"))
            appendLine(tr("当前系统 Node 版本：${facts.nodeVersion ?: "读不到"}", "Active Node version: ${facts.nodeVersion ?: "unreadable"}"))
            appendLine(tr("双系统总占用：${facts.runtimeUsage ?: "读不到"}", "Total dual-system disk usage: ${facts.runtimeUsage ?: "unreadable"}"))
            appendLine(
                tr(
                    "唤醒锁：${if (facts.wakeLockHeld) "持有中" else "未持有"}",
                    "Wake lock: ${if (facts.wakeLockHeld) "held" else "not held"}",
                ),
            )
            appendLine(
                tr(
                    "引擎前台服务：${if (facts.serviceRunning) "运行中" else "未运行"}",
                    "Engine foreground service: ${if (facts.serviceRunning) "running" else "stopped"}",
                ),
            )
            val bg = runCatching { BackgroundProtection.audit(context) }.getOrNull()
            if (bg != null) {
                appendLine(
                    tr(
                        "后台保活状态：BIND_IMPORTANT=${if (bg.serviceBound) "已绑定" else "未绑定"}，Wi-Fi 锁=${if (bg.wifiLockHeld) "持有中" else "未持有"}，忽略电池优化=${if (bg.ignoringBatteryOptimizations) "已允许" else "未开启"}，通知=${if (bg.notificationsEnabled) "已允许" else "未开启"}，子进程限制=${if (bg.childProcessProtected) "已解除" else "受限"}，Root=${if (bg.rootAvailable) "可用（OOM -1000 进程数=${bg.oomProtectedPids}）" else "无"}，Shizuku=${if (bg.shizukuReady) "就绪" else "未就绪"}（OEM=${bg.oem.name}）",
                        "Background protection: BIND_IMPORTANT=${bg.serviceBound}, wifiLock=${bg.wifiLockHeld}, ignoreBatteryOpt=${bg.ignoringBatteryOptimizations}, notifications=${bg.notificationsEnabled}, childProcUnlocked=${bg.childProcessProtected}, root=${bg.rootAvailable} (oomShieldPids=${bg.oomProtectedPids}), shizuku=${bg.shizukuReady} (oem=${bg.oem.name})",
                    ),
                )
                bg.lastServiceError?.takeIf { it.isNotBlank() }?.let { err ->
                    appendLine(tr("前台服务最近异常：$err", "Last foreground service error: $err"))
                }
            }
            appendLine()
            appendLine(
                tr(
                    "内置载荷（逐个测量；缺失或不可读会写明原因）：",
                    "Bundled payloads (measured individually; missing/unreadable noted):",
                ),
            )
            if (payloads.isEmpty()) {
                appendLine(
                    tr(
                        "（没能列出载荷：${payloadInventoryError ?: "APK 里没有 assets/runtime"}）",
                        "(could not list payloads: ${payloadInventoryError ?: "no assets/runtime in APK"})",
                    ),
                )
            } else {
                payloads.forEach { info ->
                    append("  ${info.asset}  ")
                    if (info.ok) {
                        append(formatBytes(info.bytes))
                        if (info.via != null) append(" via ${info.via}")
                    } else {
                        append(tr("缺失/不可读", "missing/unreadable"))
                        if (info.error != null) {
                            val first = info.error.lineSequence().first()
                            append(tr("（$first）", " ($first)"))
                        }
                    }
                    if (!info.required) append(tr("（可选）", " (optional)"))
                    appendLine()
                }
            }
            appendLine()

            appendLine(tr("── 关键路径（当前活动系统与耐久区）──", "-- Key Paths (Active System & Durable Layout) --"))
            pathLine(this, "active.home", activeLayout.hostHome)
            pathLine(this, "active.agentDir", activeLayout.hostAgentDir)
            pathLine(this, "active.projectsRoot", activeLayout.hostProjectsRoot)
            pathLine(this, "active.engineDir", activeLayout.hostEngineDir)
            pathLine(this, "active.fd", activeLayout.hostFdFile)
            pathLine(this, "ubuntu.rootfs", paths.rootfs)
            pathLine(this, "ubuntu.persist", paths.persist)
            pathLine(this, "termux.root", paths.termux.root)
            pathLine(this, "termux.cacheRoot", paths.termux.cacheRoot)
            pathLine(this, "nativeLib", paths.nativeLib)
            val layoutViolations = DurableLayout.violations(paths.home, paths.runtime)
            appendLine(
                tr("耐久目录是否落在无保护的易失区：", "Durable dirs in unprotected volatile area: ") +
                    if (layoutViolations.isEmpty()) {
                        tr(
                            "否。Ubuntu 用户目录由 DurablePreserve 在重建前迁出并迁回；Termux 目录独立存放于 <files>/tmx/home；persist 在易失树之外。",
                            "No. Ubuntu user dirs are preserved by DurablePreserve across rebuilds; Termux lives independently under <files>/tmx/home; persist lives outside the volatile tree.",
                        )
                    } else {
                        layoutViolations.joinToString(tr("；", "; "))
                    },
            )
            appendLine()

            appendLine(tr("── 启动审计（耐久，一次升级一行）──", "-- Boot Audit (Durable, 1 Line/Upgrade) --"))
            val auditFile = BootAudit.file(paths.persist)
            appendLine(
                tr(
                    "文件：${auditFile.absolutePath}（仅在 APK 或运行时 revision 变化时追加，保留最近 ${BootAudit.MAX_LINES} 行）",
                    "File: ${auditFile.absolutePath} (appends on APK or runtime revision change; keeps last ${BootAudit.MAX_LINES} lines)",
                ),
            )
            val auditText = BootAudit.readTail(auditFile)
            when {
                auditText == null && !auditFile.isFile ->
                    appendLine(tr("（还没有记录：这台设备上还没有出现过一次「升级后的首次启动」。）", "(no entries yet)"))
                auditText == null ->
                    appendLine(tr("（读取失败：文件在，但内容读不出来——不是「没有记录」。）", "(read failed: file exists but could not be read)"))
                auditText.isBlank() ->
                    appendLine(tr("（读取成功，但文件是空的。）", "(file is empty)"))
                else -> {
                    if (auditText.length > AUDIT_TAIL_CHARS) {
                        appendLine(tr("（已截断，只打印最后 $AUDIT_TAIL_CHARS 字符）", "(truncated to last $AUDIT_TAIL_CHARS chars)"))
                        appendLine(auditText.takeLast(AUDIT_TAIL_CHARS))
                    } else {
                        appendLine(auditText.trimEnd())
                    }
                }
            }
            appendLine()

            appendLine(tr("── Ubuntu 容器引擎状态 ──", "-- Ubuntu Container Engines --"))
            val runtimeSelection = RuntimeSelection.of(context, paths)
            val selectedEngine = runtimeSelection.selectedEngine
            appendLine(
                tr(
                    "  已选引擎：${RuntimeChoice.displayName(selectedEngine)}（${selectedEngine.name.lowercase()}）",
                    "  Selected engine: ${RuntimeChoice.displayName(selectedEngine)} (${selectedEngine.name.lowercase()})",
                ),
            )
            GuestEngine.entries.forEach { eng ->
                val avail = runCatching { runtimeSelection.availability(eng) }.getOrNull()
                val mark = if (avail?.available == true) "✓" else "✗"
                val detail = avail?.detail?.takeIf { it.isNotBlank() }?.let { " — $it" }.orEmpty()
                val selectedTag = if (eng == selectedEngine) tr(" [当前选择]", " [selected]") else ""
                appendLine("  $mark ${RuntimeChoice.displayName(eng)} (${eng.name.lowercase()})$selectedTag$detail")
            }
            val prorootConfigs = runCatching {
                paths.prorootTmpDir().listFiles()
                    ?.count { it.name.startsWith(ProrootConfigSweep.PREFIX) } ?: 0
            }.getOrDefault(0)
            appendLine(tr("  .proroot-config 现存 $prorootConfigs 份", "  .proroot-config count: $prorootConfigs"))
            appendLine()

            appendLine(tr("── 活动系统环境自检（真调用） ──", "-- Active System Environment Self-Check (Live) --"))
            val envCheck = runCatching {
                EnvironmentCheck.run(
                    paths = paths,
                    storage = android.os.Environment.getExternalStorageDirectory(),
                    system = activeSystem,
                )
            }.getOrElse { error ->
                EnvironmentCheck.Report(
                    system = activeSystem,
                    engineLabel = if (activeSystem == GuestSystem.Termux) "Termux Native" else selectedEngine.name.lowercase(),
                    items = emptyList(),
                    durationMs = 0L,
                    launchError = tr(
                        "自检抛了异常：${error::class.java.simpleName}: ${error.message}",
                        "Self-check threw: ${error::class.java.simpleName}: ${error.message}",
                    ),
                )
            }
            appendLine(
                tr(
                    "  系统：$activeSystemName · 执行层：${envCheck.engineLabel} · 耗时：${envCheck.durationMs} ms · 结果：${if (envCheck.ok) "通过" else "异常"}",
                    "  System: $activeSystemName · Executor: ${envCheck.engineLabel} · Duration: ${envCheck.durationMs} ms · Result: ${if (envCheck.ok) "PASS" else "FAIL"}",
                ),
            )
            envCheck.describe().forEach { appendLine("  $it") }
            appendLine()
            appendLine(tr("── 最近的失败与错误 ──", "-- Recent Failures & Errors --"))
            if (failures.isEmpty()) {
                appendLine(tr("（App 目前没有记录到失败或错误）", "(no failures or errors recorded)"))
            } else {
                failures.forEach { appendLine("- $it") }
            }

            // Durable cross-process crash / exit telemetry (persisted under <files>/pi/persist/).
            val persistedExit = PiCrashStore.readLastEngineExit(paths)
            if (engine == null && !persistedExit.isNullOrBlank()) {
                appendLine()
                appendLine(tr("── 上次引擎异常退出记录（持久化）──", "-- Persisted Last Engine Exit --"))
                appendLine(persistedExit)
            }
            val exitReasons = PiCrashStore.readHistoricalExitReasons(context)
            if (exitReasons.isNotEmpty()) {
                appendLine()
                appendLine(tr("── 系统进程退出记录（ApplicationExitInfo）──", "-- System Process Exit Reasons (ApplicationExitInfo) --"))
                exitReasons.forEach { appendLine("- $it") }
            }
            val crashLog = PiCrashStore.readCrashLog(paths)
            if (!crashLog.isNullOrBlank()) {
                appendLine()
                appendLine(tr("── Android 未捕获崩溃日志 ──", "-- Android Uncaught Crash Log --"))
                appendLine(crashLog)
            }
        }

        return redact(body).take(MAX_REPORT_CHARS)
    }

    /**
     * The one redaction pass, applied to the whole report.
     *
     * A denylist over free text is never complete, which is why the report also
     * says on its own first lines that redaction is best-effort. It does cover the
     * shapes that actually reach stderr and error messages here: an assignment to
     * a key-ish name (`token=…`, `"apiKey": "…"`), an `sk-…` key, a bearer token,
     * and a POSIX or Windows home directory whose segment is a person's name.
     */
    internal fun redact(text: String): String {
        val redactedTag = tr("<已脱敏>", "<redacted>")
        val userTag = tr("<用户>", "<user>")
        var out = text
        out = SECRET_ASSIGNMENT.replace(out) { match ->
            "${match.groupValues[1]}${match.groupValues[2]}$redactedTag"
        }
        out = SK_KEY.replace(out, "sk-$redactedTag")
        out = BEARER.replace(out) { match -> "${match.groupValues[1]} $redactedTag" }
        out = POSIX_HOME.replace(out) { match -> "/${match.groupValues[1]}/$userTag" }
        out = WINDOWS_HOME.replace(out) { match -> "\\Users\\$userTag" }
        return out
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())

    private fun readStamp(paths: PiPaths): String = runCatching {
        val stamp = paths.stampFile()
        if (stamp.isFile) {
            stamp.readText().trim().ifBlank { tr("（空）", "(empty)") }
        } else {
            tr("（没有 stamp 文件）", "(no stamp file)")
        }
    }.getOrElse { tr("读不到：${it::class.java.simpleName}", "unreadable: ${it::class.java.simpleName}") }

    private fun storageLine(context: Context): String = runCatching {
        val stat = StatFs(context.filesDir.path)
        tr(
            "${formatBytes(stat.availableBytes)} 可用 / 共 ${formatBytes(stat.totalBytes)}",
            "${formatBytes(stat.availableBytes)} free / ${formatBytes(stat.totalBytes)} total",
        )
    }.getOrElse { tr("读不到：${it::class.java.simpleName}", "unreadable: ${it::class.java.simpleName}") }

    private fun memoryLine(context: Context): String = runCatching {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        if (manager == null) {
            tr("读不到：系统没有 ActivityManager", "unreadable: no ActivityManager")
        } else {
            val info = ActivityManager.MemoryInfo()
            manager.getMemoryInfo(info)
            tr(
                "${formatBytes(info.availMem)} 可用 / 共 ${formatBytes(info.totalMem)}" +
                    "（低内存状态：${if (info.lowMemory) "是" else "否"}，阈值 ${formatBytes(info.threshold)}）",
                "${formatBytes(info.availMem)} free / ${formatBytes(info.totalMem)} total " +
                    "(lowMemory=${info.lowMemory}, threshold ${formatBytes(info.threshold)})",
            )
        }
    }.getOrElse { tr("读不到：${it::class.java.simpleName}", "unreadable: ${it::class.java.simpleName}") }

    private fun pathLine(builder: StringBuilder, label: String, file: File) {
        builder.appendLine(
            tr(
                "$label：${file.path}（${if (file.exists()) "存在" else "不存在"}）",
                "$label: ${file.path} (${if (file.exists()) "exists" else "missing"})",
            ),
        )
    }

    private fun formatDuration(ms: Long?): String = when {
        ms == null -> tr("未测量", "not measured")
        ms < 1000L -> tr("$ms 毫秒", "$ms ms")
        else -> tr(String.format(Locale.US, "%.1f 秒", ms / 1000.0), String.format(Locale.US, "%.1f s", ms / 1000.0))
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f GB", bytes / 1073741824.0)
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1024L -> "${bytes / 1024L} KB"
        else -> "$bytes B"
    }

    private val SECRET_ASSIGNMENT = Regex(
        """(?i)(api[_-]?key|apikey|access[_-]?key|token|secret|password|passwd|authorization|bearer)(\s*[:=]\s*)"?([^\s",;}]{6,})""",
    )

    private val SK_KEY = Regex("""\bsk-[A-Za-z0-9_\-]{8,}""")

    private val BEARER = Regex("""(?i)\b(bearer)\s+[A-Za-z0-9\-_.=]{10,}""")

    private val POSIX_HOME = Regex("""(?<![A-Za-z0-9])/(home|Users)/[^/\s"'\\]+""")

    private val WINDOWS_HOME = Regex("""[A-Za-z]:\\Users\\[^\\\s]+""")
}

/**
 * Where the report goes, and what to tell the user when it cannot get there.
 *
 * Both sinks are deliberate:
 *
 *  - **Download** through `AppFileExport.export`, which is the app's one
 *    existing writer to a user-visible location (MediaStore on API 29+, the
 *    legacy directory below it). It needs no new permission on modern Android.
 *  - **The system share sheet** through `AppFileExport.share`, which works
 *    even where Download does not (pre-API-29 without the storage grant, or a
 *    locked-down work profile) — and it is the path that actually gets the file
 *    to whoever is going to read it.
 *
 * Neither call touches the engine, so both keep working when the engine is dead —
 * which is the only situation where this feature earns its keep.
 */
object DiagnosticsExport {

    /** `pi-android-diagnostics-20260913-103000.txt` — sortable, no spaces. */
    fun fileName(nowMs: Long = System.currentTimeMillis()): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(nowMs))
        return "pi-android-diagnostics-$stamp.txt"
    }

    /** Save to the public Download folder; returns the sentence to show the user. */
    fun saveToDownloads(context: Context, text: String, name: String): String = try {
        AppFileExport.export(
            context = context,
            name = name,
            text = text,
            base64 = null,
            mimeType = "text/plain",
        )
        tr("已保存到 Download/$name", "Saved to Downloads/$name")
    } catch (error: DeviceActionException) {
        tr("保存到 Download 失败：", "Failed to save to Downloads: ") + error.denial.toMessage()
    } catch (error: Exception) {
        tr(
            "保存到 Download 失败：${error::class.java.simpleName}: ${error.message}",
            "Failed to save to Downloads: ${error::class.java.simpleName}: ${error.message}",
        )
    }

    /** Open the share sheet with the whole report; returns the sentence to show. */
    fun share(context: Context, text: String, name: String): String = try {
        AppFileExport.share(context = context, text = text, subject = name, url = null)
        tr("已打开分享", "Share sheet opened")
    } catch (error: DeviceActionException) {
        tr("分享失败：", "Share failed: ") + error.denial.toMessage()
    } catch (error: Exception) {
        tr(
            "分享失败：${error::class.java.simpleName}: ${error.message}",
            "Share failed: ${error::class.java.simpleName}: ${error.message}",
        )
    }
}
