package app.pi.engine

import app.pi.concurrency.runSuspendCatching

import android.content.Context
import android.util.Log
import app.pi.bridge.DeviceBridgeController
import app.pi.runtime.BootAudit
import app.pi.runtime.GuestCommandLine
import app.pi.runtime.GuestTreeReaper
import app.pi.runtime.GuestWorkspacePath
import app.pi.runtime.PiPaths
import app.pi.runtime.ProrootLaunchHandle
import app.pi.runtime.RuntimeProvisioner
import app.pi.runtime.RuntimeSelection
import app.pi.runtime.RuntimeSelfCheck
import app.pi.runtime.RuntimeTreeAudit
import app.pi.runtime.WorkspaceStore
import app.pi.host.toOpenArgs
import app.pi.protocol.PiLaunchOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Brings up the guest Node.js SDK Host (`sdk-host/main.mjs`) inside the active
 * Linux runtime (PRoot / Proroot / TAWCROOT) and hands back a [PiEngineSession].
 *
 * The pipeline is: unpack the runtime (once) → install fast-path stamps →
 * spawn `node sdk-host/main.mjs` → negotiate `host.hello` & `session.open` over
 * typed JSONL frames (`docs/sdk-host/protocol.md`).
 *
 * Resource changes (extensions, skills, prompts, themes, packages) reload in-place
 * via `session.reload` without killing the process; [restart] is reserved for
 * process-level launch changes (runtime engine switch, workspace root switch,
 * `PI_OFFLINE`, `PI_CACHE_RETENTION`, `--no-*` flags, or crash recovery).
 */
class PiEngineHost(private val appContext: Context) {

    private val paths = PiPaths(
        filesDir = appContext.filesDir,
        nativeLibDir = File(appContext.applicationInfo.nativeLibraryDir),
    )

    private val provisioner = RuntimeProvisioner(paths, appContext.assets)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // The lock is process-wide (the companion's `PROCESS_LOCK`), not a field of this
    // instance: the resource it protects — one cwd, one session JSONL, one guest agent
    // dir — is process-wide, and a host is created per ViewModel.
    private val lifecycleLock: Mutex get() = PROCESS_LOCK

    /**
     * The engine currently attached, or null when nothing is running.
     *
     * This is the part that keeps a subscriber from holding a **dead** object
     * across a restart. The UI must collect this and rebuild its `PiEngineApi` from
     * the new value rather than keeping the session it got handed at first boot:
     *
     * ```kotlin
     * viewModelScope.launch {
     *     host.session.collect { live ->
     *         session = live            // null while restarting or after a failure
     *         api = live?.let { PiEngineApi(it) }
     *         _state.value = _state.value.copy(engineReady = live != null)
     *     }
     * }
     * ```
     *
     * A `null` value is a real state, not a gap: it is what the UI shows while a
     * restart is in progress, and it is also the honest outcome of a failed restart
     * (a dead `PiEngineSession` must never be left in place pretending to work).
     */
    private val _session = MutableStateFlow<PiEngineSession?>(null)
    val session: StateFlow<PiEngineSession?> = _session.asStateFlow()

    /** Non-suspending read of the same value, for decisions taken in one frame. */
    val live: PiEngineSession? get() = _session.value

    /**
     * The proroot launch behind the engine currently attached, when there is one.
     *
     * Kept so that stopping the engine can stop **its guest tree**: proroot rejects
     * `--kill-on-exit` and `PiEngineSession.close()`
     * destroys only the direct child, so without this every restart or exit would
     * orphan `bash` and a Node engine, each still holding the session file and the
     * agent directory. Null on proot, where the launcher takes its children with it.
     */
    @Volatile
    private var engineLaunch: ProrootLaunchHandle? = null

    /** Root PID & `/proc/<pid>/stat` startTime for native Termux engine process-tree reaping. */
    @Volatile
    private var termuxRootPid: Int? = null

    @Volatile
    private var termuxRootStartTime: Long? = null

    /** Live root PID of the active engine (Ubuntu launcher or Termux node), or null when stopped. */
    fun activeEnginePid(): Int? = engineLaunch?.launcherPid ?: termuxRootPid

    private fun extractProcessPid(process: Process): Int? = runCatching {
        var cls: Class<*>? = process.javaClass
        while (cls != null) {
            val field = runCatching { cls.getDeclaredField("pid") }.getOrNull()
            if (field != null) {
                field.isAccessible = true
                return@runCatching (field.get(process) as? Number)?.toInt()
            }
            cls = cls.superclass
        }
        null
    }.getOrNull()

    private fun readProcStartTime(pid: Int): Long? = runCatching {
        val stat = File("/proc/$pid/stat").readText()
        app.pi.runtime.GuestProcessTree.parseStatStartTime(stat)
    }.getOrNull()

    /**
     * Freeze the engine's guest tree **now**, while the launcher/node is still alive.
     * Covers BOTH Ubuntu (`ProrootLaunchHandle`) and Termux Native (`termuxRootPid`) so neither
     * system ever leaks orphan child processes into Android's 32-process phantom limit.
     */
    private fun captureEngineTree(
        launch: ProrootLaunchHandle?,
        directPid: Int? = termuxRootPid,
        directStartTime: Long? = termuxRootStartTime,
    ): GuestTreeReaper.Snapshot? {
        val pid = launch?.launcherPid ?: directPid ?: return null
        val startTime = if (launch?.launcherPid != null) launch.launcherStartTime else directStartTime
        return runSuspendCatching { GuestTreeReaper.capture(pid, startTime) }.getOrNull()
    }

    /**
     * Stop a captured engine tree, without blocking the caller.
     *
     * Asynchronous on purpose: `restart` is driven from a UI coroutine, and a reap that
     * waits for TERM then KILL would block the main thread for up to five seconds
     * (`GuestTreeReaper.reapInBackground`). Everything is best effort and logged — by
     * the time this runs the engine has already stopped, so the log line and the
     * diagnostic report are the only places the outcome can go.
     */
    private fun reapEngineTree(
        captured: GuestTreeReaper.Snapshot?,
        launch: ProrootLaunchHandle?,
        reason: String,
    ) {
        val handle = launch
        if (captured == null) {
            if (handle != null) {
                Log.w(TAG, "引擎停止（$reason）：没有可回收的 proroot guest 树（未捕获到 launcher）")
                handle.deleteConfig()
            }
            return
        }
        runSuspendCatching {
            GuestTreeReaper.reapInBackground(captured) { report ->
                when {
                    report.skippedReason != null ->
                        Log.i(TAG, "引擎停止（$reason）未回收 guest 树：${report.skippedReason}")

                    !report.clean ->
                        Log.w(TAG, "引擎停止（$reason）后仍有 guest 进程存活：${report.survivors.joinToString()}")

                    else -> Log.i(TAG, "引擎停止（$reason）：已回收 guest 进程树（pid ${captured.rootPid}）")
                }
                handle?.deleteConfig()
            }
        }.onFailure { handle?.deleteConfig() }
    }

