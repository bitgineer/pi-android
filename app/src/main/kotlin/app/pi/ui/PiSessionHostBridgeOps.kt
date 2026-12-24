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
 * Re-read everything `get_state` carries.
 *
 * Polled rather than event-driven on purpose: `model_select` never reaches
 * session listeners (`agent-session.ts:1659-1670`), so an extension that
 * switches the model would otherwise leave the app's indicator lying. Called
 * on attach and after every `agent_settled` (audit §6.8).
 */
internal fun PiSessionViewModel.refreshStateImpl() {
    call(tr("读取会话状态", "Load session state"), NoEngine.Quiet) { api -> loadState(api) }
}

/**
 * [refreshState] 的**可等待**版本：发一次 `get_state`、写进 meta，然后才返回。
 *
 * ## 为什么必须有它（2026-11-04 用户报的「切完工作区还是老会话」）
 *
 * `call` 是 fire-and-forget —— 它内部 `viewModelScope.launch`，**立刻返回**。于是
 *
 *     refreshState()          // 只是排了一次协程（fire-and-forget）
 *     replayHistory(engine)   // 用的仍然是**旧** meta
 *
 * 两句写在相邻行也毫无顺序保证。`replayHistory` 的源文件由 `meta.sessionFile` 决定，
 * 所以它读的是**上一个引擎那段会话的文件**：切工作区之后，新引擎在一个全新的空会话上，
 * 屏幕上却重新画出了旧对话；而 clearing 那一帧要等到新会话的第一条 publication
 * (`replaced = true`) 才到 —— 用户看到的就是「表面上还是老会话，发一句话才切换」。
 *
 * 所以凡是以 meta 为输入的后续动作（`attach` 的 replay、`afterSessionReplaced` 的
 * replay）都必须先 await 这一句。失败不抛：`get_state` 拿不到时 replay 会走
 * `get_entries` 回落，而 `call` 版本的报错行为一点没变。
 */
internal suspend fun PiSessionViewModel.refreshStateNow(api: HostEngineApi) {
    runSuspendCatching { loadState(api) }
}

internal fun PiSessionViewModel.applySessionState(
    remote: PiResponses.SessionState,
    levels: List<String>? = null,
    hostState: app.pi.host.HostState? = null,
) {
    val routed = hostState?.let { hs ->
        val p = hs.routedModelProvider
        val id = hs.routedModelId
        when {
            !p.isNullOrBlank() && !id.isNullOrBlank() -> "$p/$id"
            !id.isNullOrBlank() -> id
            else -> null
        }
    }
    _state.update { s ->
        val current = s.meta
        val level = remote.thinkingLevel?.takeIf { it.isNotBlank() } ?: current.thinkingLevel
        val resolvedLevels = levels ?: current.thinkingLevels
        val resolvedSupportsThinking = hostState?.supportsThinking
            ?: remote.model?.reasoning
            ?: (if (resolvedLevels.isNotEmpty()) resolvedLevels.size > 1 else current.supportsThinking)
        s.copy(
            meta = current.copy(
                model = remote.model,
                thinkingLevel = level,
                thinkingLevels = resolvedLevels,
                steeringMode = queueModeOf(remote.steeringMode) ?: current.steeringMode,
                followUpMode = queueModeOf(remote.followUpMode) ?: current.followUpMode,
                autoCompaction = remote.autoCompactionEnabled,
                autoRetry = hostState?.autoRetryEnabled ?: current.autoRetry,
                sessionName = remote.sessionName?.takeIf { it.isNotBlank() },
                sessionId = remote.sessionId,
                sessionFile = remote.sessionFile,
                messageCount = remote.messageCount,
                compacting = remote.isCompacting,
                retrying = hostState?.isRetrying ?: current.retrying,
                retryAttempt = hostState?.retryAttempt ?: current.retryAttempt,
                bashRunning = hostState?.isBashRunning ?: current.bashRunning,
                scopedModelCount = hostState?.scopedModelCount ?: current.scopedModelCount,
                routedModel = if (hostState != null) routed else current.routedModel,
                supportsThinking = resolvedSupportsThinking,
            ),
            overriddenNativeTools = hostState?.overriddenNativeTools ?: s.overriddenNativeTools,
        )
    }
}

