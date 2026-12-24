package app.pi.ui

import app.pi.concurrency.runSuspendCatching

import android.app.Application
import android.content.res.Configuration
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.pi.host.ExtUiState
import app.pi.engine.EngineCrashRecovery
import app.pi.engine.EngineFailureClassify
import app.pi.engine.RetryMode
import app.pi.engine.EngineExitCause
import app.pi.host.HostEngineApi
import app.pi.engine.PiEngineHost
import app.pi.engine.PiEngineSession
import app.pi.host.HostCommandException
import app.pi.i18n.tr
import app.pi.packages.EngineRestartCoordinator
import app.pi.packages.asOutcome
import app.pi.protocol.Notice
import app.pi.protocol.PiEvent
import app.pi.protocol.PiImage
import app.pi.protocol.PiLaunchOptions
import app.pi.protocol.PiResponses
import app.pi.protocol.parseSessionEntry
import app.pi.protocol.QueueMode
import app.pi.protocol.SessionEntry
import app.pi.protocol.StreamingBehavior
import app.pi.protocol.TOOL_UPDATE_THROTTLE_MS
import app.pi.protocol.ToolCall
import app.pi.protocol.ToolStatus
import app.pi.protocol.TranscriptItem
import app.pi.protocol.UserMessage
import app.pi.protocol.AssistantText
import app.pi.protocol.ThinkingBlock
import app.pi.ui.chat.EntryText
import app.pi.ui.chat.MessageEntryResolver
import app.pi.ui.chat.MessageRole
import app.pi.protocol.extensionErrorHeadline
import app.pi.runtime.RuntimePreferences
import app.pi.runtime.WorkspaceStore
import app.pi.session.SessionLibrary
import app.pi.session.SessionListQuery
import app.pi.session.SessionSort
import app.pi.session.SessionSummary
import app.pi.session.ResumeTarget
import app.pi.session.SessionFileReader
import app.pi.session.countIdLookupCandidates
import app.pi.session.resumeTargetFor
import app.pi.service.PiEngineController
import app.pi.service.PiEngineLifecyclePolicy
import app.pi.service.PiEngineService
import app.pi.settings.readBoolean
import app.pi.settings.readString
import app.pi.ui.chat.BASH_OUTPUT_MAX_CHARS
import app.pi.ui.chat.BranchSummaryChoice
import app.pi.ui.chat.ChatAction
import app.pi.ui.chat.PiCommandSource
import app.pi.ui.chat.PiFileMentions
import app.pi.ui.chat.MentionLookup
import app.pi.ui.chat.PiMentionSource
import app.pi.ui.chat.PiSlashCommand
import app.pi.ui.chat.appendTailBounded
import app.pi.ui.chat.builtinRows
import app.pi.ui.chat.piCommandPalette
import app.pi.ui.extension.ComposerFill
import app.pi.ui.extension.EntryRenderer
import app.pi.ui.extension.MarkdownTransform
import app.pi.ui.extension.ExtensionAnswer
import app.pi.ui.extension.ExtensionDialog
import app.pi.ui.extension.ExtensionDialogQueue
import app.pi.ui.extension.ExtensionNotice
import app.pi.ui.extension.MessageRenderer
import app.pi.ui.extension.ToolRenderer
import app.pi.ui.extension.chromeText
import app.pi.ui.extension.effectiveExtensionColumns
import app.pi.ui.extension.trimNoticeQueue
import app.pi.ui.settings.EngineDiagnostics
import app.pi.ui.settings.PiSettingsCatalog
import app.pi.ui.settings.PiSettingsStore
import app.pi.ui.settings.boolIn
import app.pi.ui.theme.PiResolvedTheme
import app.pi.ui.theme.PiThemeEntry
import app.pi.ui.theme.PiThemeLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import app.pi.di.PiAppContainer
import app.pi.domain.CwdMissingAction
import app.pi.domain.CwdMissingPrompt
import app.pi.domain.IncomingShare
import app.pi.ui.PiSessionViewModel.ArgCompletions
import app.pi.ui.PiSessionViewModel.EngineMeta
import app.pi.ui.PiSessionViewModel.ExtensionCompletions
import app.pi.ui.PiSessionViewModel.MentionList
import app.pi.ui.PiSessionViewModel.SessionListState
import app.pi.ui.PiSessionViewModel.NoEngine
import app.pi.ui.PiSessionViewModel.UiState

/**
 * Cleanly detach all collectors and live handles before intentional teardown / switching
 * so the retired session can never race with or pollute the incoming engine's UI state.
 */
internal fun PiSessionViewModel.detachCurrentEngine() {
    extUiJob?.cancel(); extUiJob = null
    hostStateJob?.cancel(); hostStateJob = null
    renderInvalidateJob?.cancel(); renderInvalidateJob = null
    hostRequestJob?.cancel(); hostRequestJob = null
    engineStateJob?.cancel(); engineStateJob = null
    enginePublicationJob?.cancel(); enginePublicationJob = null
    engineEventsJob?.cancel(); engineEventsJob = null
    historyLoadJob?.cancel(); historyLoadJob = null
    cancelAllDialogs()
    clearExtensionChrome()
    treeRefreshInFlight = false
    treeRefreshQueued = false
    api = null
    session = null
}

/**
 * Complete state reset when switching between Ubuntu 24.04 and Termux Native.
 * Clears every system-scoped cache, session list flag, model list, metadata, and render cache
 * so nothing from the previous system ever leaks into the new system.
 */
internal suspend fun PiSessionViewModel.resetStateForSystemChange(application: Application) {
    app.pi.runtime.WorkspaceStore.invalidateCache()
    rebuildWorkspaceScopedCaches()
    sessionLibraryRepo.reset()
    app.pi.ui.terminal.PiTerminalManager.resetFontCache()
    PiSessionViewModel.SessionHints.file = null
    _cwdMissing.value = null
    historyLoadJob?.cancel()
    historyLoadJob = null
    _trustPrompt.value = null
    toolRenderCache.reset()
    messageRenderCache.reset()
    entryRenderCache.reset()
    markdownTransformCache.reset()
    _renderRev.value += 1
    PiMemoryTrimmer.onSessionReplaced()
    _state.update { s ->
        s.copy(
            models = emptyList(),
            meta = EngineMeta(),
            stats = null,
            tree = null,
            treeError = null,
            entries = emptyList(),
            forkMessages = emptyList(),
            exported = null,
            windowTitle = null,
            commands = emptyList(),
            commandsLoaded = false,
            overriddenNativeTools = emptySet(),
            extensionShortcuts = emptyList(),
            mentions = null,
            argCompletions = null,
            extCompletions = null,
            transcript = emptyList(),
            history = null,
            revision = 0,
            streaming = false,
            busy = null,
            bash = null,
            lastUsage = null,
            turnUsage = null,
            lastError = null,
            runtimeDiagnostics = emptyList(),
            bugReportRunning = false,
        )
    }
    runSuspendCatching { app.pi.bridge.DeviceBridgeController.refreshTokenSnapshot(application) }
    val nextWorkspace = withContext(Dispatchers.IO) {
        val ws = app.pi.runtime.WorkspaceStore.refresh(application).name
        app.pi.bridge.DeviceWorkspace.refresh(application)
        ws
    }
    publishWorkspaceState(nextWorkspace, note = null, bumped = true)
    // 立刻从目标系统的本地磁盘缓存预热会话列表（~2ms），消除切系统后打开左上角短暂空白。
    primeSessionList()
}

internal fun PiSessionViewModel.ensureDualSystemState(): app.pi.runtime.DualSystemSwitchState {
    val existing = dualSystemState
    if (existing != null) return existing
    val prefs = app.pi.runtime.RuntimePreferences.get(getApplication())
    return app.pi.runtime.DualSystemSwitchState(
        committedSystem = prefs.selectedSystem,
        pendingSystem = null,
        hasCommittedInitialChoice = prefs.hasChosenSystem,
    ).also { dualSystemState = it }
}

internal fun PiSessionViewModel.computeFallbackOption(
    failedSystem: app.pi.runtime.termux.GuestSystem,
): app.pi.runtime.DualSystemSwitchState.FallbackOption? {
    val application = getApplication<Application>()
    val p = host.paths()
    val ubuntuReady = p.layoutFor(app.pi.runtime.termux.GuestSystem.Ubuntu).isRuntimeReady()
    val termuxReady = p.layoutFor(app.pi.runtime.termux.GuestSystem.Termux).isRuntimeReady()
    val termuxSupported = app.pi.runtime.termux.TermuxCapability.check(
        application.applicationInfo.targetSdkVersion,
        android.os.Build.SUPPORTED_ABIS,
    ).supported
    return ensureDualSystemState().fallbackCandidate(
        failedSystem = failedSystem,
        ubuntuReady = ubuntuReady,
        termuxReady = termuxReady,
        termuxSupported = termuxSupported,
    )
}

internal fun PiSessionViewModel.chooseInitialSystemImpl(system: app.pi.runtime.termux.GuestSystem) {
    dualSystemState = ensureDualSystemState().beginSwitch(system)
    provisioningRepairAttempted = false
    _state.update { it.copy(boot = Boot.Idle) }
    boot(targetSystemOverride = system, awaitHandshake = true)
}