    /**
     * True while pi is in the middle of a turn.
     *
     * pi's own state machine drives this: `agent_start` → `Busy`,
     * `agent_settled`/`agent_end` → `Ready` (`PiEngineSession.handle`, from pi's
     * `toJsonEvent` event names). `Starting` is deliberately not "running": nothing
     * has been asked of the engine yet, so interrupting it loses no work.
     */
    /** 本次引擎进程启动时挂进 guest 的外部目录（宿主路径）。不在其中的外部工作区要重启才可达。 */
    @Volatile
    var boundExternalHostPaths: Set<String> = emptySet()
        private set

    val turnRunning: Boolean
        get() = _session.value?.state?.value == PiEngineSession.EngineState.Busy

    /**
     * Why the device bridge failed to start on the last boot, if it did. Kept
     * rather than logged into the void: 设置 → 设备能力 shows it, so a bridge that
     * silently never came up is visible instead of merely absent.
     */
    var lastBridgeError: String? = null
        private set

    /**
     * Whether the `scandir(3)` fallback module reached the guest on the last boot, and why
     * not when it did not.
     *
     * `ProrootCommand` injects it through `NODE_OPTIONS` **only when the file exists**, so a
     * write that failed leaves proroot exactly as broken as before while looking like a boot
     * that simply did not help. That is the shape this field exists to make visible — the
     * same reason as [lastBridgeError] one screen up.
     */
    @Volatile
    var lastScandirFix: String? = null

    /**
     * 上一次把 sdk-host 装进 rootfs 的结果：`null` 成功，否则是一句话（装不上不致命 —— 现在
     * 引擎入口还是旧的；**切到 sdk-host 之后（migration.md 步骤 3）它就是致命的**，那时这句话要进
     * 启动失败卡片）。每次启动都装，理由与 [installScandirFix] 相同：目标在易失树里。
     */
    @Volatile
    var lastSdkHostInstall: String? = null
        private set

    /**
     * Why the durable boot audit ([BootAudit]) could not write, or null when it did (or
     * had nothing to write because this boot is not the first after an upgrade).
     *
     * Kept for the same reason as [lastBridgeError]: the audit exists to be evidence
     * after an update, and a write that failed silently is exactly the case where the
     * user would later say "no evidence was recorded" and mean it. It is also logged at
     * write time, so the failure is readable in `logcat` even if nothing reads this field.
     */
    @Volatile
    var lastBootAuditError: String? = null
        private set

    /**
     * The entry [boot]/[restart] last launched this host's engine on, or null before the
     * first launch. Written by the launch path, read by the diagnostic report — see
     * [EngineEntry] for why the reading exists at all.
     */
    @Volatile
    var lastEngineEntry: EngineEntry? = null
        private set

    /** The container runtime actually hosting the live engine process, or null when stopped. */
    @Volatile
    var activeEngine: app.pi.runtime.GuestEngine? = null
        private set

    @Volatile
    var activeSystem: app.pi.runtime.termux.GuestSystem = app.pi.runtime.termux.GuestSystem.Ubuntu
        private set

    /**
     * Which of pi's two SDK entries this process was launched on.
     *
     * Matches `tools/sdk-host/sdk.mjs`: `dist/bundle/index.js` first (packed SDK entry)
     * and `dist/index.js` fallback (package `exports["."]`).
     */
    enum class EngineEntry(val relativePath: String, val label: String) {
        /** Packed SDK entry loaded first by `sdk-host/sdk.mjs`. */
        Bundled("dist/bundle/index.js", "打包 SDK 入口 dist/bundle/index.js"),

        /** Unpacked package entry (`exports["."]`) used as fallback. */
        Unpacked("dist/index.js", "解包兜底入口 dist/index.js（慢）"),
    }

    sealed interface Boot {
        data class Ready(val session: PiEngineSession) : Boot
        data class NeedProvisioning(val progress: RuntimeProvisioner.Step) : Boot
        data class Failed(
            val message: String,
            val detail: String? = null,
            val system: app.pi.runtime.termux.GuestSystem = app.pi.runtime.termux.GuestSystem.Ubuntu,
            val cause: Throwable? = null,
        ) : Boot
    }

    /**
     * The outcome of [restart]. Four shapes, and the two failure shapes are distinct
     * on purpose — "we declined and nothing changed" and "we tried and it broke" need
     * different words and different recovery.
     */
    sealed interface Restart {

        /**
         * A fresh engine is running.
         *
         * @param replaced false when there was no engine to stop (a restart with
         *        nothing running is just a boot, and the caller should say so).
         */
        data class Ok(val session: PiEngineSession, val replaced: Boolean) : Restart

        /**
         * **Nothing was changed.** A turn is in flight and the caller did not pass
         * `allowInterrupt = true`. The old engine is still running and still usable.
         */
        data class RefusedTurnRunning(val detail: String) : Restart

        /**
         * The runtime itself needs provisioning, so this was not a restart.
         * Deliberately refused rather than performed, because it would turn a "reload my
         * extensions" tap into minutes of payload extraction — the payloads whose bytes
         * changed are extracted at engine boot, not by a restart call.
         *
         * It is **not** refused because of data loss: per-payload provisioning extracts
         * over the tree and deletes nothing the user installed. The one operation that
         * still deletes the guest environment is the explicit repair path
         * (`RuntimeProvisioner.ensureReady(rebuild = true)`), which no restart ever takes.
         */
        data class RefusedNeedsProvisioning(val detail: String) : Restart

        /** The old engine is stopped and the new one could not be started. */
        data class Failed(val message: String, val detail: String? = null) : Restart
    }