internal suspend fun PiSessionViewModel.loadState(api: HostEngineApi) {
    val remote = api.getState()
    val cached = session?.commands?.stateStore?.state?.value
    applySessionState(remote, cached?.availableThinkingLevels, cached)
    if (cached?.availableThinkingLevels == null) {
        refreshThinkingLevels()
    }
}

/**
 * `get_available_thinking_levels`. The set is a function of the selected
 * model (`agent-session.ts` `getAvailableThinkingLevels`), so it is reloaded
 * after every model change as well as on attach.
 */
internal fun PiSessionViewModel.refreshThinkingLevelsImpl() {
    call(tr("读取思考等级", "Load thinking levels")) { api ->
        val levels = api.getAvailableThinkingLevels()
        _state.update { s -> s.copy(
            meta = s.meta.copy(
                thinkingLevels = levels,
                supportsThinking = (s.meta.model?.reasoning == true) || levels.size > 1,
            ),
        ) }
    }
}

/** `get_available_models`, for the model picker. */
internal fun PiSessionViewModel.refreshModelsImpl() {
    call(tr("读取模型列表", "Load models")) { api ->
        val models = api.getAvailableModels()
        _state.update { s -> s.copy(models = models) }
    }
}

/** 对齐官方 ModelSelectorComponent：主动从各已连接供应商拉取最新模型目录并刷新列表。 */
internal fun PiSessionViewModel.refreshModelsCatalogImpl() {
    call(tr("刷新模型目录", "Refresh models")) { api ->
        session?.auth?.let { auth -> runSuspendCatching { auth.refreshModels() } }
        val models = api.getAvailableModels()
        _state.update { s -> s.copy(models = models) }
    }
}

/**
 * `get_commands` plus pi's built-ins — the `/` palette.
 *
 * Reloaded on attach and after every `agent_settled`: extensions register
 * commands at load time and `resources_discover` can add skills and templates
 * later, both of which change this list with no dedicated wire event.
 *
 * Also reloaded when `enableSkillCommands` is written ([onSettingWritten]): the
 * filter that implements it lives in `piCommandPalette`, so the cached list has
 * to be rebuilt for the switch to be anything but decorative.
 */
internal fun PiSessionViewModel.refreshCommandsImpl() {
    call(tr("读取命令列表", "Load commands")) { api ->
        // pi's own default is true (`settings-manager.ts:1165`).
        val skillCommands = settingsStore.readBoolean("enableSkillCommands") ?: true
        val catalog = api.getCommandCatalog()
        val palette = piCommandPalette(
            catalog.commands,
            builtins = builtinRows(catalog.builtins),
            skillCommandsEnabled = skillCommands,
        )
        _state.update { s ->
            s.copy(
                commands = palette,
                commandsLoaded = true,
                extensionShortcuts = catalog.shortcuts,
            )
        }
    }
}

/** `get_session_stats`, for the stats sheet and the context-usage line. */
internal fun PiSessionViewModel.refreshStatsImpl() {
    call(tr("读取会话统计", "Load session stats")) { api ->
        val stats = api.getSessionStats()
        _state.update { s -> s.copy(stats = stats) }
    }
}

/**
 * 给会话树上的条目打标签（书签）；`label` 为 null/空 = 清除。SDK 的 `appendLabelChange`：
 * 只追加一条 `label` 条目，不改写已有记录。树随后重读，标签就出现在那一行上。
 */
internal fun PiSessionViewModel.setEntryLabelImpl(entryId: String, label: String?) {
    val engine = session ?: return fail(tr("引擎未就绪：pi 现在不在运行，标签没有保存。", "Engine not ready: label not saved."))
    call(tr("保存标签", "Save label")) { _ ->
        engine.commands.setLabel(entryId, label)
        refreshTree()
    }
}

/**
 * 把一条用户消息从**模型上下文**里隐藏（SDK 的 `appendContextEdit`）：对话页仍然看得见、记录一个字不少，
 * 只是之后发给模型的上下文里不再有它。宿主在流式生成中会拒绝，原话经 [call] 的失败通道告诉用户。
 */
internal fun PiSessionViewModel.hideEntryFromContextImpl(entryId: String) {
    val engine = session ?: return fail(tr("引擎未就绪：pi 现在不在运行，没有执行。", "Engine not ready: action not executed."))
    call(tr("从上下文隐藏", "Hide from context")) { _ ->
        engine.commands.hideFromContext(entryId)
        refreshTree()
        refreshStats()
        pushNotice(tr("已从模型上下文隐藏，后续对话不再发送此消息。", "Hidden from model context for subsequent turns."), Notice.Tone.Info)
    }
}