/**
 * Atomic dual-system switch:
 * 1. Marks intentional transition and detaches the old engine BEFORE shutting it down
 *    (zero false crash-recovery / zero "auto-restarting attempt N" banner spam).
 * 2. Boots the target system with `awaitHandshake = true` using explicit `activeLayout` paths
 *    so `RuntimePreferences.selectedSystem` is committed ONLY after `host.ready` + `session.open` succeed.
 * 3. On failure, keeps the previously working system untouched on disk with one-tap return.
 */
internal fun PiSessionViewModel.selectGuestSystemImpl(system: app.pi.runtime.termux.GuestSystem) {
    val cur = ensureDualSystemState()
    if (cur.committedSystem == system && cur.pendingSystem == null && session != null) return
    if (bootInFlight || _runtimeSwitch.value.inFlight) return
    dualSystemState = cur.beginSwitch(system)
    provisioningRepairAttempted = false
    val targetLabel = when (system) {
        app.pi.runtime.termux.GuestSystem.Ubuntu -> "Ubuntu 24.04"
        app.pi.runtime.termux.GuestSystem.Termux -> tr("Termux 原生", "Termux Native")
    }
    viewModelScope.launch {
        _runtimeSwitch.value = RuntimeSwitchState(
            inFlight = true,
            label = tr("正在切换到 $targetLabel…", "Switching to $targetLabel…"),
            targetSystem = system,
        )
        _state.update { s ->
            s.copy(
                boot = Boot.Working(
                    app.pi.runtime.RuntimeProvisioner.Step(
                        label = tr("正在切换到 $targetLabel", "Switching to $targetLabel"),
                        index = 0,
                        total = 2,
                        detail = tr("正在安全停止当前引擎并准备目标环境…", "Stopping current engine and preparing target environment…"),
                        subProgress = 0.25f,
                        phaseKey = "switch",
                    ),
                ),
            )
        }
        engineTransition = true
        try {
            detachCurrentEngine()
            app.pi.ui.terminal.PiTerminalManager.closeAll()
            withContext(Dispatchers.IO) { host.shutdown() }
        } finally {
            engineTransition = false
        }
        // Start boot immediately without dropping to Boot.Idle (prevents flash)
        boot(targetSystemOverride = system, awaitHandshake = true, allowFromWorking = true)
    }
}

/** One-tap escape hatch from a failed boot/switch back to a working or alternative system. */
internal fun PiSessionViewModel.fallbackToSystemImpl(system: app.pi.runtime.termux.GuestSystem) {
    dualSystemState = ensureDualSystemState().fallbackTo(system)
    provisioningRepairAttempted = false
    _state.update { it.copy(boot = Boot.Idle) }
    boot(targetSystemOverride = system, awaitHandshake = true)
}

internal fun PiSessionViewModel.uninstallTermuxImpl() {
    val application = getApplication<Application>()
    val prefs = app.pi.runtime.RuntimePreferences.get(application)
    val wasOnTermux = prefs.selectedSystem == app.pi.runtime.termux.GuestSystem.Termux ||
        ensureDualSystemState().targetSystem == app.pi.runtime.termux.GuestSystem.Termux
    viewModelScope.launch {
        if (wasOnTermux) {
            engineTransition = true
            try {
                detachCurrentEngine()
                app.pi.ui.terminal.PiTerminalManager.closeAll()
                withContext(Dispatchers.IO) { host.shutdown() }
            } finally {
                engineTransition = false
            }
            prefs.setSelectedSystem(app.pi.runtime.termux.GuestSystem.Ubuntu)
            dualSystemState = app.pi.runtime.DualSystemSwitchState(
                committedSystem = app.pi.runtime.termux.GuestSystem.Ubuntu,
                pendingSystem = null,
                hasCommittedInitialChoice = true,
            )
        }
        withContext(Dispatchers.IO) {
            app.pi.runtime.termux.TermuxBootstrapInstaller.uninstall(host.paths().termux)
        }
        if (wasOnTermux) {
            resetStateForSystemChange(application)
            _state.update { it.copy(boot = Boot.Idle) }
            boot(targetSystemOverride = app.pi.runtime.termux.GuestSystem.Ubuntu, awaitHandshake = true)
        }
    }
}

internal fun PiSessionViewModel.uninstallUbuntuImpl() {
    if (bootInFlight || _runtimeSwitch.value.inFlight) return
    val application = getApplication<Application>()
    val paths = host.paths()
    if (!app.pi.runtime.termux.TermuxProvisioner.isReady(paths.termux)) {
        notifyUser(
            tr(
                "需先部署并就绪 Termux 原生系统，才能卸载 Ubuntu 容器。",
                "Install and verify Termux Native first before uninstalling the Ubuntu container.",
            ),
            warning = true,
        )
        return
    }
    val prefs = app.pi.runtime.RuntimePreferences.get(application)
    val wasOnUbuntu = prefs.selectedSystem == app.pi.runtime.termux.GuestSystem.Ubuntu ||
        ensureDualSystemState().targetSystem == app.pi.runtime.termux.GuestSystem.Ubuntu
    viewModelScope.launch {
        _runtimeSwitch.value = RuntimeSwitchState(
            inFlight = true,
            label = if (wasOnUbuntu) {
                tr("正在卸载 Ubuntu 并切换到 Termux…", "Uninstalling Ubuntu and switching to Termux…")
            } else {
                tr("正在卸载 Ubuntu 24.04 容器…", "Uninstalling Ubuntu 24.04 container…")
            },
            targetSystem = if (wasOnUbuntu) app.pi.runtime.termux.GuestSystem.Termux else null,
        )
        var handedOffToBoot = false
        try {
            if (wasOnUbuntu) {
                engineTransition = true
                try {
                    detachCurrentEngine()
                    app.pi.ui.terminal.PiTerminalManager.closeAll()
                    withContext(Dispatchers.IO) { host.shutdown() }
                } finally {
                    engineTransition = false
                }
                prefs.setSelectedSystem(app.pi.runtime.termux.GuestSystem.Termux)
                dualSystemState = app.pi.runtime.DualSystemSwitchState(
                    committedSystem = app.pi.runtime.termux.GuestSystem.Termux,
                    pendingSystem = null,
                    hasCommittedInitialChoice = true,
                )
            }
            val error = withContext(Dispatchers.IO) {
                runCatching {
                    app.pi.runtime.RuntimeProvisioner(paths, application.assets).uninstallUbuntu()
                    null
                }.getOrElse { err ->
                    if (err is kotlinx.coroutines.CancellationException) throw err
                    err.message ?: err::class.java.simpleName
                }
            }
            if (error != null) {
                notifyUser(error, warning = true)
            } else {
                notifyUser(
                    tr(
                        "已卸载 Ubuntu 24.04 系统环境（会话与项目已保留，随时可离线重新部署）。",
                        "Uninstalled Ubuntu 24.04 runtime (sessions & projects preserved; can be re-unpacked offline anytime).",
                    ),
                )
            }
            if (wasOnUbuntu) {
                resetStateForSystemChange(application)
                _state.update { it.copy(boot = Boot.Idle) }
                handedOffToBoot = true
                boot(targetSystemOverride = app.pi.runtime.termux.GuestSystem.Termux, awaitHandshake = true)
            }
        } finally {
            if (!handedOffToBoot) {
                _runtimeSwitch.value = RuntimeSwitchState()
            }
        }
    }
}

/**
 * Start the foreground service that keeps a running turn alive.
 *
 * Android 12+ requires the service to post its notification within a few
 * seconds of being started, which [PiEngineService] does in `onStartCommand`.
 * On Android 13+ the notification itself needs `POST_NOTIFICATIONS`; without
 * the grant the service still runs and the turn still survives, it is simply
 * less visible — which is why this does not block boot on asking.
 */
internal fun PiSessionViewModel.startEngineService() {
    PiEngineService.ensureRunning(getApplication<Application>())
}

/**
 * Called when the activity enters foreground (`onStart`): always re-asserts
 * foreground keep-alive whenever the engine is alive, booting, or active.
 */
internal fun PiSessionViewModel.ensureKeepAliveRunningImpl() {
    val current = _state.value
    val alive = session != null ||
        engineTransition ||
        current.boot is Boot.Working ||
        turnRunning() ||
        app.pi.ui.terminal.PiTerminalManager.runningCount > 0
    if (alive) {
        startEngineService()
        reportWakeLockNeed()
    }
}

/**
 * Called from `MainActivity.onStart()` whenever the user brings Pi back to the foreground:
 *  1. Re-asserts foreground service, BIND_IMPORTANT binding, WakeLock, and WifiLock.
 *  2. If Android/OEM killed the engine while backgrounded, immediately reconnects pinned to
 *     the EXACT same session (never creating a blank new session and never wiping the screen).
 */