    /** Where the active guest system keeps pi's home (`PI_CODING_AGENT_DIR`). */
    val guestAgentDir: String
        get() = paths.guestAgentDir()

    /**
     * The pre-spawn options the current engine was started with, replayed by
     * [restart].
     *
     * pi's process configuration (`PI_OFFLINE`, `PI_CACHE_RETENTION`,
     * `--no-context-files`, the four `--no-*` suppressions, the extension
     * pass-through) is only readable when the process starts, so a
     * restart that dropped these would silently change the user's engine. The two
     * prompt values are deliberately not part of it any more: they are files pi
     * re-reads per session (`app.pi.ui.PromptFileSettingsStore`), not process
     * arguments.
     */
    private var launchOptions: PiLaunchOptions = PiLaunchOptions()

    /**
     * @param workspaceProvider returns the host path of the workspace directory
     *        that will become the guest's cwd. Called lazily so first launch can
     *        create one. The default reads [WorkspaceStore] — the process-wide
     *        "which workspace" authority — so a caller that does not care about the
     *        workspace cannot accidentally pin an old one; a caller that *is*
     *        moving the engine into a specific directory (a workspace switch) passes
     *        that directory explicitly, because then the engine must follow the
     *        target and not whatever the settings file currently says.
     * @param launch pi's pre-spawn configuration — see [PiLaunchOptions]. The
     *        default reproduces the previous hard-wired launch byte for byte.
     */
    suspend fun boot(
        revision: String? = null,
        workspaceProvider: () -> File = { WorkspaceStore.currentHost(appContext) },
        launch: PiLaunchOptions = PiLaunchOptions(),
        rebuild: Boolean = false,
        repair: Boolean = false,
        targetSystem: app.pi.runtime.termux.GuestSystem? = null,
        targetEngineOverride: app.pi.runtime.GuestEngine? = null,
        awaitHandshake: Boolean = false,
        onStep: (RuntimeProvisioner.Step) -> Unit = {},
    ): Boot = withContext(Dispatchers.IO) {
        lifecycleLock.withLock {
            val resolvedRevision = revision ?: RuntimeProvisioner.packagedRevision(appContext.assets)
            bootLocked(
                revision = resolvedRevision,
                workspaceProvider = workspaceProvider,
                onStep = onStep,
                launch = launch,
                rebuild = rebuild,
                repair = repair,
                targetSystem = targetSystem,
                targetEngineOverride = targetEngineOverride,
                awaitHandshake = awaitHandshake,
            )
        }
    }