/**
 * `/bug`：让当前模型描述「这个会话哪里不对」，成文后交给 [deliver]（界面负责复制到剪贴板）。
 * 宿主的 `session.bugReport` 要等一轮模型调用，期间在聊天页显示可取消状态条；失败如实说。
 */
internal fun PiSessionViewModel.generateBugReportImpl(hint: String?, deliver: (String) -> Unit) {
    val adv = advanced() ?: return pushNotice(tr("引擎未就绪：pi 现在不在运行，没有生成问题报告。", "Engine not ready: bug report not generated."), Notice.Tone.Warning)
    if (_state.value.bugReportRunning) {
        pushNotice(tr("问题报告已在生成中。", "Bug report is already generating."), Notice.Tone.Info)
        return
    }
    _state.update { s -> s.copy(bugReportRunning = true) }
    pushNotice(tr("正在生成问题报告，要等模型回一轮…", "Generating bug report…"), Notice.Tone.Info)
    viewModelScope.launch {
        try {
            runSuspendCatching { adv.bugReport(hint) }
                .onSuccess { text ->
                    if (text.isBlank()) pushNotice(tr("模型没有给出报告内容。", "Model returned an empty report."), Notice.Tone.Warning) else deliver(text)
                }
                .onFailure { err ->
                    val msg = err.message.orEmpty()
                    if (msg.contains("abort", ignoreCase = true) || msg.contains("cancel", ignoreCase = true) || msg.contains("取消")) {
                        pushNotice(tr("已取消生成问题报告。", "Bug report generation cancelled."), Notice.Tone.Info)
                    } else {
                        pushNotice(tr("生成问题报告失败：${msg.ifBlank { err::class.simpleName }}", "Bug report failed: ${msg.ifBlank { err::class.simpleName }}"), Notice.Tone.Warning)
                    }
                }
        } finally {
            _state.update { s -> if (s.bugReportRunning) s.copy(bugReportRunning = false) else s }
        }
    }
}

/** 取消正在生成的 `/bug` 问题报告（宿主 `session.bugReportCancel`）。 */
internal fun PiSessionViewModel.cancelBugReportImpl() {
    val adv = advanced()
    _state.update { s -> if (s.bugReportRunning) s.copy(bugReportRunning = false) else s }
    if (adv == null) return
    viewModelScope.launch {
        runSuspendCatching { adv.cancelBugReport() }
    }
}

/**
 * 重新加载扩展、技能、提示词模板和主题（pi 的 `/reload`，宿主的 `session.reload`）。
 * 不重启引擎：host 在进程内重建资源加载器，对话和进行中的会话都不受影响。
 * 启动尚未完成时自动排队（避免要点两次），执行期间带明确忙碌提示并主动刷新命令表与状态。
 */
internal fun PiSessionViewModel.reloadResourcesImpl() {
    if (parkUntilAttached { reloadResources() }) {
        pushNotice(tr("引擎还在启动：重新加载已排队，启动完成后会自动执行。", "Engine is starting: reload queued and will run once ready."), Notice.Tone.Info)
        return
    }
    if (reloadingResources) return
    val ext = extensionsAccess()?.ext ?: return pushNotice(tr("引擎未就绪：pi 现在不在运行，没有重新加载。", "Engine not ready: reload skipped."), Notice.Tone.Warning)
    reloadingResources = true
    viewModelScope.launch {
        val token = claimBusy(tr("正在重新加载扩展与资源", "Reloading extensions & resources"))
        try {
            runSuspendCatching { ext.reload() }
                .onSuccess {
                    refreshCommands()
                    refreshPrefs()
                    refreshTheme()
                    pushNotice(tr("已重新加载扩展、技能、提示词和主题。", "Reloaded extensions, skills, prompts, and themes."), Notice.Tone.Info)
                }
                .onFailure { pushNotice(tr("重新加载失败：${it.message ?: it::class.simpleName}", "Reload failed: ${it.message ?: it::class.simpleName}"), Notice.Tone.Warning) }
        } finally {
            reloadingResources = false
            releaseBusy(token)
        }
    }
}

/**
 * 找出这行消息在 pi 会话里的条目 id，再交给 [then]；找不到就如实说，不猜。
 * 匹配规则与它的 harness 在 [MessageEntryResolver]。pi 只在第一条助手消息写完后才把会话落盘，
 * 所以刚发出的第一轮里这里可能还找不到——话术里写明原因，而不是报一个泛泛的「失败」。
 */