internal fun PiSessionViewModel.onAppForegroundedImpl() {
    ensureKeepAliveRunningImpl()
    val pending = pendingCrashRecovery ?: return
    if (session != null || engineTransition || bootInFlight) {
        pendingCrashRecovery = null
        return
    }
    pendingCrashRecovery = null
    autoEngineRestarts += 1
    val codeLabel = pending.exitCode?.let { "（退出码 $it）" } ?: ""
    val codeLabelEn = pending.exitCode?.let { " (exit $it)" } ?: ""
    val msg = if (pending.wasTurnRunning) {
        tr(
            "后台运行期间引擎被系统终止$codeLabel，正在接回原会话；请检查「引擎与运行环境 → 后台运行权限」。",
            "Engine was terminated in the background$codeLabelEn; reconnecting to your session. Check Engine & Runtime → Background Permissions.",
        )
    } else {
        tr(
            "后台期间引擎已被系统回收$codeLabel，正在接回原会话…",
            "Engine was reclaimed while backgrounded$codeLabelEn; reconnecting to your session…",
        )
    }
    pushNotice(msg, Notice.Tone.Warning)
    boot(
        targetSystemOverride = pending.system,
        pinnedResume = pending.resumeTarget,
        preserveTranscript = true,
    )
}

/**
 * Synchronize the always-on foreground keep-alive service with engine liveness.
 * Foreground protection stays unconditionally active whenever the engine is alive,
 * booting, running a turn, or hosting active terminal tabs, and only stops once stopped.
 */
internal fun PiSessionViewModel.syncEngineService(engineAttached: Boolean, bootInProgress: Boolean) {
    val terminalsActive = app.pi.ui.terminal.PiTerminalManager.runningCount > 0
    if (PiEngineLifecyclePolicy.shouldServiceRun(true, engineAttached, bootInProgress, turnRunning(), terminalSessionsActive = terminalsActive)) {
        startEngineService()
        return
    }
    PiEngineService.stopServiceOnly()
}

internal fun PiSessionViewModel.deriveAgentStatus(current: UiState, booting: Boolean): PiEngineService.AgentStatus {
    if (booting) return PiEngineService.AgentStatus(PiEngineService.AgentPhase.Booting)
    // Scan backwards from the tail so finding an active tool is O(1) in practice.
    val rows = current.transcript
    for (i in rows.lastIndex downTo 0) {
        val row = rows[i]
        if (row is ToolCall && row.status == ToolStatus.Pending) {
            return PiEngineService.AgentStatus(
                phase = PiEngineService.AgentPhase.RunningTool,
                detail = row.toolName,
            )
        }
        if (row is UserMessage) break
    }
    current.busy?.takeIf { it.isNotBlank() }?.let { label ->
        return PiEngineService.AgentStatus(PiEngineService.AgentPhase.Busy, label)
    }
    if (current.streaming) {
        for (i in rows.lastIndex downTo 0) {
            when (val row = rows[i]) {
                is AssistantText -> {
                    if (row.streaming || row.text.isNotEmpty()) {
                        return PiEngineService.AgentStatus(PiEngineService.AgentPhase.Replying)
                    }
                }
                is ThinkingBlock -> {
                    if (row.streaming) {
                        return PiEngineService.AgentStatus(PiEngineService.AgentPhase.Thinking)
                    }
                }
                is UserMessage -> break
                else -> Unit
            }
        }
        return PiEngineService.AgentStatus(PiEngineService.AgentPhase.Replying)
    }
    if (current.engine == PiEngineSession.EngineState.Busy) {
        return PiEngineService.AgentStatus(PiEngineService.AgentPhase.Thinking)
    }
    return PiEngineService.AgentStatus(PiEngineService.AgentPhase.Idle)
}

/**
 * Tell the foreground service whether anything needs the CPU awake and what
 * high-level phase to show in the minimalist live notification. Strictly
 * change-gated by [reportedWork] & [reportedAgentStatus] so streamed tokens
 * never trigger notification churn.
 */
internal fun PiSessionViewModel.reportWakeLockNeed() {
    val current = _state.value
    val booting = engineTransition ||
        current.boot is Boot.Working ||
        current.engine == PiEngineSession.EngineState.Starting
    val terminalsActive = app.pi.ui.terminal.PiTerminalManager.runningCount > 0
    val active = PiEngineLifecyclePolicy.shouldHoldWakeLock(
        booting = booting,
        turnRunning = current.engine == PiEngineSession.EngineState.Busy ||
            current.streaming ||
            current.busy != null,
        terminalSessionsActive = terminalsActive,
        engineAttached = session != null,
    )
    val status = deriveAgentStatus(current, booting)
    if (reportedWork == active && reportedAgentStatus == status) return
    reportedWork = active
    reportedAgentStatus = status
    PiEngineService.reportAgentState(active, status)
}

/**
 * 这一次启动要传给 pi 的进程参数。
 *
 * @param continueSessionId 这一次启动**必须落在哪条对话**上（pi 的 session id）。只有
 *   `restartEngine`（工作区没有变的重启）会传它 —— 那是唯一一处「App 知道用户此刻在哪条
 *   对话上、而且这条对话在同一个 cwd 里」的时刻。冷启动（`boot`）与切工作区
 *   （`switchWorkspace`）都传 null：前者的进程里没有这个知识，后者换了 cwd、旧 id 不是
 *   `findById` 的答案（它的 cwd 过滤会用同一个 id 再建一个文件）。两条路都退到
 *   [PiLaunchOptions.continueMostRecent]（`-c`，受 `app.sessions.resumeLast` 管辖）。
 * @param resumeSessionPath 这一次启动要打开的**文件**（pi 的 `--session <path>`）。只有
 *   [resumeTarget] 判定「id 形式注定解析不到、而那个文件确实就是这一段会话」时才给 ——
 *   也就是 `findById` 的 cwd 过滤会漏掉、从而**再建一个同 id 文件**的那一格。
 *   与 [continueSessionId] 二选一，两者都给时 pi 先看路径（`PiLaunchOptions.resumeSessionPath`）。
 */
internal fun PiSessionViewModel.launchOptions(
    continueSessionId: String? = null,
    resumeSessionPath: String? = null,
    store: PiSettingsStore = settingsStore,
): PiLaunchOptions = PiLaunchOptions.fromSettingValues(
    offline = null,
    cacheRetention = store.readString("app.runtime.cacheRetention")?.takeIf { it.isNotBlank() },
    noContextFiles = null,
    noExtensions = null,
    noSkills = null,
    noPromptTemplates = null,
    noThemes = null,
    extensionArgs = extensionArgsStore.read(),
    continueSessionId = continueSessionId,
    resumeSessionPath = resumeSessionPath,
    continueMostRecent = resumeLastEnabled(store),
)

/**
 * `app.sessions.resumeLast`：**冷启动是否接回同一工作区的最近一段**（argv 里的 `-c`）。
 *
 * 默认值只有一处：注册表那一行（`PiSettingsCatalog`，`defaultValue = bool(true)`，用户裁决）。
 * 老写法是「`readBoolean` 加一个 `?: false` 兜底」—— 而 `readBoolean` 对**没写过**的键回 null，
 * 所以「默认翻成开」如果只改注册表，运行时仍按关处理：设置页显示「开」、行为却是「每次启动
 * 新对话」。`boolIn` 正是「显式值优先、否则用注册表默认值」的那一处实现。
 *
 * 它只在**冷启动**这条路上说话：进程内重启由 [launchOptions] 的 `continueSessionId` 精确
 * 钉住，与这个开关无关（id 优先于 `-c`）。
 */
internal fun PiSessionViewModel.resumeLastEnabled(store: PiSettingsStore = settingsStore): Boolean = runSuspendCatching {
    PiSettingsCatalog.settings
        .firstOrNull { it.key == PiSessionViewModel.RESUME_LAST_SETTING_KEY }
        ?.boolIn(store)
}.getOrNull() ?: false

/**
 * 这一次（重新）启动该把哪一段对话交出去 —— **id 形式，还是那个文件**。
 *
 * `--session-id` 的前提比它看上去强：pi 的 `SessionManager.findById` 要求
 * **① id 相等 ∧ ② header 的 `cwd` 经 `resolvePath` 后等于这个即将启动的进程的 cwd ∧
 * ③ 文件是 `--session-dir` 那一层的直接子文件**（`core/session-manager.js:1421-1441`、
 * `:441-443`）。三条里漏一条它不是报错，而是**用同一个 id 新建一个文件**
 * （`dist/main.js:344-351`），此后每条消息都写进那个新文件 —— 于是一段对话变成两个文件、
 * 两个都顶着同一个 id。列表**两行都留**（SDK `SessionManager.list` 一个文件一行、不按 id 去重），名字各取自己文件里的第一条 user 消息 —— 这正是用户看到的「名字变成半截开头的
 * 那条」；而在这一条 argv 修好之前，旧版本的列表按 id 只留一行，剩下的那半截看上去就是整段对话
 * （「往上翻，翻到头也没有了」「转录顶部没有『加载更早』」—— 那个文件确实是从那儿开始的）。
 *
 * 第 ② 条在真机上真的会漏：proroot 的 `getcwd()` 会泄漏宿主拼写
 * （`docs/proroot-mode-audit.md:20-48`），所以「同一个目录的两种拼法」写入的会话，在另一种拼法
 * 下 `findById` 的**字符串**比较不过（pi 的 `resolvePath` 不做 realpath）。切换运行时、
 * 重建运行时、换工作区名字，都会翻转这个拼写。
 *
 * 所以这里把「App 知道的文件事实」读出来，交给纯逻辑
 * `app.pi.session.resumeTargetFor` 判定（判定与断言都在 `SessionResume.kt` /
 * `SessionResumeCheck.kt`）：**只有当 pi 的 `findById` 一定、且唯一地命中这个文件时才留在 id
 * 形式**（那一格 argv 与以前逐字相同），其余「App 能为这个文件担保、而 pi 会找不到或会给出
 * 另一份」的格子改成把文件路径交给 pi。**唯一性**是第二条理由：`findById` 取的是 `readdirSync`
 * 顺序里的第一个命中，而不是 mtime 最新的那个 —— 同一个 id 有两份（真劈开的两半都躺在平铺层）
 * 时它可能给出另一份，用户重启后会看到另一个半截、新消息也写进那一份（`countIdLookupCandidates`
 * 数这个，见它的 KDoc）。
 *
 * 与 [resolveSessionFile] 同一个纪律：**不许拿一个 App 说不清的文件去开**。映射不出 host 文件、
 * header 读不出来、header 的 id 不是本机 `get_state` 报的那一个 —— 一律退回 id 形式
 * （也就是今天的行为），因为拿错文件去开等于把用户换到另一段对话里。
 */