    /**
     * [boot] without the lock, for callers that already hold it.
     *
     * `Mutex` is not reentrant, so `restart` — which holds the lock for the whole
     * stop-then-start sequence — cannot call the public [boot] without deadlocking.
     */
    private suspend fun bootLocked(
        revision: String,
        workspaceProvider: () -> File,
        onStep: (RuntimeProvisioner.Step) -> Unit,
        launch: PiLaunchOptions,
        rebuild: Boolean = false,
        repair: Boolean = false,
        targetSystem: app.pi.runtime.termux.GuestSystem? = null,
        targetEngineOverride: app.pi.runtime.GuestEngine? = null,
        awaitHandshake: Boolean = false,
    ): Boot =
        withContext(Dispatchers.IO) {
            // 0. If an engine is already running, stop and reap it intentionally BEFORE
            //    touching the volatile tree or spawning a replacement process.
            val existing = _session.value
            if (existing != null) {
                exitWatcherJob?.cancel()
                exitWatcherJob = null
                val previousLaunch = engineLaunch
                val previousTree = captureEngineTree(previousLaunch)
                runSuspendCatching { existing.closeAfterSettling() }
                if (rebuild || repair) {
                    if (previousTree != null) {
                        runSuspendCatching { GuestTreeReaper.reap(previousTree) }
                    }
                    previousLaunch?.deleteConfig()
                } else {
                    reapEngineTree(previousTree, previousLaunch, "重新启动前停止旧引擎")
                }
                engineLaunch = null
                activeEngine = null
                publish(null)
            }

            val activeLayout = if (targetSystem != null) paths.layoutFor(targetSystem) else paths.layout()
            when (activeLayout) {
                is app.pi.runtime.TermuxSystemLayout -> return@withContext bootTermuxLocked(
                    activeLayout = activeLayout,
                    revision = revision,
                    workspaceProvider = workspaceProvider,
                    onStep = onStep,
                    launch = launch,
                    rebuild = rebuild,
                    repair = repair,
                    awaitHandshake = awaitHandshake,
                )
                is app.pi.runtime.UbuntuSystemLayout -> Unit
            }

            // Use explicit layout-bound paths for EVERY Ubuntu launch parameter so uncommitted
            // Termux -> Ubuntu switches NEVER leak Termux's agentDir/sessionDir into Ubuntu!
            val targetGuestAgentDir = activeLayout.guestAgentDir
            val targetSessionDir = "$targetGuestAgentDir/sessions"
            val targetBridgeFile = activeLayout.guestBridgeFile

            // 1. Runtime payload (Ubuntu 24.04 container).
            val provisioned = provisioner.ensureReady(
                revision = revision,
                rebuild = rebuild,
                repair = repair,
                trailingSteps = 2,
                onStep = onStep,
            )
            val outcome = provisioned.getOrNull()
            val showTrailingSteps = outcome != null &&
                (outcome.reextracted.isNotEmpty() || outcome.rebuilt) &&
                outcome.totalSteps >= 2

            // 1b. Durable boot audit (async, never blocks cold start).
            scope.launch {
                val reason = runSuspendCatching {
                    BootAudit.recordIfUpgraded(
                        persistDir = paths.persist,
                        apk = apkStamp(),
                        revision = revision,
                        payloads = payloadDigestSummary(),
                        reextracted = outcome?.let { done ->
                            if (done.reextracted.isEmpty()) {
                                if (done.rebuilt) "rebuild" else "none"
                            } else {
                                done.reextracted.joinToString(",")
                            }
                        } ?: "provision-failed",
                        workspaceRoot = activeLayout.hostProjectsRoot,
                        agentDir = activeLayout.hostAgentDir,
                    )
                }.getOrElse { error -> "启动审计异常：${error::class.java.simpleName}: ${error.message}" }
                if (reason != null) {
                    lastBootAuditError = reason
                    Log.w(TAG, reason)
                }
            }

            provisioned.exceptionOrNull()?.let {
                return@withContext Boot.Failed(
                    message = "Ubuntu 运行时解包失败",
                    detail = it.message,
                    system = app.pi.runtime.termux.GuestSystem.Ubuntu,
                    cause = it,
                )
            }

            // 2. Verify container execution (fast stamped path; skipped when testing an explicit engine switch).
            if (targetEngineOverride == null) {
                if (showTrailingSteps && outcome != null) {
                    onStep(
                        RuntimeProvisioner.Step(
                            label = app.pi.i18n.tr("验证容器运行环境", "Verifying container runtime"),
                            index = outcome.totalSteps - 2,
                            total = outcome.totalSteps,
                            detail = app.pi.i18n.tr("检查 Linux 容器与 Node.js 执行能力", "Probing Linux container & Node.js execution"),
                            subProgress = 0.35f,
                            mode = outcome.mode,
                            phaseKey = "selfcheck",
                        ),
                    )
                }
                val selfCheck = RuntimeSelfCheck(paths)
                val check = selfCheck.run(storage = android.os.Environment.getExternalStorageDirectory())
                if (!check.ok) {
                    return@withContext Boot.Failed(
                        message = "运行时自检未通过",
                        detail = selfCheck.summarize(check) + "\n\n" +
                            RuntimeTreeAudit.describe(paths.rootfs),
                        system = app.pi.runtime.termux.GuestSystem.Ubuntu,
                    )
                }
            }

            // 3. Parallel pre-spawn IO (device bridge, scandir fix, sdk-host, external workspaces).
            if (showTrailingSteps && outcome != null) {
                onStep(
                    RuntimeProvisioner.Step(
                        label = app.pi.i18n.tr("启动 Pi 引擎与会话宿主", "Starting Pi engine & session host"),
                        index = outcome.totalSteps - 1,
                        total = outcome.totalSteps,
                        detail = app.pi.i18n.tr("拉起本地 Node 宿主并连接官方 Pi SDK", "Launching local Node host & official Pi SDK"),
                        subProgress = 0.55f,
                        mode = outcome.mode,
                        phaseKey = "launch",
                    ),
                )
            }
            val androidExtEnabled = app.pi.bridge.DeviceCapabilityStore.get(appContext).isExtensionEnabled()
            val preSpawnExternalEntries = coroutineScope {
                val bridgeJob = async(Dispatchers.IO) {
                    runSuspendCatching { DeviceBridgeController.syncLifecycle(appContext) }
                        .onFailure { lastBridgeError = it.message }
                }
                val scandirJob = async(Dispatchers.IO) { installScandirFix(revision) }
                val sdkHostJob = async(Dispatchers.IO) { installSdkHost(revision) }
                val workspacesJob = async(Dispatchers.IO) {
                    runSuspendCatching { WorkspaceStore.listForSystem(appContext, activeLayout.system) }
                        .getOrDefault(emptyList())
                }
                bridgeJob.await()
                lastScandirFix = scandirJob.await()
                lastSdkHostInstall = sdkHostJob.await()
                workspacesJob.await()
            }
            val sdkHostDir = File(paths.rootfs, SdkHostLaunch.GUEST_DIR.removePrefix("/"))
            val sdkHostEntryFile = when {
                File(sdkHostDir, SdkHostLaunch.BUNDLE_FILE).isFile -> SdkHostLaunch.GUEST_ENTRY
                File(sdkHostDir, "main.mjs").isFile -> "${SdkHostLaunch.GUEST_DIR}/main.mjs"
                else -> null
            }
            if (lastSdkHostInstall != null && sdkHostEntryFile == null) {
                return@withContext Boot.Failed(
                    message = "sdk-host 安装失败",
                    detail = lastSdkHostInstall,
                    system = app.pi.runtime.termux.GuestSystem.Ubuntu,
                )
            }

            // Background maintenance: sweep stale `proot-*` scratch dirs in PROOT_TMP_DIR.
            scope.launch { runSuspendCatching { paths.sweepStaleProotTmp() } }

            // 4. Spawn sdk-host inside Ubuntu container.
            val workspace = workspaceProvider()
            workspace.mkdirs()
            val guestWorkspace = activeLayout.hostToGuest(workspace)

            val engineRoot = "$ENGINE_GUEST_ROOT/node_modules/$PI_PACKAGE"
            val entryCandidates = listOf(
                EngineEntry.Bundled to "$engineRoot/${EngineEntry.Bundled.relativePath}",
                EngineEntry.Unpacked to "$engineRoot/${EngineEntry.Unpacked.relativePath}",
            )
            val chosen = entryCandidates.firstOrNull { (_, candidate) ->
                File(paths.rootfs, candidate.removePrefix("/")).isFile
            } ?: return@withContext Boot.Failed(
                message = "引擎未安装",
                detail = "找不到引擎入口，试过这两个：\n" +
                    entryCandidates.joinToString("\n") { "  · ${it.second}" } +
                    "\n打包运行时需要包含 pi 引擎（tools/fetch-runtime.mjs）",
                system = app.pi.runtime.termux.GuestSystem.Ubuntu,
            )
            lastEngineEntry = chosen.first
            launchOptions = launch

            val totalRamMb = NodeMemoryPolicy.readDeviceTotalRamMb(appContext)
            val guestArgv = SdkHostLaunch.argv(
                cwd = guestWorkspace,
                agentDir = targetGuestAgentDir,
                sessionDir = targetSessionDir,
                piDir = engineRoot,
                entry = sdkHostEntryFile ?: SdkHostLaunch.GUEST_ENTRY,
                androidExtensions = androidExtEnabled,
                nodeFlags = NodeMemoryPolicy.nodeV8Flags(totalRamMb),
            )

            val selection = RuntimeSelection.of(appContext, paths)
            val externalEntries = preSpawnExternalEntries
                .filter { it.external && it.available && it.host.isDirectory }
            val extraBinds = buildList {
                if (GuestWorkspacePath.needsBind(paths.rootfs, workspace, guestWorkspace)) {
                    add(workspace.absolutePath to guestWorkspace)
                }
                for (entry in externalEntries) {
                    if (!GuestWorkspacePath.needsBind(paths.rootfs, entry.host, entry.guestPath)) continue
                    val pair = entry.host.absolutePath to entry.guestPath
                    if (pair !in this) add(pair)
                }
                forEach { pair -> File(paths.rootfs, pair.second.removePrefix("/")).mkdirs() }
            }
            boundExternalHostPaths = extraBinds.map { it.first }.toSet()
            val extraEnv = NodeMemoryPolicy.runtimeEnv() + mapOf(
                "PI_CODING_AGENT_DIR" to targetGuestAgentDir,
                "PI_CODING_AGENT_SESSION_DIR" to targetSessionDir,
                "PI_SKIP_VERSION_CHECK" to "1",
                "PI_ANDROID_BRIDGE_FILE" to targetBridgeFile,
                "NODE_COMPILE_CACHE" to activeLayout.guestNodeCompileCache,
            ) + launch.environment()

            val storage = android.os.Environment.getExternalStorageDirectory()
            val firstPlan = selection.planDirect(
                guestArgv = guestArgv,
                cwd = guestWorkspace,
                storage = storage,
                extraBinds = extraBinds,
                extraEnv = extraEnv,
                engineOverride = targetEngineOverride,
            )
            // If user explicitly requested an engine (e.g. Chroot) whose prerequisites are missing,
            // fail explicitly rather than silently pretending the switch succeeded on Proot.
            if (targetEngineOverride != null && firstPlan.engine != targetEngineOverride) {
                val reason = firstPlan.notes.drop(1).joinToString("；")
                    .ifBlank { "${targetEngineOverride.name.lowercase()} 当前不可用" }
                return@withContext Boot.Failed(
                    message = "无法切换到 ${targetEngineOverride.name.lowercase()}",
                    detail = reason,
                    system = app.pi.runtime.termux.GuestSystem.Ubuntu,
                )
            }

            var engineHandle = firstPlan.armHandle(paths)
            val first = runSuspendCatching {
                PiEngineSession.spawn(
                    argv = firstPlan.argv,
                    env = firstPlan.environment,
                    cwd = GuestCommandLine.hostCwd(paths, firstPlan.engine),
                    scope = scope,
                )
            }
            var actualEngine = firstPlan.engine
            val spawned = first.recoverCatching { error ->
                // Explicit engine switch: surface the exact failure instead of silently switching to Proot.
                if (targetEngineOverride != null || !firstPlan.usingExperimental) throw error
                engineHandle = null
                val retry = selection.planDirect(
                    guestArgv = guestArgv,
                    cwd = guestWorkspace,
                    storage = storage,
                    extraBinds = extraBinds,
                    extraEnv = extraEnv,
                    allowProroot = false,
                )
                actualEngine = retry.engine
                PiEngineSession.spawn(
                    argv = retry.argv,
                    env = retry.environment,
                    cwd = GuestCommandLine.hostCwd(paths, retry.engine),
                    scope = scope,
                )
            }

            spawned.fold(
                onSuccess = { session ->
                    activeSystem = app.pi.runtime.termux.GuestSystem.Ubuntu
                    activeEngine = actualEngine
                    session.onRecordProblem = { message -> Log.w(TAG, message) }
                    val handleForSession = engineHandle
                    handleForSession?.resolveLauncherPid(process = session.rawProcess)
                    engineLaunch = handleForSession
                    termuxRootPid = null
                    termuxRootStartTime = null
                    val ubuntuRootPid = handleForSession?.launcherPid ?: extractProcessPid(session.rawProcess)
                    app.pi.service.BackgroundProtection.applyProcessImmunityAsync(appContext, enginePid = ubuntuRootPid)
                    session.startHost(launch.toOpenArgs(sessionDir = targetSessionDir))

                    if (awaitHandshake) {
                        val handshake = session.awaitHandshake()
                        if (handshake.isFailure) {
                            val err = handshake.exceptionOrNull()
                            val capturedStderr = session.stderrSnapshot()
                            val tree = captureEngineTree(handleForSession)
                            runSuspendCatching { session.close() }
                            reapEngineTree(tree, handleForSession, "握手失败回收进程树")
                            engineLaunch = null
                            activeEngine = null
                            publish(null)
                            val detailText = buildString {
                                append(err?.message ?: "宿主握手失败")
                                if (capturedStderr.isNotBlank() && !contains(capturedStderr.take(80))) {
                                    append("\n").append(capturedStderr.takeLast(800))
                                }
                            }
                            return@withContext Boot.Failed(
                                message = "Ubuntu 引擎启动失败（${actualEngine.name.lowercase()}）",
                                detail = detailText,
                                system = app.pi.runtime.termux.GuestSystem.Ubuntu,
                                cause = err,
                            )
                        }
                    }

                    exitWatcherJob?.cancel()
                    exitWatcherJob = scope.launch {
                        val end = session.state.first {
                            it == PiEngineSession.EngineState.Stopped ||
                                it == PiEngineSession.EngineState.Failed
                        }
                        if (end == PiEngineSession.EngineState.Failed && !session.wasIntentionalClose) {
                            app.pi.runtime.PiCrashStore.recordEngineExit(
                                paths = paths,
                                engineName = actualEngine.name,
                                exitCode = session.lastExitCode,
                                state = end.name,
                                stderrTail = session.stderrSnapshot(),
                            )
                        }
                        if (handleForSession?.launcherPid != null && engineLaunch === handleForSession) {
                            val tree = captureEngineTree(handleForSession)
                            reapEngineTree(tree, handleForSession, "引擎自行结束（$end）")
                            if (engineLaunch === handleForSession) engineLaunch = null
                        }
                    }
                    publish(session)
                    Boot.Ready(session)
                },
                onFailure = { error ->
                    publish(null)
                    Boot.Failed(
                        message = "无法启动 Ubuntu 引擎（${actualEngine.name.lowercase()}）",
                        detail = "${error::class.java.simpleName}: ${error.message}",
                        system = app.pi.runtime.termux.GuestSystem.Ubuntu,
                        cause = error,
                    )
                },
            )
        }