internal fun PiSessionViewModel.resolveEntryThen(item: TranscriptItem, what: String, then: (String) -> Unit) {
    val api = this.api ?: return fail(tr("引擎未就绪：pi 现在不在运行，$what 没有执行。", "Engine not ready: $what skipped."))
    val (role, text) = when (item) {
        is UserMessage -> MessageRole.User.wire to item.text
        is AssistantText -> MessageRole.Assistant.wire to item.text
        else -> return
    }
    viewModelScope.launch {
        val id = runSuspendCatching {
            val raw = api.getEntriesRaw().entries
            MessageEntryResolver.resolve(raw.mapNotNull { entryText(it) }, item.key, role, text)
        }.getOrNull()
        if (id == null) {
            pushNotice(tr("这条消息还没写进 pi 的会话文件（pi 在第一轮回答结束后才落盘），$what 暂时做不了。", "This message is not persisted to the session file yet; $what is unavailable until the first turn finishes."), Notice.Tone.Warning)
        } else {
            then(id)
        }
    }
}

/** 原始条目 → 只剩角色与文本块；不是消息条目的返回 null。 */
internal fun PiSessionViewModel.entryText(entry: kotlinx.serialization.json.JsonObject): EntryText? {
    val id = (entry["id"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    if ((entry["type"] as? kotlinx.serialization.json.JsonPrimitive)?.content != "message") return null
    val message = entry["message"] as? kotlinx.serialization.json.JsonObject ?: return null
    val role = (message["role"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.lowercase() ?: return null
    val content = message["content"]
    val texts = when (content) {
        is kotlinx.serialization.json.JsonPrimitive -> listOf(content.content)
        is kotlinx.serialization.json.JsonArray -> content.mapNotNull { block ->
            val o = block as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
            if ((o["type"] as? kotlinx.serialization.json.JsonPrimitive)?.content != "text") null
            else (o["text"] as? kotlinx.serialization.json.JsonPrimitive)?.content
        }
        else -> emptyList()
    }
    return EntryText(id, role, texts)
}

internal fun PiSessionViewModel.extensionRenderColumns(): Int = effectiveExtensionColumns(panelColumns)

/**
 * 面板能放多少列等宽字符 → 宿主，让组件工厂按这个宽度重绘。布局抖动时防抖 100 ms；
 * 经过 [effectiveExtensionColumns] 保留官方 Pi 桌面 80 列下限（窄屏靠卡片横向滑动阅读，
 * 不把桌面扩展压扁砍成 `...`；大屏/横屏 > 80 列仍按实测宽度自然铺开）。
 * 引擎冷启动挂接（attach）或扩展绑定完成（ext.bound）时由 [syncPanelColumnsTo] 主动补发。
 */
internal fun PiSessionViewModel.setPanelColumnsImpl(columns: Int) {
    val target = effectiveExtensionColumns(columns)
    if (target == panelColumns) return
    panelColumns = target
    panelResizeJob?.cancel()
    panelResizeJob = viewModelScope.launch {
        delay(PANEL_RESIZE_DEBOUNCE_MS)
        runSuspendCatching { session?.commands?.uiResize(target) }
    }
}

internal fun PiSessionViewModel.syncPanelColumnsTo(engine: PiEngineSession) {
    val cols = extensionRenderColumns()
    viewModelScope.launch {
        if (session !== engine) return@launch
        runSuspendCatching { engine.commands.uiResize(cols) }
    }
}

/** 「扩展 / MCP」界面的宿主入口；引擎没起来为 null（界面据此说明，而不是假装有数据）。 */
internal fun PiSessionViewModel.extensionsAccessImpl(): app.pi.host.ExtensionsAccess? {
    val s = session ?: return null
    return app.pi.host.ExtensionsAccess(
        ext = app.pi.host.HostExtensions(s.commands),
        resources = app.pi.host.HostResources { s.commands },
        events = s.hostEvents,
        requests = s.hostRequests,
        respond = { id, value, cancelled -> s.client.respond(id, value, cancelled) },
    )
}

internal fun PiSessionViewModel.refreshTrustPrompt() {
    val c = session?.commands ?: return
    viewModelScope.launch {
        val st = runSuspendCatching { app.pi.packages.PiProjectTrust.parse(c.trustState().data) }.getOrNull()
        _trustPrompt.value = st?.takeIf { it.undecided }
    }
}

/** 用户在弹窗里选了一项。失败时返回宿主原话（弹窗保留，用户可重试）。 */
internal suspend fun PiSessionViewModel.answerTrustImpl(option: app.pi.packages.PiProjectTrust.Option): String? {
    val c = session?.commands ?: return tr("引擎没在运行。", "Engine is not running.")
    return try {
        c.setTrust(option.trusted, option.remember.key)
        _trustPrompt.value = null
        null
    } catch (e: app.pi.host.HostException) {
        e.message ?: e.code
    }
}

/** 用户通过 `/trust` 主动弹出官方项目信任弹窗（无论是否已表态均可就地管理）。 */
internal fun PiSessionViewModel.openProjectTrustPromptImpl() {
    val c = session?.commands ?: run {
        pushNotice(tr("引擎未运行，暂时无法读取项目信任状态。", "Engine is not running; cannot read project trust."), Notice.Tone.Warning)
        return
    }
    viewModelScope.launch {
        val st = runSuspendCatching { app.pi.packages.PiProjectTrust.parse(c.trustState().data) }.getOrNull()
        if (st != null) {
            _trustPrompt.value = st
        } else {
            pushNotice(tr("读取项目信任状态失败。", "Failed to read project trust status."), Notice.Tone.Error)
        }
    }
}

/** `/logout <provider>`：就地调用官方 `auth.logout` 移除指定服务商登录凭据。 */
internal fun PiSessionViewModel.logoutProviderImpl(providerId: String) {
    val auth = hostAuth() ?: run {
        pushNotice(tr("引擎未运行，暂时无法退出登录。", "Engine is not running; cannot log out."), Notice.Tone.Warning)
        return
    }
    val target = providerId.trim()
    if (target.isEmpty()) return
    viewModelScope.launch {
        runSuspendCatching { auth.logout(target) }
            .onSuccess {
                refreshModels()
                pushNotice(tr("已退出「$target」的登录凭据。", "Logged out of \"$target\"."), Notice.Tone.Info)
            }
            .onFailure { err ->
                pushNotice(
                    err.message ?: tr("退出「$target」登录失败。", "Failed to log out of \"$target\"."),
                    Notice.Tone.Error,
                )
            }
    }
}

/**
 * 把 App 当前色板与主题名交给宿主，让扩展组件的 `theme.fg(...)` 与 `theme.name` 跟着 App 主题走。
 * 宿主进程重启后色板回到默认，所以界面在引擎每次就绪时再推一次。失败不打扰用户：
 * 最坏只是扩展组件用默认暗色。
 */
internal fun PiSessionViewModel.pushExtensionPaletteImpl(palette: Map<String, String>, themeName: String? = null) {
    val commands = hostCommands() ?: return
    viewModelScope.launch { runSuspendCatching { commands.uiPalette(palette, themeName) } }
}

internal fun PiSessionViewModel.probeEntryTypes(transcript: List<TranscriptItem>, changedIndices: List<Int>? = null) =
    extensionRenderRepo.probeEntryTypes(viewModelScope, transcript, changedIndices)

/** 键盘 / 文本 → 一个交互式表面（`ctx.ui.custom()` / 工厂 widget）。宿主喂给组件的 `handleInput` 后重绘。 */
internal fun PiSessionViewModel.sendSurfaceInputImpl(surfaceId: String, data: String) {
    val commands = session?.commands ?: return
    viewModelScope.launch { runSuspendCatching { commands.uiInput(surfaceId, data) } }
}

/** 触控事件 → 组件 `handleMouse`（`ui.mouse`，支持 press / click / release / wheel）。 */
internal fun PiSessionViewModel.sendSurfaceMouseImpl(
    surfaceId: String,
    x: Int,
    y: Int,
    width: Int,
    height: Int,
    type: String = "click",
    wheelDelta: Int? = null,
) {
    val commands = session?.commands ?: return
    viewModelScope.launch {
        runSuspendCatching {
            commands.uiMouse(
                surfaceId = surfaceId,
                x = x,
                y = y,
                type = type,
                width = width,
                height = height,
                wheelDelta = wheelDelta,
            )
        }
    }
}

/** 全屏/浮层表面独立尺寸同步（带 `surfaceId`），不与聊天区 widget 栏列宽互相覆盖。 */
internal fun PiSessionViewModel.resizeSurfaceImpl(surfaceId: String, columns: Int, rows: Int) {
    surfaceResizeJob?.cancel()
    surfaceResizeJob = viewModelScope.launch {
        delay(PANEL_RESIZE_DEBOUNCE_MS)
        runSuspendCatching { session?.commands?.uiResize(columns, rows.takeIf { it > 0 }, surfaceId = surfaceId) }
    }
}

/** 关闭持久化 widget 的交互表面弹窗时清空该表面的独立列宽覆写，恢复随全局面板宽度重绘。 */
internal fun PiSessionViewModel.resetSurfaceSizeImpl(surfaceId: String) {
    surfaceResizeJob?.cancel()
    viewModelScope.launch {
        runSuspendCatching { session?.commands?.uiResetSurfaceSize(surfaceId) }
    }
}

/** 把聊天输入框内容同步到宿主，让扩展调用 `ctx.ui.getEditorText()` 能拿到真实草稿。 */
internal fun PiSessionViewModel.syncEditorStateImpl(text: String) {
    if (text == lastSyncedEditorText) return
    editorSyncJob?.cancel()
    editorSyncJob = viewModelScope.launch {
        delay(150)
        val commands = session?.commands ?: return@launch
        lastSyncedEditorText = text
        runSuspendCatching { commands.uiEditorState(text) }
    }
}

/** 将用户在 App 中切换的工具展开态同步回宿主（`ctx.ui.getToolsExpanded()` 一致）。 */
internal fun PiSessionViewModel.setToolsExpandedRemoteImpl(expanded: Boolean) {
    val commands = session?.commands ?: return
    viewModelScope.launch { runSuspendCatching { commands.uiSetToolsExpanded(expanded) } }
}

/** 触屏触发扩展通过 `pi.registerShortcut(shortcut, ...)` 注册的快捷键。 */
internal fun PiSessionViewModel.triggerExtensionShortcutImpl(shortcut: String) {
    call(tr("执行快捷键", "Trigger shortcut")) { api -> api.triggerShortcut(shortcut) }
}

/** 将终端按键或已提交输入送过扩展 `ctx.ui.onTerminalInput` 监听器链，并把 `{ consume, data }` 回传给输入框。 */
internal fun PiSessionViewModel.dispatchTerminalInputImpl(
    data: String,
    onResult: ((consumed: Boolean, rewritten: String) -> Unit)? = null,
) {
    val commands = session?.commands ?: return
    viewModelScope.launch {
        val res = runSuspendCatching { commands.uiTerminalInput(data) }.getOrNull() ?: return@launch
        onResult?.invoke(res.first, res.second)
    }
}

/** 兼容旧签名：单向送出硬件键序列。 */
internal fun PiSessionViewModel.sendTerminalInputImpl(data: String) = dispatchTerminalInput(data, null)

/** 按需把扩展注册的自定义编辑器（`setEditorComponent`）以 TUI 交互表面打开。 */
internal fun PiSessionViewModel.openCustomEditorImpl() {
    val commands = session?.commands ?: return
    viewModelScope.launch {
        val opened = runSuspendCatching { commands.uiOpenCustomEditor() }.getOrDefault(false)
        if (!opened) {
            pushNotice(
                tr("当前没有扩展注册自定义编辑器。", "No extension has registered a custom editor."),
                Notice.Tone.Info,
            )
        }
    }
}

/** 用户点 ✕：先 Esc（组件自己收尾、自己 `done()`），它不理就强关；强关会让扩展的 await 以 undefined 返回。 */
internal fun PiSessionViewModel.closeSurfaceImpl(surfaceId: String) {
    val commands = session?.commands ?: return
    viewModelScope.launch {
        runSuspendCatching { commands.uiInput(surfaceId, "\u001b") }
        delay(SURFACE_ESC_GRACE_MS)
        if (_state.value.ext.customStack.any { it.surfaceId == surfaceId }) {
            runSuspendCatching { commands.uiClose(surfaceId) }
        }
    }
}

/** 「模型与供应商」页要的全部宿主能力；引擎没跑时 null。 */
internal fun PiSessionViewModel.modelsHostImpl(): app.pi.ui.models.ModelsHost? {
    val engine = session ?: return null
    val api = engine.api
    return app.pi.ui.models.ModelsHost(
        auth = engine.auth,
        advanced = engine.advanced,
        events = engine.client.signals.filterIsInstance<app.pi.host.HostSignal.Event>(),
        requests = engine.client.requests,
        answer = { id, value, cancelled ->
            engine.client.respond(id, value?.let { kotlinx.serialization.json.JsonPrimitive(it) }, cancelled)
        },
        models = { api.getAvailableModels().also { m -> _state.update { s -> s.copy(models = m) } } },
        catalog = { provider -> api.getModelCatalog(provider) },
        catalogAll = { api.getModelCatalog(null) },
        imageModels = { all, provider -> api.getModelsOfType("image", all, provider) },
        classifierModels = { all, provider -> api.getModelsOfType("classifier", all, provider) },
        selectModel = { provider, id, persist ->
            val applied = api.setModel(provider, id, persist)
            _state.update { s -> s.copy(meta = s.meta.copy(model = applied)) }
        },
        currentModel = { _state.value.meta.model?.let { m -> m.provider?.let { it to m.id } } },
        currentThinking = { _state.value.meta.thinkingLevel },
        thinkingLevels = {
            val cached = engine.commands.stateStore.state.value?.availableThinkingLevels
            val levels = if (!cached.isNullOrEmpty()) cached else api.getAvailableThinkingLevels()
            _state.update { s -> s.copy(meta = s.meta.copy(thinkingLevels = levels)) }
            levels
        },
        setThinking = { level ->
            api.setThinkingLevel(level)
            val applied = engine.commands.stateStore.state.value?.thinkingLevel?.takeIf { it.isNotBlank() } ?: level
            _state.update { s -> s.copy(meta = s.meta.copy(thinkingLevel = applied)) }
        },
        setDefaultThinkingLevel = { level ->
            engine.commands.settingsSet("setDefaultThinkingLevel", listOf(JsonPrimitive(level)))
            invalidateSettingsCache()
        },
        setModelThinkingLevel = { provider, modelId, level ->
            engine.commands.settingsSet(
                "setModelThinkingLevel",
                listOf(JsonPrimitive(provider), JsonPrimitive(modelId), JsonPrimitive(level)),
            )
            invalidateSettingsCache()
        },
        removeModelThinkingLevel = { provider, modelId ->
            engine.commands.settingsSet(
                "removeModelThinkingLevel",
                listOf(JsonPrimitive(provider), JsonPrimitive(modelId)),
            )
            invalidateSettingsCache()
        },
        setEnabledModels = { patterns ->
            val params = if (patterns.isNullOrEmpty()) {
                emptyList()
            } else {
                listOf(JsonArray(patterns.map { JsonPrimitive(it) }))
            }
            engine.commands.settingsSet("setEnabledModels", params)
            invalidateSettingsCache()
        },
        setNotice = { key, show ->
            engine.commands.settingsSet("setNotice", listOf(JsonPrimitive(key), JsonPrimitive(show)))
            invalidateSettingsCache()
            refreshPrefs()
        },
    )
}

/** 只改「发给模型的版本」（SDK `appendContextEdit` 带替换内容），原文保留。 */
internal fun PiSessionViewModel.replaceEntryInContextImpl(entryId: String, text: String) {
    val engine = session ?: return fail(tr("引擎未就绪：pi 现在不在运行，没有执行。", "Engine not ready: action not executed."))
    call(tr("改写上下文", "Edit context")) { _ ->
        engine.commands.replaceInContext(entryId, text)
        refreshTree()
        refreshStats()
        pushNotice(tr("已更新发给模型的上下文版本，原始记录已保留。", "Updated model context version; original message preserved."), Notice.Tone.Info)
    }
}

/** 停止正在进行的上下文压缩（SDK `abortCompaction`）；聊天页的状态卡直接用。 */
internal fun PiSessionViewModel.abortCompactionImpl() {
    val engine = session ?: return
    viewModelScope.launch { runSuspendCatching { engine.advanced.abortCompaction() } }
}

/** 停止正在进行的分支摘要（SDK `abortBranchSummary`）。 */
internal fun PiSessionViewModel.abortBranchSummaryImpl() {
    val engine = session ?: return
    viewModelScope.launch { runSuspendCatching { engine.advanced.abortBranchSummary() } }
}

internal fun PiSessionViewModel.refreshTreeImpl() {
    if (treeRefreshInFlight) {
        treeRefreshQueued = true
        return
    }
    if (api == null) {
        // 引擎没跑：照旧走 call() 自己的「引擎未就绪」提示；block 不会执行，
        // 所以这条路不落守卫（否则 flag 永远清不掉）。
        _state.update { s ->
            if (s.tree == null) s.copy(treeError = tr("引擎未就绪：pi 现在不在运行。", "Engine not ready: pi is not running.")) else s
        }
        call(tr("读取会话树", "Load session tree")) { live ->
            val tree = live.getTree()
            _state.update { s -> s.copy(tree = tree, treeError = null) }
        }
        return
    }
    _state.update { s -> if (s.treeError != null) s.copy(treeError = null) else s }
    treeRefreshInFlight = true
    // `call` 的 block 在 `Main.immediate` 上是**同步跑起来**的（调用点在主线程），
    // 所以它返回时 `started` 已经如实回答了「block 到底进没进」。进了，标志属于这次
    // 读，由 block 自己的 `finally` 释放；没进，只能在这里释放，否则标志永远不落。
    var started = false
    try {
        call(tr("读取会话树", "Load session tree")) { live ->
            started = true
            try {
                val tree = live.getTree()
                _state.update { s -> s.copy(tree = tree, treeError = null) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                val detail = error.message?.takeIf { it.isNotBlank() }
                    ?: tr("读取会话树失败", "Failed to load session tree")
                _state.update { s -> s.copy(treeError = detail) }
                throw error
            } finally {
                treeRefreshInFlight = false
                if (treeRefreshQueued) {
                    treeRefreshQueued = false
                    refreshTree()
                }
            }
        }
    } finally {
        if (!started) {
            // 同一条排空规则，只是从「block 的 finally」搬到了「派发的 finally」。
            treeRefreshInFlight = false
            if (treeRefreshQueued) {
                treeRefreshQueued = false
                refreshTree()
            }
        }
    }
}

/**
 * The raw entry log, for the tree screen's 条目 tab — read from the **session
 * file**, streamed, and sanitised.
 *
 * This was the last whole-session `get_entries` in the app, and it was the one
 * that needed the framer's record cap raised to survive a session with pictures
 * in it. It does not, now: [SessionFileReader.readEntries] walks the file line by
 * line and reduces each entry to the small part this screen reads (identity,
 * `type`, the printed fields, and a bounded text preview), so a session whose
 * file is 40 MB of inline images produces an entry list of a few hundred
 * kilobytes and never holds an image in memory.
 *
 * That is also why this is **not** the transcript's window: the tab is a list of
 * the whole session (that is what it is for — including the `label`,
 * `session_info` and `custom` entries the reducer ignores), so a window of it
 * would present a partial log as the whole one. All of it is read; none of the
 * bulk is kept.
 *
 * `get_entries` remains the fallback for the case the file cannot answer — a
 * session pi holds in memory before it has written a header — and it is
 * deliberately reached only then. When even that is unreadable the screen says so
 * through [fail] instead of showing an empty log, because an empty log and an
 * unreadable one look identical and only one of them is the truth.
 */
internal fun PiSessionViewModel.refreshEntriesImpl() {
    call(tr("读取会话条目", "Load session entries"), NoEngine.Quiet) {
        val file = hostSessionFile(_state.value.meta.sessionFile)
        if (file == null) {
            refreshEntriesFromHost()
            return@call
        }
        val parsed = withContext(Dispatchers.IO) {
            val out = ArrayList<SessionEntry>()
            val complete = SessionFileReader.readEntries(file) { raw ->
                out += parseSessionEntry(raw)
            }
            if (complete) out else null
        }
        if (parsed == null) {
            refreshEntriesFromHost()
            return@call
        }
        _state.update { s -> s.copy(entries = parsed) }
    }
}

/** `get_entries` for the entry log — see [refreshEntries] for when this is used. */
internal fun PiSessionViewModel.refreshEntriesFromHost() {
    call(tr("读取会话条目", "Load session entries"), NoEngine.Quiet) { api ->
        val entries = api.getEntries().entries
        _state.update { s -> s.copy(entries = entries) }
    }
}

/** `get_fork_messages` — the user messages pi will let a fork start from. */
internal fun PiSessionViewModel.refreshForkMessagesImpl() {
    call(tr("读取可分叉消息", "Load forkable messages")) { api ->
        val forkMessages = api.getForkMessages()
        _state.update { s -> s.copy(forkMessages = forkMessages) }
    }
}