internal suspend fun PiSessionViewModel.resumeTarget(): ResumeTarget {
    val meta = _state.value.meta
    val guestPath = meta.sessionFile
    return withContext(Dispatchers.IO) {
        val file = hostSessionFile(guestPath)
        val header = file?.let { runSuspendCatching { SessionFileReader.readHeader(it) }.getOrNull() }
        fun field(key: String): String? =
            (header?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
        val root = File(host.paths().agentDir, "sessions")
        val flat = file?.parentFile?.absolutePath == root.absolutePath
        val launchCwd = guestWorkspace()
        val id = meta.sessionId
        // 「pi 的 `findById` 会不会唯一地命中这个文件」只在文件确实躺在那一层里时才需要问；
        // 其余情况 [resumeTargetFor] 的 flat 判据已经定了路径形式。**算不出来就按 `false` 传**
        // （走路径）—— 那是安全的一边：多走一次精确形式，不会藏掉任何东西。
        val unique = id != null && flat &&
            countIdLookupCandidates(root, id, launchCwd) { SessionFileReader.readHeader(it) } == 1
        resumeTargetFor(
            requestedId = id,
            guestPath = guestPath,
            fileExists = file != null,
            flatChildOfSessionDir = flat,
            headerId = field("id"),
            headerCwd = field("cwd"),
            launchCwd = launchCwd,
            idResolvesUniquely = unique,
        )
    }
}

/**
 * What this app has already recorded going wrong, newest first, for the
 * report's 最近的失败 section.
 *
 * Two sources, because the app records failures in two places: the AppBar's
 * error line ([UiState.lastError], which `fail()` sets on every failed RPC call
 * — that is where `rpc: engine exited with code 1` itself lands) and the error
 * notices the transcript shows. Distinct and bounded, so the same sentence does
 * not appear four times in one report.
 */
internal fun PiSessionViewModel.recentFailuresImpl(): List<String> {
    val state = _state.value
    val seen = LinkedHashSet<String>()
    state.lastError?.takeIf { it.isNotBlank() }?.let { seen += it }
    state.notices
        .filter { it.tone == Notice.Tone.Error }
        .map { it.message }
        .filter { it.isNotBlank() }
        .forEach { seen += it }
    state.runtimeDiagnostics
        .filter { it.type == "error" || it.type == "warning" }
        .map { d -> if (d.path.isNullOrBlank()) d.message else "${d.message} (${d.path})" }
        .filter { it.isNotBlank() }
        .forEach { seen += it }
    return seen.toList().take(PiSessionViewModel.MAX_REPORTED_FAILURES)
}

internal fun parseRuntimeDiagnostics(arr: JsonArray?): List<RuntimeDiagnostic> {
    if (arr == null || arr.isEmpty()) return emptyList()
    return arr.mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val msg = (obj["message"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        if (msg.isEmpty()) return@mapNotNull null
        val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.lowercase() ?: "warning"
        val path = (obj["path"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
        RuntimeDiagnostic(type = type, message = msg, path = path)
    }
}

internal fun PiSessionViewModel.bootImpl(
    rebuild: Boolean = false,
    forceRepair: Boolean = false,
    targetSystemOverride: app.pi.runtime.termux.GuestSystem? = null,
    awaitHandshake: Boolean = false,
    allowFromWorking: Boolean = false,
    pinnedResume: ResumeTarget? = null,
    preserveTranscript: Boolean = false,
) {
    if (bootInFlight || (!allowFromWorking && _state.value.boot is Boot.Working)) return
    if (!rebuild && !forceRepair) {
        val live = session
        if (live != null &&
            live.state.value != PiEngineSession.EngineState.Stopped &&
            live.state.value != PiEngineSession.EngineState.Failed
        ) {
            return
        }
    }
    pendingCrashRecovery = null
    bootInFlight = true
    val retryMode = if (rebuild) {
        RetryMode.Plain
    } else {
        (_state.value.boot as? Boot.Failed)?.failure?.retryMode(provisioningRepairAttempted)
            ?: RetryMode.Plain
    }
    val repair = forceRepair || retryMode == RetryMode.Repair
    if (repair) provisioningRepairAttempted = true
    viewModelScope.launch {
        try {
        val switchSnapshot = ensureDualSystemState()
        val targetSystem = targetSystemOverride ?: switchSnapshot.targetSystem
        if (!rebuild && !forceRepair && targetSystemOverride == null && switchSnapshot.pendingSystem == null) {
            val needsChoice = withContext(Dispatchers.IO) {
                val application = getApplication<Application>()
                val rPrefs = app.pi.runtime.RuntimePreferences.get(application)
                val p = host.paths()
                !rPrefs.hasChosenSystem &&
                    !p.stampFile().isFile &&
                    !app.pi.runtime.termux.TermuxProvisioner.isReady(p.termux)
            }
            if (needsChoice) {
                _state.update { s -> s.copy(boot = Boot.ChooseSystem) }
                return@launch
            }
        }
        val application = getApplication<Application>()
        val targetStore = withContext(Dispatchers.IO) {
            val currentSys = app.pi.runtime.RuntimePreferences.get(application).selectedSystem
            if (targetSystem == currentSys) {
                settingsStore
            } else {
                app.pi.settings.PiSettingsFileStore.forWorkspace(
                    agentDir = host.paths().layoutFor(targetSystem).hostAgentDir,
                    workspace = app.pi.runtime.WorkspaceStore.currentHostForSystem(application, targetSystem),
                )
            }
        }
        val prefs = withContext(Dispatchers.IO) { readPrefs() }
        _state.update { s -> s.copy(prefs = prefs) }
        startEngineService()
        engineTransition = true
        val launchOptions = withContext(Dispatchers.IO) {
            when (pinnedResume) {
                is ResumeTarget.ById -> launchOptions(continueSessionId = pinnedResume.id, store = targetStore)
                is ResumeTarget.ByPath -> launchOptions(resumeSessionPath = pinnedResume.guestPath, store = targetStore)
                ResumeTarget.None, null -> launchOptions(store = targetStore)
            }
        }
        reportExtensionArgsRefusal(launchOptions)
        val verifyHandshake = awaitHandshake || switchSnapshot.isSwitching
        val boot = try {
            host.boot(
                workspaceProvider = {
                    app.pi.runtime.WorkspaceStore.currentHostForSystem(application, targetSystem)
                },
                launch = launchOptions,
                rebuild = rebuild,
                repair = repair,
                targetSystem = targetSystem,
                awaitHandshake = verifyHandshake,
            ) { step ->
                _state.update { s -> s.copy(boot = Boot.Working(step)) }
            }
        } finally {
            engineTransition = false
        }
        when (boot) {
            is PiEngineHost.Boot.Ready -> {
                val application = getApplication<Application>()
                val rPrefs = app.pi.runtime.RuntimePreferences.get(application)
                val systemChanged = rPrefs.selectedSystem != targetSystem
                rPrefs.setSelectedSystem(targetSystem)
                dualSystemState = ensureDualSystemState().commitReady()
                if (systemChanged) {
                    resetStateForSystemChange(application)
                }
                attach(boot.session, preserveTranscript = preserveTranscript && !systemChanged)
            }
            is PiEngineHost.Boot.Failed -> {
                val fallback = withContext(Dispatchers.IO) { computeFallbackOption(boot.system) }
                _state.update { s -> s.copy(
                    boot = Boot.Failed(
                        failure = EngineFailureClassify.provisioning(
                            system = boot.system,
                            message = boot.message,
                            detail = boot.detail,
                            cause = boot.cause,
                        ),
                        fallback = fallback,
                    ),
                ) }
                syncEngineService(engineAttached = session != null, bootInProgress = false)
                reportWakeLockNeed()
            }
            else -> Unit
        }
        } finally {
            bootInFlight = false
            if (_runtimeSwitch.value.targetSystem != null) {
                _runtimeSwitch.value = RuntimeSwitchState()
            }
        }
    }
}

/**
 * Restart the engine, then re-attach this ViewModel to the new process.
 *
 * This is the callback the package and credential screens call through
 * [EngineRestartCoordinator], whose KDoc names the real restart as
 * `{ reason, allow -> engineHost.restart(reason, ...) }`. It lives here
 * because `host` is private, and because the ViewModel — not the settings
 * screen — is what has to keep talking to the engine afterwards.
 *
 * `allowInterrupt` is forwarded verbatim. The coordinator always passes
 * `false`, and pi's own `Busy` state is re-checked independently by
 * [PiEngineHost.restart] (`PiEngineHost.kt:367-372`), so a turn that started
 * between the user's tap and this call cannot be interrupted by accident.
 *
 * Re-attaching on success is not optional: `restart` closes the old process
 * before starting the new one (`PiEngineHost.kt:389-393`) and every action
 * here checks `api != null`, so without it the UI would be inert until the
 * next `boot()`.
 *
 * The launch options are re-read here rather than replayed: the 进程 switches
 * are pi's process configuration, so a restart is exactly the moment they are
 * supposed to take effect (`PiEngineHost.restart`'s `launch` parameter).
 */
internal suspend fun PiSessionViewModel.restartEngineImpl(
    reason: String,
    allowInterrupt: Boolean,
): EngineRestartCoordinator.Outcome {
    // **接回只有一条路：argv。** `host.restart` 的 `launch` 实参在进程被换掉之前求值
    // （下面 `launchOptions(continueSessionId = …)` / `launchOptions(resumeSessionPath = …)`），
    // pi 就带着 `--session-id <id>` 或 `--session <path>` 起来：前者在 `findById` 找到那个 id 时
    // **追加**、找不到就用同一个 id 新建（`main.ts:435-447`、`core/session-manager.ts:938-961`），
    // 后者直接打开那个文件、**没有 cwd 过滤**（`main.ts:337-345`）⇒ 重启用的是同一条对话，
    // 不需要事后再发一条 `switch_session`。用户报的「一个对话被切成好几段」正是从"每个重启
    // 入口各自补一次 `switch_session`"的缝隙里来的，所以这里删除那套机制、只留 argv。
    //
    // **两种形式二选一，由 [resumeTarget] 判定**，因为「找不到就用同一个 id 新建」在
    // `findById` 的三条判据（id ∧ header 的 cwd 等于引擎 cwd ∧ 文件在平铺层）漏掉一条时
    // 会**再建一个同 id 的文件**：一段对话变成两个文件、两个都顶着同一个 id，App 的列表按 id
    // 去重后只剩其中一个 —— 用户报的「重装完只剩后面这一半截、名字也改成半截开头的名字」。
    // 那一格必须走路径形式（`--session <path>`），其余情况一律保持 `--session-id` 逐字不变。
    //
    // **抓在手里再换进程**：`host.restart` 一进去旧引擎就退场（`Stopped` 那一支会清
    // `api`/`session`），期间的 `meta` 谁先写没有约束；把 `_state.value` 读在 `host.restart`
    // 的实参位置上，就多了一处「求值顺序由别人决定」的假设。所以 [resumeTarget] 在这里求值，
    // 它读的 `meta` 就是「换进程之前的那一份」。
    //
    // 覆盖范围：本函数是进程内重启的唯一入口（全仓对该 host 调用的只有两处，另一处在
    // `switchWorkspace` —— 换了 cwd 就该是新会话，那里**不**传 id），运行时开关（proroot
    // 开/关）与装包走的是 `EngineRestartCoordinator` → `PiRoot.kt:787` → 这里。
    //
    // The old engine publishes `Stopped` while it is being retired, and
    // `session` still points at it — the state collector cannot tell that apart
    // from a crash. [engineTransition] is what tells it: without this the
    // collector would stop the foreground service in the middle of a restart,
    // i.e. drop the wake lock across the *new* engine's cold start.
    //
    // 这一行在 `engineTransition = true` **之前**、也在 `host.restart` 之前，见上面那段
    // 「抓在手里再换进程」。**它现在回答的是「用哪种形式钉住」而不是「哪个 id」**：
    // 只有 pi 的 `findById` 真的能找到那个文件时才发 `--session-id`
    // （`app.pi.session.SessionResume.kt` 的 KDoc 与 [resumeTarget]），否则发文件路径 ——
    // 因为那一格 pi 的行为是「用同一个 id 再建一个文件」，也就是用户报的「只剩后面这一半截」。
    val resume = resumeTarget()
    engineTransition = true
    val result = try {
        host.restart(
            reason = reason,
            workspaceProvider = { defaultWorkspace() },
            allowInterrupt = allowInterrupt,
            launch = when (resume) {
                is ResumeTarget.ById -> launchOptions(continueSessionId = resume.id)
                is ResumeTarget.ByPath -> launchOptions(resumeSessionPath = resume.guestPath)
                ResumeTarget.None -> launchOptions()
            },
        )
    } finally {
        engineTransition = false
    }
    if (result is PiEngineHost.Restart.Ok) {
        // 接回**不需要在这里做**：这一次 `host.restart` 的 argv 里已经带了 `--session-id`
        // 或 `--session`（上面那次 `launchOptions(…)`），新引擎启动时就落在同一条对话上。
        attach(result.session)
    } else {
        // A refused restart leaves the old engine running (nothing changes); a
        // failed one leaves none. `session` may lag behind by one collector
        // dispatch, which is why the death branch below is the authority — this
        // call is only here so the service does not outlive a failed restart, and
        // the wake-lock report so the lock taken across the transition is
        // released when the transition ends with no engine.
        syncEngineService(engineAttached = session != null, bootInProgress = false)
        reportWakeLockNeed()
    }
    return result.asOutcome()
}

internal fun PiSessionViewModel.attach(
    engine: PiEngineSession,
    preserveTranscript: Boolean = false,
) {
    // Anything still pending belongs to the *previous* engine (a boot after a
    // failure, or a restart). It can never be answered now, so answer it
    // cancelled against the old session before this one's events arrive —
    // otherwise a dialog from the dead session would be shown against a live
    // engine whose request ids it does not match. Runs before `session` is
    // replaced, which is the whole point.
    cancelAllDialogs()
    clearExtensionChrome()

    session = engine
    api = engine.api
    syncPanelColumnsTo(engine)
    // 扩展 UI 的状态直接来自引擎的归并器；换引擎时 [clearExtensionChrome] 已经清空了上一份。
    extUiJob?.cancel()
    extUiJob = viewModelScope.launch {
        engine.extUi.collect { ext -> _state.update { s -> s.copy(ext = ext) } }
    }
    // 宿主状态快照（debounced `state` 事件 + 所有变更命令的 `withState` 应答）直接同步上下文用量、
    // 累计 token、费用与消息数，不再等用户点开详情页或靠 `delay(700)` 补读 `session.stats`。
    hostStateJob?.cancel()
    hostStateJob = viewModelScope.launch {
        engine.commands.stateStore.state.collect { hostState ->
            if (session !== engine || hostState == null) return@collect
            val prev = _state.value.stats
            val next = hostState.toSessionStats(previousToolResults = prev?.toolResults ?: 0)
            if (next != prev) {
                _state.update { s -> s.copy(stats = next) }
            }
            hostState.toSessionState()?.let { remote ->
                applySessionState(remote, hostState.availableThinkingLevels, hostState)
            }
        }
    }
    // 官方渲染组件自己要求重绘（`ui.requestRender()`：动画、定时刷新）→ 清缓存、换一版，卡片重取。
    // 新转写行在 [syncTranscript] 内按 `changedIndices` 增量探测（O(1)），不再每个流式 token 全表扫描。
    probeEntryTypes(_state.value.transcript)
    renderInvalidateJob?.cancel()
    renderInvalidateJob = viewModelScope.launch {
        engine.hostEvents.collect { ev ->
            onExtensionHostEvent(ev)
            if (ev.name == "ui.cancel") {
                // 宿主收回一个挂起对话框（超时 / AbortSignal / 会话替换）：立刻移出队列，避免死弹窗滞留屏幕。
                val cancelId = ((ev.data as? JsonObject)?.get("id") as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (cancelId != null && dialogs.remove(cancelId) != null) {
                    publishDialogs()
                }
            }
            if (ev.name == "ext.bound") {
                val obj = ev.data as? JsonObject
                val ok = (obj?.get("ok") as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: true
                if (!ok) {
                    val errText = (obj?.get("error") as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                        ?: tr("扩展绑定失败", "Failed to bind extensions")
                    _state.update { s -> s.copy(lastError = errText) }
                    pushNotice(tr("扩展加载失败：$errText", "Extension bind failed: $errText"), Notice.Tone.Error)
                } else {
                    // 后台扩展绑定完成：清空可能提前缓存的「无渲染器」标记，补刷命令表和自定义条目探测。
                    toolRenderCache.reset()
                    messageRenderCache.reset()
                    entryRenderCache.reset()
                    markdownTransformCache.reset()
                    probeEntryTypes(_state.value.transcript)
                    _renderRev.value += 1
                    syncPanelColumnsTo(engine)
                    refreshCommands()
                }
            }
            if (ev.name == "session.bound") {
                val obj = ev.data as? JsonObject
                val first = (obj?.get("first") as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false
                val boundId = (obj?.get("sessionId") as? JsonPrimitive)?.takeIf { it.isString }?.content
                val curId = _state.value.meta.sessionId
                if (!first && internalSessionTransitions.get() == 0 && boundId != null && boundId != curId) {
                    // 仅在扩展主动通过 ctx.newSession / ctx.switchSession / ctx.fork 切换会话时同步刷新；
                    // App 自身发起的切换由 afterSessionReplaced() 统一完成，避免重复回放与高亮跳闪。
                    viewModelScope.launch {
                        if (session !== engine) return@launch
                        afterSessionReplaced()
                    }
                }
            }
            if (ev.name == "agent.error" || ev.name == "host.fatal") {
                val obj = ev.data as? JsonObject
                val msg = (obj?.get("message") as? JsonPrimitive)?.content
                    ?: (obj?.get("error") as? JsonPrimitive)?.content
                    ?: tr("引擎发生错误", "Engine error")
                _state.update { s -> s.copy(lastError = msg) }
                pushNotice(msg, Notice.Tone.Error)
            }
            if (ev.name == "runtime.diagnostics") {
                val incoming = parseRuntimeDiagnostics((ev.data as? JsonObject)?.get("diagnostics") as? JsonArray)
                if (incoming.isNotEmpty()) {
                    _state.update { s ->
                        val merged = (s.runtimeDiagnostics + incoming).distinct()
                        if (merged == s.runtimeDiagnostics) s else s.copy(runtimeDiagnostics = merged)
                    }
                }
            }
            if (ev.name == "project.trust.required") {
                // 官方弹窗：项目里有要信任才加载的东西、又没人表态。事件只发一次，
                // 错过（界面还没挂上）就再也问不到，所以状态存在这里，由 [ProjectTrustHost] 显示。
                refreshTrustPrompt()
            }
            if (ev.name == "sessions.progress") {
                sessionLibrary.parseProgress(ev.data)?.let { onSessionLoadProgress(it) }
            }
            if (ev.name == "auth.changed" || ev.name == "models.changed") {
                refreshModels()
                refreshState()
            }
            if (ev.name == "catalog.changed") {
                // 宿主重载了（扩展 runner 重建、技能 / 模板 / 主题重读）：命令表、工具表、资源与渲染器都可能变了。
                // 任何入口触发的重载都走到这里，面板不再只在 attach / agent_settled 才更新。
                toolRenderCache.reset()
                messageRenderCache.reset()
                entryRenderCache.reset()
                probeEntryTypes(_state.value.transcript)
                markdownTransformCache.reset()
                _renderRev.value += 1
                refreshCommands()
                refreshModels() // 扩展可以注册供应商 / 模型
                refreshState() // 工具表、扩展绑定都在宿主的状态快照里
            }
            if (ev.name == "render.invalidate") {
                val toolCallId = ((ev.data as? JsonObject)?.get("toolCallId") as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (toolCallId != null) {
                    // 定向失效单张工具卡，避免一个异步动画把全会话 200 张卡的缓存清空。
                    toolRenderCache.invalidateTool(toolCallId)
                } else {
                    toolRenderCache.reset()
                    messageRenderCache.reset()
                    entryRenderCache.reset()
                }
                _renderRev.value += 1
            }
            if (ev.name == "settings.changed") {
                val obj = ev.data as? JsonObject
                val method = (obj?.get("method") as? JsonPrimitive)?.takeIf { it.isString }?.content
                val key = (obj?.get("key") as? JsonPrimitive)?.takeIf { it.isString }?.content
                val fullReload = method == "reload" || (method == null && key == null)
                invalidateSettingsCache()
                refreshPrefs()
                if (fullReload || key == "theme" || method == "setTheme" || method == "setThemes") {
                    refreshTheme()
                }
                if (fullReload || method == "setEnableSkillCommands") {
                    refreshCommands()
                }
            }
        }
    }
    hostRequestJob?.cancel()
    hostRequestJob = viewModelScope.launch {
        engine.hostRequests.collect { req ->
            onExtensionHostRequest(req)
        }
    }
    // 会话列表与信任状态统一在下方 attach 协程中于 replayHistory 后拉取，避免与 ensureSessionList 三路竞态互相 cancel。
    // A fresh engine is exactly the moment the settings documents may have
    // changed on disk, so the cache is dropped here rather than left showing
    // pre-write values. See [invalidateSettingsCache].
    invalidateSettingsCache()
    // `autoEngineRestarts` is reset only when this engine actually reaches `Ready` below
    // (not prematurely on process spawn), preventing silent loops if handshake fails.
    provisioningRepairAttempted = false
    // **换了引擎就是换了会话：先把上一段对话的投影清空。**
    //
    // 以前这里只把 `boot` 改成 Ready，转录（`transcript`/`revision`/`streaming`）留着
    // 等新引擎的第一条 publication 来覆盖。那条路依赖 `pub.replaced`/`appliedRevision`
    // 的时序：只要新引擎的第一帧没有以 `replaced = true` 抵达（或者被 `session !== engine`
    // 的守卫吞掉），屏幕上就会**一直留着旧对话**，而模型那边是全新的会话 —— 用户报的
    // 「切完工作区，老对话还在屏幕上，发消息却像新会话」就是这一格。
    //
    // 现在无条件清空：宁可让新会话先空一帧（紧接着 `get_entries` 就把它的内容补上），
    // 也不能让一段已经不属于当前引擎的对话继续显示。
    _state.update { s -> s.copy(
        boot = Boot.Ready,
        transcript = if (preserveTranscript) s.transcript else emptyList(),
        revision = 0,
        streaming = false,
        busy = null,
        bash = null,
        nowMs = null,
        lastUsage = null,
        turnUsage = null,
        runtimeDiagnostics = parseRuntimeDiagnostics(engine.startupDiagnostics),
        bugReportRunning = false,
    ) }
    appliedRevision = 0
    // The queue counters describe **this engine process's** queues, and the engine in
    // hand is brand new, so its queues are empty. pi sends `queue_update` only when
    // the queue changes — `_emitQueueUpdate` (`core/agent-session.js:655`) is called
    // on a steer enqueue (`:1767`), a follow-up enqueue (`:1783`), the removal of a
    // message as it is delivered (`:740` / `:747`) and by `clearQueue` (`:1920`),
    // which is the whole set — so a fresh process
    // never re-states the empty queue — and the counters would keep saying 「排队中 N」
    // about messages no pi process is holding. Reachable by: queue a message while a
    // turn runs, switch workspace (the switch kills that turn), land in the new one.
    //
    // Why this does **not** duplicate [afterSessionReplaced]'s copy of the same reset,
    // and cannot conflict with it: the two answer different facts. That one is 「the
    // engine's session was replaced」 — the five RPC commands (`newSession` /
    // `switchSession` / `importSession` / fork / clone): same process, new session
    // file, and pi re-binds the queues without the app hearing about it. This one is
    // 「the engine is a different process」 — workspace switch, restart, rollback, cold
    // boot — where the queue cannot survive by construction. The two sets of events are
    // disjoint (no caller of [afterSessionReplaced] restarts the engine, and [attach] is
    // never reached by a session-only switch), and even if a future path triggered both,
    // this is an idempotent write of the same value. Dropping either one re-opens its own
    // leak; the session half's argument is on the [UiState.queueSteering] note there.
    if (_state.value.queueSteering != 0 || _state.value.queueFollowUp != 0) {
        // The texts go with the counts: both are written by the same
        // `queue_update` arm ([onEvent]), so clearing one without the other
        // would leave the pending row drawing a message pi no longer holds.
        _state.update { s -> s.copy(
            queueSteering = 0,
            queueFollowUp = 0,
            queueSteeringTexts = emptyList(),
            queueFollowUpTexts = emptyList(),
        ) }
    }
    // Anything typed before this engine attached is deliverable now: replay it in
    // order ([pendingPrompts]). The list is copied and cleared **before** the
    // closures run, so a replay that re-reaches `send` cannot append to the list
    // being iterated — and so a replay that fails cannot leave the queue holding
    // an entry that already ran.
    if (pendingPrompts.isNotEmpty()) {
        val queued = pendingPrompts.toList()
        pendingPrompts.clear()
        queued.forEach { it() }
    }
    engineStateJob?.cancel()
    viewModelScope.launch {
        // 本次收集里**上一个**状态。用收集器自己的局部量而不是 `_state.value.engine`：引擎重启时
        // 旧引擎的收尾（`Stopped`）会因为 `session !== engine` 被丢掉，`_state` 里留下的可能是旧
        // 引擎的 `Ready`，那样「刚起来」这件事就看不出来了。局部量从现在这个引擎的第一条发射
        // 开始数，语义就是「这个引擎刚起来的第一次」。
        var previousState: PiEngineSession.EngineState? = null
        engine.state.collect { engineState ->
            // Only the engine that is still current may write state. A
            // restart attaches a new engine while the old one's collector is
            // still alive, and `PiEngineSession.close()` publishes `Stopped`
            // — that value can be delivered after
            // `attach` has already installed the new session, which would
            // null out the fresh `api` and leave the whole UI inert.
            if (session !== engine) return@collect
            val wasEngineState = previousState
            previousState = engineState
            _state.update { s -> s.copy(engine = engineState) }
            // 引擎**刚起来**时补一次 `get_session_stats`（`Starting` → `Ready`，以及引擎重启
            // 之后的第一帧）。
            //
            // **这不是「每轮一次」的那一次，也没有让它变成两次。** 每轮结束的那一次在
            // `PiEvent.AgentSettled` 那一段（`:2740` 的 `refreshStats()`，F10 本来就有的）；
            // 这里必须把 `Busy → Ready` 排除掉 —— 那**也是**「变成 Ready」（`PiEngineSession.kt:673`
            // 在 `agent_settled`/`agent_end` 上把状态写回 `Ready`），不排除就是每轮读两次。
            // 所以条件是「进入 Ready，且上一个状态不是 Busy」，也就是只有这个引擎的
            // `Starting` → `Ready`（收集器里的第一条 `Ready`）才命中：**每个引擎一次**。`engine.state` 是 StateFlow，相等的值
            // 不会重复发射，所以也不存在「每一帧一次」。
            //
            // 为什么非取不可：环与详情页那些数字唯一的源就是它。`get_state` 不带 contextUsage
            // （`modes/rpc/rpc-mode.ts:450-466` 的 `RpcSessionState` 里没有这个字段），唯一的
            // 提供者是 `getSessionStats`（`core/agent-session.ts:3407` 的
            // `contextUsage: this.getContextUsage()`）。而这个值原来只在**用户打开详情面板**时
            // 才取，于是没点过面板的人看到的百分比一直是 `?`，点一次（哪怕立刻关掉）之后环才开始
            // 工作 —— 用户报的就是这个：「原来不点不工作，点一次在外面才正常工作」。
            //
            // 修好之后 `?` 只剩 D27 那**一个**含义：压缩之后到下次回复之前 pi 真的报不出 percent
            // （`agent-session.ts:3441-3445` 返回 `{tokens:null, percent:null}`，而 contextWindow
            // 仍在）。把「还没取过 stats」也用 `?` 表示，是把 pi 的拼法扩用到了另一个含义上。
            //
            // 频率：`getSessionStats` 要遍历整份会话算累计（`agent-session.ts:3359-3408`），
            // 所以「每次引擎启动一次 + 每轮一次」是它能承受的上限，也是它一直以来的口径。
            if (engineState == PiEngineSession.EngineState.Ready) {
                autoEngineRestarts = 0
            }
            if (engineState == PiEngineSession.EngineState.Ready &&
                wasEngineState != PiEngineSession.EngineState.Busy &&
                _state.value.stats == null
            ) {
                refreshStats()
            }
            if (
                engineState == PiEngineSession.EngineState.Stopped ||
                engineState == PiEngineSession.EngineState.Failed
            ) {
                api = null
                session = null
                cancelAllDialogs()
                clearExtensionChrome()
                bashStream.setLength(0)
                lastBashPublishAt = 0L
                bashStreamTrimmed = false

                val intentional = engine.wasIntentionalClose || engineTransition
                if (intentional) {
                    // Clean intentional teardown (dual-system switch, runtime engine switch,
                    // rebuild, workspace switch, or explicit stop from notification bar):
                    // NEVER record as a crash incident, NEVER fire crash recovery, and NEVER
                    // show "auto-restarting attempt N" banners.
                    _state.update { s ->
                        s.copy(
                            bash = null,
                            busy = null,
                            streaming = false,
                        )
                    }
                    if (!engineTransition) {
                        syncEngineService(engineAttached = false, bootInProgress = false)
                    }
                } else {
                    val capturedStderr = engine.stderrSnapshot()
                    val wasTurnActive = wasEngineState == PiEngineSession.EngineState.Busy ||
                        _state.value.streaming ||
                        _state.value.busy != null
                    val pinnedResume = resumeTarget()
                    val activeSys = host.activeSystem
                    lastEngineExit = EngineDiagnostics(
                        state = engineState.name,
                        exitCode = engine.lastExitCode,
                        stderr = capturedStderr.ifBlank { null },
                        startupMs = PiEngineSession.lastServingMs,
                        droppedEvents = engine.droppedEvents,
                        reducerFailures = engine.reducerFailures,
                        lastRecordProblem = engine.lastRecordProblem,
                    )
                    val recovery = EngineCrashRecovery.decide(
                        attempts = autoEngineRestarts,
                        exitCode = engine.lastExitCode,
                        stderr = capturedStderr,
                        appInForeground = app.pi.PiActivityTracker.isForeground,
                    )
                    val failedBoot = if (recovery != EngineCrashRecovery.Decision.GiveUp) {
                        null
                    } else {
                        val fallback = withContext(Dispatchers.IO) { computeFallbackOption(activeSys) }
                        Boot.Failed(
                            failure = EngineFailureClassify.exit(
                                exitCode = engine.lastExitCode,
                                stderr = capturedStderr,
                                detail = EngineExitCause.detail(
                                    engine.lastExitCode,
                                    capturedStderr,
                                    extensionArgsStore.read(),
                                ),
                                system = activeSys,
                            ),
                            fallback = fallback,
                        )
                    }
                    _state.update { s ->
                        s.copy(
                            bash = null,
                            busy = null,
                            streaming = false,
                            boot = failedBoot ?: s.boot,
                        )
                    }
                    when (recovery) {
                        EngineCrashRecovery.Decision.DeferUntilForeground -> {
                            // Do NOT respawn into a frozen background cgroup; pin the exact
                            // session and reconnect seamlessly the moment the user returns.
                            pendingCrashRecovery = app.pi.domain.EngineRuntimeRepository.PendingCrashRecovery(
                                resumeTarget = pinnedResume,
                                system = activeSys,
                                wasTurnRunning = wasTurnActive,
                                exitCode = engine.lastExitCode,
                                stderr = capturedStderr.ifBlank { null },
                            )
                        }
                        EngineCrashRecovery.Decision.RestartNow -> {
                            autoEngineRestarts += 1
                            val noticeMsg = if (wasTurnActive && EngineCrashRecovery.isLikelySystemKill(engine.lastExitCode, capturedStderr)) {
                                tr(
                                    "引擎被系统终止（退出码 ${engine.lastExitCode ?: "未知"}），正在接回原会话；请检查「后台运行权限」。",
                                    "Engine was terminated by system (exit ${engine.lastExitCode ?: "unknown"}); reconnecting to your session.",
                                )
                            } else {
                                tr("引擎连接中断，正在接回原会话…", "Engine disconnected; reconnecting to your session…")
                            }
                            pushNotice(noticeMsg, Notice.Tone.Warning)
                            viewModelScope.launch {
                                delay(EngineCrashRecovery.RESTART_DELAY_MS)
                                if (session == null && !engineTransition) {
                                    runSuspendCatching {
                                        boot(
                                            targetSystemOverride = activeSys,
                                            pinnedResume = pinnedResume,
                                            preserveTranscript = true,
                                        )
                                    }
                                }
                            }
                        }
                        EngineCrashRecovery.Decision.GiveUp -> {
                            syncEngineService(engineAttached = false, bootInProgress = false)
                        }
                    }
                }
            }
            reportWakeLockNeed()
        }
    }.also { engineStateJob = it }
    // The publication stream starts over with this engine (a fresh
    // `PiEngineSession` counts from 1), so the consumer's marker must too:
    // otherwise the first publication of the new engine could look like the
    // continuation of the old one's revisions, and its `changedIndices` would
    // be applied to the previous session's rows.
    appliedRevision = 0
    // Every collector this function starts is torn down here, before the next one
    // replaces it. They used to live for the whole ViewModel (`viewModelScope`
    // outlives an engine), so a restart or a workspace switch left one set per
    // retired engine running; each of those sets keeps folding its own engine's
    // values, and the guard below is what makes that harmless rather than
    // visible.
    enginePublicationJob?.cancel()
    engineEventsJob?.cancel()
    viewModelScope.launch {
        // The publication, not `revision`: it carries the rows that moved
        // (`TranscriptPublication.changedIndices`), which is the whole point
        // of F7/RR-P7. A `revision` collector can only re-read the reducer's
        // list and diff it here — an O(n) scan per streamed delta.
        engine.publication.collect { pub ->
            // Only the engine that is still current may write state — the same
            // rule the state collector below states for `Stopped`/`Failed`, and
            // the reason it is needed here too: `PiEngineSession.close()` cancels
            // its reader cooperatively (`PiEngineSession.kt:1018`), so a `handle()`
            // already in flight still folds its record and publishes. Without this
            // guard `syncTranscript` would take that publication — the *previous*
            // session's rows — and write it into the state the new engine has
            // already installed, with `appliedRevision` moved to the retired
            // engine's revision as well.
            if (session !== engine) return@collect
            syncTranscript(engine, pub)
        }
    }.also { enginePublicationJob = it }
    viewModelScope.launch {
        engine.events.collect { event ->
            // Same guard, same reason: `onEvent` writes `queueSteering`,
            // `queueFollowUp`, `bash`, `lastError` and the compaction flag
            // unconditionally, and `afterSessionReplaced` has just zeroed the
            // queue counts for the new session.
            if (session !== engine) return@collect
            onEvent(event)
        }
    }.also { engineEventsJob = it }
    // A fresh engine has no transcript in this process. pi owns the session
    // file, so the rows are rebuilt from `get_entries` rather than from memory
    // (audit §6.7) — this is also what makes an extension's `appendEntry`
    // state and its `custom_message`s visible at all.
    viewModelScope.launch {
        // 见 [awaitServing]：宿主 `session.open` 应答前所有读取都会被拒。
        if (!awaitServing(engine)) return@launch
        // The replay projects the whole session. `seedHistory` suspends now, so
        // this no longer blocks the frame thread — but the screen would sit on
        // the previous (usually empty) transcript with no explanation. `busy` is
        // already the AppBar's second line (`engineLabel`), and the switch /
        // fork / clone replays get it from `call`; this attach-time replay is the
        // one that never did. Cleared token-matched, exactly like `call`'s
        // `finally`, so a newer operation's label is never wiped.
        // **刷新状态在 replay 之前**，与 [afterSessionReplaced] 同一条规则（那句
        // KDoc 就是权威版本：replay 的源文件只能由 `get_state` 刚报出来的那个名字决定）。
        //
        // 这一条以前在 attach 里是**反的**（replay 先、refreshState 后），后果正是「一个对话
        // 被切成好几段」：进程内重启时 `_state.meta` 还指着**上一个引擎**的会话文件，而
        // `resolveSessionFile()` 信任 meta（`meta.sessionId` 与那个文件的 header id 一致，
        // 所以校验通过）⇒ 屏幕重新画的是**老对话**，pi 却已经在一个**全新的空会话**上。
        // 用户继续打字，消息落进新文件，列表里于是多出一段标题不同的「版本」。
        //
        // 冷启动的代价是**中性**的：那时 meta 本来就是空的，replay 会走 `get_entries` 那条
        // RPC 回落；现在先问一次 `get_state`、读的是新会话自己的文件（多半只有一行头），仍然
        // 回落一次 —— 一次 RPC 换一次 RPC。
        //
        // 它在 `busy = "正在加载会话"` **之前**：`refreshState` 走 `call`，会先把自己的标签
        // （「读取会话状态」）写上、再在 finally 里清掉；放在它后面写，外层那句会被那次清理
        // 抹掉，replay 期间顶栏什么都不说。
        // **必须 await**：`refreshState` 只是排了一次协程，紧接着的 `replayHistory`
        // 会用**旧 meta** 去挑会话文件 —— 切工作区后重新画出老对话、要发一句消息才切换，
        // 就是这一格。`refreshStateNow` 的 KDoc 是权威版本。
        val initialHostState = engine.commands.stateStore.state.value
        val initialSessionState = initialHostState?.toSessionState()
        if (initialHostState != null && initialSessionState != null) {
            applySessionState(initialSessionState, initialHostState.availableThinkingLevels, initialHostState)
            _state.update { s -> s.copy(stats = initialHostState.toSessionStats(previousToolResults = s.stats?.toolResults ?: 0)) }
            if (initialHostState.availableThinkingLevels == null) {
                refreshThinkingLevels()
            }
        } else {
            api?.let { refreshStateNow(it) }
        }
        // 同一个 `claimBusy`/`releaseBusy` 令牌（见那对函数的 KDoc）：这条路的标签也是
        // **这一次 replay 的**，所以只有它还握着这行时才允许清掉。
        val replayToken = claimBusy(tr("正在加载会话", "Loading session"))
        try {
            replayHistory(engine)
        } finally {
            releaseBusy(replayToken)
        }
        refreshCommands()
        // The agent dir exists for sure by now, so a theme dropped into it
        // while the app was closed is discovered here as well.
        refreshPrefs()
        refreshTheme()
        // 列表已由 primeCache()/reset() 秒级就绪；这里错峰做一次本地直扫同步当前活动会话元数据。
        viewModelScope.launch {
            delay(400)
            if (session === engine) refreshTrustPrompt()
            delay(800)
            if (session === engine) {
                refreshSessions()
                if (_state.value.models.isEmpty()) refreshModels()
            }
        }
        // **没有"接回"这一步了。** 会话由 argv 钉住（[launchOptions] 的
        // `continueSessionId` / `continueMostRecent`）：进程内重启带 `--session-id` 起来，
        // 冷启动带 `-c`（受 `app.sessions.resumeLast` 管辖）。所以这里既不需要事后
        // `switch_session`，也不需要清理"这次新建的空会话"——pi 在没有 assistant 消息时根本
        // 不落盘（`_persist` 的 `hasAssistant` 守卫，`session-manager.ts:1029-1052`）。
    }
}

/**
 * Say, in words, when `app.extensions.args` could not be handed to pi.
 *
 * The parser refuses the same texts pi would have ended the run over — a
 * single-dash option, an `@file`, `--`, a stray word (`ExtensionFlagArgs.Refusal`)
 * — and the honest consequence is that **nothing** from the row is passed
 * (`PiLaunchOptions.extensionFlags` is empty). Saying so here, at the moment the
 * engine is asked to start, is what keeps that from looking like "my flag was
 * ignored". It is a notice rather than a boot failure: the engine is fine.
 */
internal fun PiSessionViewModel.reportExtensionArgsRefusal(launch: PiLaunchOptions) {
    launch.extensionArgsRefusal?.let { pushNotice(message = it, tone = Notice.Tone.Warning) }
}

/**
 * The two "nothing to compact" reasons in the user's language.
 *
 * pi's own words stay in parentheses: the sentence has to be readable in a
 * Chinese UI, and the original has to survive for a bug report
 * (`core/agent-session.ts:1985-1992`). Anything else comes back untouched —
 * a reason this app has never seen is more valuable verbatim than guessed at.
 */
internal fun PiSessionViewModel.compactReasonInChinese(reason: String): String = when {
    reason.contains("Nothing to compact", ignoreCase = true) ->
        tr("这个会话还太小，没有可压缩的内容（pi：$reason）", "Session is too small to compact (pi: $reason)")

    reason.contains("Already compacted", ignoreCase = true) ->
        tr("这个会话已经压缩过了，没有新的内容可压（pi：$reason）", "Session is already compacted with nothing new to compact (pi: $reason)")

    else -> reason
}

/**
 * Track pi's compaction window.
 *
 * Change-gated so a duplicated `compaction_start` does not republish state, and
 * so the two sources ([PiEvent.CompactionStart]/[PiEvent.CompactionEnd] and the
 * `get_state` reconciliation in [refreshState]) can both write it.
 */
internal fun PiSessionViewModel.setCompacting(value: Boolean) {
    if (_state.value.meta.compacting == value) return
    _state.update { s -> s.copy(meta = s.meta.copy(compacting = value)) }
}

/**
 * 引擎的"会话已建好"闸门。
 *
 * SDK 宿主在 `session.open` 应答之前拒绝一切读写（`NOT_OPEN`，「会话还没有建立」）；RPC 时代命令
 * 排在管道里自然等着，现在没有这个缓冲。所以**所有以会话为前提的读取/命令**都经过这里：
 * 引擎就绪（Ready/Busy）返回 true，引擎已死（Failed/Stopped）返回 false，其余状态一直等
 * （手机冷启动可能很慢，那是慢不是坏）。
 */
internal suspend fun PiSessionViewModel.awaitServing(engine: PiEngineSession): Boolean {
    val reached = engine.state.first {
        it == PiEngineSession.EngineState.Ready || it == PiEngineSession.EngineState.Busy ||
            it == PiEngineSession.EngineState.Failed || it == PiEngineSession.EngineState.Stopped
    }
    if (session !== engine) return false
    return reached == PiEngineSession.EngineState.Ready || reached == PiEngineSession.EngineState.Busy
}

internal fun PiSessionViewModel.call(
    label: String,
    noEngine: NoEngine = NoEngine.Notify,
    /**
     * Optional translation of a failure into something the user can act on.
     *
     * The default is [Throwable.message], which for a [HostCommandException] is pi's
     * own English sentence prefixed with the command name — correct, but it
     * names the *symptom* and not one thing to do next. A command whose
     * failures have a small, knowable set of causes passes a mapper here
     * instead; pi's own text is kept inside the sentence, never replaced.
     */
    errorText: ((Throwable) -> String)? = null,
    block: suspend (HostEngineApi) -> Unit,
) {
    val api = this.api
    if (api == null) {
        if (noEngine == NoEngine.Notify) {
            val message = tr("引擎未就绪：pi 现在不在运行，$label 没有执行。", "Engine not ready: pi is not running; $label skipped.")
            if (_state.value.notices.lastOrNull()?.message != message) fail(message)
        }
        return
    }
    val engine = session
    viewModelScope.launch {
        // 命令先排队，等宿主打开会话再发；引擎死了就悄悄放弃（死因已有专门的界面）。
        if (engine != null && !awaitServing(engine)) return@launch
        val token = claimBusy(label)
        try {
            block(api)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            fail(
                errorText?.invoke(error)
                    ?: error.message?.takeIf { it.isNotBlank() }
                    ?: tr("$label 失败", "$label failed"),
            )
        } finally {
            releaseBusy(token)
        }
    }
}