    suspend fun restart(
        reason: String,
        workspaceProvider: () -> File = { WorkspaceStore.currentHost(appContext) },
        allowInterrupt: Boolean = false,
        revision: String? = null,
        launch: PiLaunchOptions? = null,
        targetEngineOverride: app.pi.runtime.GuestEngine? = null,
        awaitHandshake: Boolean = false,
        onStep: (RuntimeProvisioner.Step) -> Unit = {},
    ): Restart = withContext(Dispatchers.IO) {
        lifecycleLock.withLock {
            val resolvedRevision = revision ?: RuntimeProvisioner.packagedRevision(appContext.assets)
            val current = _session.value

            if (current != null && current.state.value == PiEngineSession.EngineState.Busy && !allowInterrupt) {
                return@withLock Restart.RefusedTurnRunning(
                    "有回合正在运行（$reason）。重启会中断模型调用与正在执行的工具，" +
                        "所以本次没有重启，引擎仍在运行并可以继续使用。",
                )
            }

            if (!stampMatches(resolvedRevision)) {
                return@withLock Restart.RefusedNeedsProvisioning(
                    "运行时需要按载荷更新（stamp 与 $resolvedRevision 不一致），这不是一次重启：" +
                        "更新会重解变化的载荷，可能要几分钟。请先走首次启动的 boot() 流程。" +
                        "更新只覆盖内置载荷，不删除工作区、会话、设置或 guest 里你自己装的东西。",
                )
            }

            if (current != null) {
                exitWatcherJob?.cancel()
                exitWatcherJob = null
                val previousLaunch = engineLaunch
                val previousTmxPid = termuxRootPid
                val previousTmxStart = termuxRootStartTime
                val previousTree = captureEngineTree(previousLaunch, previousTmxPid, previousTmxStart)
                runSuspendCatching { current.closeAfterSettling() }
                reapEngineTree(previousTree, previousLaunch, "引擎重启（$reason）")
                engineLaunch = null
                termuxRootPid = null
                termuxRootStartTime = null
                _session.value = null
            }

            return@withLock when (
                val boot = bootLocked(
                    revision = resolvedRevision,
                    workspaceProvider = workspaceProvider,
                    onStep = onStep,
                    launch = launch ?: launchOptions,
                    targetEngineOverride = targetEngineOverride,
                    awaitHandshake = awaitHandshake,
                )
            ) {
                is Boot.Ready -> Restart.Ok(boot.session, replaced = current != null)
                is Boot.Failed -> Restart.Failed(
                    message = "重启失败：${boot.message}",
                    detail = boot.detail,
                )
                is Boot.NeedProvisioning -> Restart.Failed(
                    message = "重启失败：运行时尚未就绪",
                    detail = boot.progress.label,
                )
            }
        }
    }

    suspend fun shutdown(): Boolean = withContext(Dispatchers.IO) {
        lifecycleLock.withLock {
            val current = _session.value ?: return@withLock false
            exitWatcherJob?.cancel()
            exitWatcherJob = null
            val launch = engineLaunch
            val tmxPid = termuxRootPid
            val tmxStart = termuxRootStartTime
            val tree = captureEngineTree(launch, tmxPid, tmxStart)
            runSuspendCatching { current.closeAfterSettling() }
            reapEngineTree(tree, launch, "引擎停止")
            engineLaunch = null
            termuxRootPid = null
            termuxRootStartTime = null
            activeEngine = null
            _session.value = null
            true
        }
    }

    fun paths(): PiPaths = paths

    // ------------------------------------------------------------- internals

    /**
     * Copy `assets/guest/scandir-fix.mjs` to [PiPaths.scandirFix], every boot.
     *
     * ## Why every boot rather than once
     *
     * The destination is **inside the volatile tree**: the explicit repair path
     * (`ensureReady(rebuild = true)`) deletes the whole rootfs, and a payload re-extract
     * replaces it. Writing it on every boot costs one small file and removes the entire
     * class of "the module was there last time and is not now" — which would otherwise show
     * up as proroot being mysteriously broken again after a repair, with nothing to read.
     *
     * ## What it returns
     *
     * A sentence for [lastScandirFix], or `null` on success. It is **not** fatal: without the
     * module, proroot behaves exactly as it did before this existed, and proot never looks at
     * it. But the failure must be readable, because "the fix silently did not get installed"
     * and "the fix did not work" are the same screen to the user.
     */
    private fun installScandirFix(revision: String): String? {
        val target = paths.scandirFix()
        val stampFile = File(paths.runtime, ".scandir-fix.stamp")
        val expectedStamp = "${apkStamp()}\n$revision"
        if (target.isFile && stampFile.isFile && runSuspendCatching { stampFile.readText().trim() == expectedStamp }.getOrDefault(false)) {
            return null
        }
        return runSuspendCatching {
            val bytes = appContext.assets
                .open(SCANDIR_FIX_ASSET, android.content.res.AssetManager.ACCESS_BUFFER)
                .use { it.readBytes() }
            app.pi.runtime.AtomicFiles.writeBytesIfChanged(target, bytes, worldReadable = true)
            runSuspendCatching {
                app.pi.runtime.AtomicFiles.writeText(stampFile, expectedStamp + "\n")
            }
            null
        }.getOrElse { error ->
            "scandir 兜底模块未能写入 ${target.absolutePath}：" +
                "${error::class.java.simpleName}: ${error.message ?: "无消息"}"
        }
    }

    /** 把 `assets/guest/sdk-host/` 同步进 `<rootfs>/opt/pi/sdk-host/`；返回 `null` 或一句失败原因。 */
    private fun installSdkHost(revision: String): String? = runSuspendCatching {
        val target = File(paths.rootfs, SdkHostLaunch.GUEST_DIR.removePrefix("/"))
        val entry = File(target, SdkHostLaunch.BUNDLE_FILE)
        val stampFile = File(paths.runtime, ".sdk-host.stamp")
        val expectedStamp = "${apkStamp()}\n$revision"
        if (entry.isFile && stampFile.isFile && runSuspendCatching { stampFile.readText().trim() == expectedStamp }.getOrDefault(false)) {
            return@runSuspendCatching null
        }
        SdkHostInstaller(AndroidHostAssetSource(appContext.assets)).install(target)
        runSuspendCatching {
            app.pi.runtime.AtomicFiles.writeText(stampFile, expectedStamp + "\n")
        }
        null
    }.getOrElse { error ->
        "sdk-host 未能写入 ${SdkHostLaunch.GUEST_DIR}：${error::class.java.simpleName}: ${error.message ?: "无消息"}"
    }

    /**
     * Swap the attached session, closing the previous one.
     *
     * Closing here rather than at each call site is what makes "the UI never holds a
     * dead engine" a property of this class: there is exactly one field that can
     * hold an engine, and every transition goes through this method.
     */
    private fun publish(next: PiEngineSession?) {
        // Not `getAndSet`: every caller is already inside `lifecycleLock`, so a
        // read-then-write cannot interleave, and staying off the extension function
        // keeps this file's imports to the flow types it actually names.
        val previous = _session.value
        if (next == null) activeEngine = null
        _session.value = next
        if (previous != null && previous !== next) {
            runSuspendCatching { previous.close() }
        }
    }

    /**
     * Does the unpacked runtime already match [revision]?
     *
     * Mirrors `RuntimeProvisioner.isStampCurrent`, which is private. Both halves are
     * public — `PiPaths.stampFile()` and `RuntimeProvisioner.packagedRevision` — so
     * this reads the same two facts without duplicating the unpacking logic, and it is
     * also the fast path's own comparison: a matching stamp is what lets a boot read no
     * per-payload state at all. If the two ever disagree the consequence is a refused
     * restart, never a deletion.
     */
    private fun stampMatches(revision: String): Boolean =
        paths.layout().isStampCurrent(revision)

    private suspend fun bootTermuxLocked(
        activeLayout: app.pi.runtime.TermuxSystemLayout,
        revision: String,
        workspaceProvider: () -> File,
        onStep: (RuntimeProvisioner.Step) -> Unit,
        launch: PiLaunchOptions,
        rebuild: Boolean,
        repair: Boolean = false,
        awaitHandshake: Boolean = false,
    ): Boot = withContext(Dispatchers.IO) {
        val termuxPaths = activeLayout.termux
        val provisionError = runSuspendCatching {
            app.pi.runtime.termux.TermuxProvisioner(appContext, termuxPaths).ensureReady(
                revision = revision,
                apkStamp = apkStamp(),
                rebuild = rebuild,
                repair = repair,
                onStep = onStep,
            )
        }.exceptionOrNull()
        if (provisionError != null) {
            return@withContext Boot.Failed(
                message = "Termux 环境准备失败",
                detail = provisionError.message ?: provisionError::class.java.simpleName,
                system = app.pi.runtime.termux.GuestSystem.Termux,
                cause = provisionError,
            )
        }

        // Durable boot audit for Termux upgrades (async, never blocks cold start).
        scope.launch {
            runSuspendCatching {
                BootAudit.recordIfUpgraded(
                    persistDir = paths.persist,
                    apk = apkStamp(),
                    revision = revision,
                    payloads = "termux",
                    reextracted = if (rebuild) "rebuild" else "none",
                    workspaceRoot = activeLayout.hostProjectsRoot,
                    agentDir = activeLayout.hostAgentDir,
                )
            }
        }

        val androidExtEnabled = app.pi.bridge.DeviceCapabilityStore.get(appContext).isExtensionEnabled()
        val workspace = coroutineScope {
            val bridgeJob = async(Dispatchers.IO) {
                runSuspendCatching {
                    DeviceBridgeController.syncLifecycle(appContext)
                }.onFailure { lastBridgeError = it.message }
            }
            val wsJob = async(Dispatchers.IO) {
                workspaceProvider().also { it.mkdirs() }
            }
            bridgeJob.await()
            wsJob.await()
        }
        val guestWorkspace = activeLayout.hostToGuest(workspace)

        val engineDir = termuxPaths.piEngineDir
        val entry = when {
            File(engineDir, EngineEntry.Bundled.relativePath).isFile -> EngineEntry.Bundled
            File(engineDir, EngineEntry.Unpacked.relativePath).isFile -> EngineEntry.Unpacked
            else -> return@withContext Boot.Failed(
                message = "Termux Pi 引擎未就绪",
                detail = "在 ${engineDir.path} 下未找到 dist/bundle/index.js 或 dist/index.js",
                system = app.pi.runtime.termux.GuestSystem.Termux,
            )
        }
        lastEngineEntry = entry
        launchOptions = launch

        val totalRamMb = NodeMemoryPolicy.readDeviceTotalRamMb(appContext)
        val agentDir = termuxPaths.canonicalAgentDirPath()
        val sessionDir = "$agentDir/sessions"
        val guestArgv = SdkHostLaunch.argv(
            cwd = guestWorkspace,
            agentDir = agentDir,
            sessionDir = sessionDir,
            piDir = termuxPaths.canonicalPiDirPath(),
            entry = termuxPaths.canonicalSdkHostEntryPath(),
            androidExtensions = androidExtEnabled,
            node = termuxPaths.canonicalNodePath(),
            nodeFlags = NodeMemoryPolicy.nodeV8Flags(totalRamMb),
        )

        val extraEnv = NodeMemoryPolicy.runtimeEnv() + mapOf(
            "PI_CODING_AGENT_DIR" to agentDir,
            "PI_CODING_AGENT_SESSION_DIR" to sessionDir,
            "PI_ANDROID_BRIDGE_FILE" to termuxPaths.canonicalBridgeFilePath(),
            "NODE_COMPILE_CACHE" to "${termuxPaths.canonicalPrefixPath()}/tmp/pi-node-compile-cache",
            "PI_SKIP_VERSION_CHECK" to "1",
        ) + launch.environment()

        val env = app.pi.runtime.termux.TermuxEnvironment.environment(termuxPaths, extraEnv)
        val spawned = runSuspendCatching {
            PiEngineSession.spawn(
                argv = guestArgv,
                env = env,
                cwd = workspace,
                scope = scope,
            )
        }
        spawned.fold(
            onSuccess = { session ->
                activeSystem = activeLayout.system
                activeEngine = null
                session.onRecordProblem = { message -> Log.w(TAG, message) }
                engineLaunch = null
                val spawnedPid = extractProcessPid(session.rawProcess)
                val spawnedStartTime = spawnedPid?.let(::readProcStartTime)
                termuxRootPid = spawnedPid
                termuxRootStartTime = spawnedStartTime
                app.pi.service.BackgroundProtection.applyProcessImmunityAsync(appContext, enginePid = spawnedPid)
                session.startHost(launch.toOpenArgs(sessionDir = sessionDir))

                if (awaitHandshake) {
                    val handshake = session.awaitHandshake()
                    if (handshake.isFailure) {
                        val err = handshake.exceptionOrNull()
                        val capturedStderr = session.stderrSnapshot()
                        val tree = captureEngineTree(null, spawnedPid, spawnedStartTime)
                        runSuspendCatching { session.close() }
                        reapEngineTree(tree, null, "Termux 握手失败回收进程树")
                        if (termuxRootPid == spawnedPid) {
                            termuxRootPid = null
                            termuxRootStartTime = null
                        }
                        publish(null)
                        val detailText = buildString {
                            append(err?.message ?: "Termux 宿主握手失败")
                            if (capturedStderr.isNotBlank() && !contains(capturedStderr.take(80))) {
                                append("\n").append(capturedStderr.takeLast(800))
                            }
                        }
                        return@withContext Boot.Failed(
                            message = "Termux 引擎启动失败",
                            detail = detailText,
                            system = app.pi.runtime.termux.GuestSystem.Termux,
                            cause = err,
                        )
                    }
                }

                exitWatcherJob?.cancel()
                exitWatcherJob = scope.launch {
                    val end = session.state.first {
                        it == PiEngineSession.EngineState.Stopped ||
                            it == PiEngineSession.EngineState.Failed
                    }
                    if (end == PiEngineSession.EngineState.Failed && !session.wasIntentionalClose) {
                        app.pi.runtime.PiCrashStore.recordEngineExit(
                            paths = paths,
                            engineName = "Termux",
                            exitCode = session.lastExitCode,
                            state = end.name,
                            stderrTail = session.stderrSnapshot(),
                        )
                    }
                    if (spawnedPid != null && termuxRootPid == spawnedPid) {
                        val tree = captureEngineTree(null, spawnedPid, spawnedStartTime)
                        reapEngineTree(tree, null, "Termux 引擎自行结束（$end）")
                        if (termuxRootPid == spawnedPid) {
                            termuxRootPid = null
                            termuxRootStartTime = null
                        }
                    }
                }
                publish(session)
                Boot.Ready(session)
            },
            onFailure = { error ->
                publish(null)
                Boot.Failed(
                    message = "无法在 Termux 中启动 Pi 引擎",
                    detail = "${error::class.java.simpleName}: ${error.message}",
                    system = app.pi.runtime.termux.GuestSystem.Termux,
                    cause = error,
                )
            },
        )
    }

    /**
     * This APK's identity for the boot audit's upgrade trigger: last update time plus
     * versionCode.
     *
     * `lastUpdateTime` is the fact that actually changes on an install/update, and it is
     * read here rather than inside [BootAudit] because that object is Android-free by
     * design (a bare-JVM harness compiles it). A failure is a **readable sentence**, not
     * an empty string: `BootAudit.shouldRecord` treats an unreadable value as "record",
     * so a device that cannot answer still gets its line.
     */
    @Volatile
    private var exitWatcherJob: kotlinx.coroutines.Job? = null

    private fun apkStamp(): String = app.pi.runtime.AppApkFingerprint.of(appContext)

    /**
     * The per-payload digests currently recorded in `<files>/pi/runtime/.payloads`, as
     * one compact string for the audit line.
     *
     * Read from the state files rather than from a list in this class, so the line says
     * what is actually on disk — including "nothing yet", which is itself the migration
     * evidence. Deliberately not sorted into the payload's canonical order: a stable
     * alphabetical order is enough to compare two lines, and re-deriving the payload
     * list here would be a second spelling of it.
     */
    private fun payloadDigestSummary(): String {
        val files = paths.payloadStateDir().listFiles()?.filter { it.isFile && it.name.endsWith(".digest") }
            ?: return "无（还没有按载荷状态）"
        if (files.isEmpty()) return "无（还没有按载荷状态）"
        return files.sortedBy { it.name }.joinToString(",") { file ->
            val digest = runSuspendCatching { file.readText().trim() }.getOrNull() ?: "读不到"
            "${file.name.removeSuffix(".digest")}:$digest"
        }
    }

    /**
     * Map a host path under <files> to where it appears inside the guest.
     *
     * The workspace lives in app-private storage for speed (a cwd on `/sdcard`
     * goes through FUSE and makes an `npm install` several times slower), and is
     * bind-mounted into the guest at the path [GuestWorkspacePath] derives. The
     * rule itself is that object's — it used to be written out here as well, and
     * a second copy of it is how the session-file path and the terminal's cwd
     * drifted apart before.
     */
    private fun guestPathFor(host: File): String =
        paths.hostToGuest(host)

    companion object {
        /** Log tag for the proroot launch/reap bookkeeping; nothing else in here logs. */
        private const val TAG = "PiEngineHost"

        /** Where the packaged engine lands inside the rootfs. */
        const val ENGINE_GUEST_ROOT = "/opt/pi"

        /**
         * The `scandir(3)` fallback module, as an APK asset.
         *
         * `ProrootCommand.SCANDIR_FIX_GUEST_PATH` is its **guest** spelling; this is where it
         * comes from. Kept beside [ENGINE_GUEST_ROOT] because that is also where it lands —
         * inside the rootfs, never on a bind, so the repair does not depend on the thing it
         * repairs.
         */
        const val SCANDIR_FIX_ASSET = "guest/scandir-fix.mjs"

        /** The npm package name pi ships as. */
        const val PI_PACKAGE = "@earendil-works/pi-coding-agent"

        /**
         * Serialises boot/restart/shutdown **for the whole process**.
         *
         * Two concurrent restarts would leave two proot trees running on one cwd —
         * both writing the same session JSONL — which is precisely the state the
         * class exists to prevent. It used to be an instance field, and that was one
         * host too narrow: a host is created per `PiSessionViewModel`, so the window
         * where a finished Activity's engine is still being settled by
         * `onCleared`'s teardown while the next ViewModel boots a new one on the same
         * cwd was governed by **two different locks**. That is the one window in
         * which two engines can genuinely overlap, and it is exactly the case the
         * per-instance lock could not see.
         *
         * The lock is process-wide; the *host* is not, and nothing else about this
         * class changes: [publish], the "the UI never holds a dead engine" rule and
         * [restart]'s stop-then-start ordering all stay per-host.
         *
         * A restart that is in flight still closes the old engine *before* the new
         * one is spawned, so the two are never live at once; the residual window is a
         * teardown that begins after a new boot won the lock — see
         * `docs/lifecycle-and-timers.md` §4.
         */
        private val PROCESS_LOCK = Mutex()
    }
}
