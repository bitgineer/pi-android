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
 * 错误卡的「重试」：把最后一条用户消息（文字和图片）原样再发一次。
 *
 * pi 的 SDK 没有「立刻重试」——`session.retry` 只管自动重试的开关和中止；它自己的自动重试
 * 内部是把出错的助手消息从上下文摘掉再 `agent.continue()`，那条路不对外。出错的助手消息
 * （stopReason=error）在发给模型前会被 pi-ai 的 transformMessages 丢掉，所以重发同一句
 * 提示，模型看到的上下文和第一次是一致的；代价是会话里多一条重复的用户消息。
 */
internal fun PiSessionViewModel.retryLastPromptImpl() {
    val last = _state.value.transcript.lastOrNull { it is UserMessage } as? UserMessage
        ?: return pushNotice(tr("没有可以重发的上一条消息。", "No previous message to resend."), Notice.Tone.Warning)
    send(last.text, last.images)
}

/** 把引用块接在输入框草稿后面（和扩展的 `pasteToEditor` 同一条通道）。 */
internal fun PiSessionViewModel.quoteIntoComposerImpl(text: String) {
    composerFillSeq += 1
    _state.update { s -> s.copy(composerFill = ComposerFill(composerFillSeq, text, append = true)) }
}

/** 「从这里继续」：把叶子移到这条消息，不做摘要（要摘要走会话树页）。 */
internal fun PiSessionViewModel.continueFromMessageImpl(item: TranscriptItem) =
    resolveEntryThen(item, tr("从这里继续", "Continue from here")) { navigateTo(it, BranchSummaryChoice.NoSummary) }

internal fun PiSessionViewModel.labelMessageImpl(item: TranscriptItem, label: String?) =
    resolveEntryThen(item, tr("加标签", "Add label")) { setEntryLabel(it, label) }

internal fun PiSessionViewModel.hideMessageFromContextImpl(item: TranscriptItem) =
    resolveEntryThen(item, tr("从上下文隐藏", "Hide from context")) { hideEntryFromContext(it) }

internal fun PiSessionViewModel.sendImpl(text: String, images: List<PiImage> = emptyList()) {
    val trimmed = text.trim()
    if (trimmed.isEmpty() && images.isEmpty()) return
    // No engine yet: hold the call instead of dropping it ([pendingPrompts]).
    if (parkUntilAttached { send(text, images) }) return
    val engine = session ?: return
    // **Compacting: the one window in which `prompt` is not an option.** pi
    // throws there — `Cannot submit a prompt while compaction is in progress.
    // Wait for compaction to finish and retry.` (`core/agent-session.js:1619`,
    // checked after the extension-command branch at `:1611` and before the
    // streaming branch). The bare `steer`/`follow_up` commands have no such
    // check: they go through `_queueUserInput` (`:1722-1740`), which runs the
    // extension `input` handlers and the skill/template expansion and then
    // pushes the text onto pi's own `_steeringMessages`/`_followUpMessages`. So
    // during a compaction the message is **queued by pi** (visible in the
    // pending row, which reads `queue_update`), the submission does not fail,
    // and the app needs no local hold-and-flush of its own.
    //
    // Worst case if this flag is ever stale-true: the text lands in pi's
    // steering queue and is delivered at the next agent step. Slower, not lost,
    // not an error — which is why the trade is worth taking. (The flag is
    // reconciled from `get_state` in [refreshState], so a dropped
    // `compaction_end` heals at the next attach or settle.)
    //
    // No echo here: this path *always* queues, so the row belongs to pi's
    // delivery, not to this submission (see `PiEngineSession.prompt`). The
    // pending row is what shows the message in the meantime.
    if (_state.value.meta.compacting) {
        engine.fire("session.steer", app.pi.host.sendArgs(trimmed, images))
        syncTranscript(engine, engine.publication.value)
        // pi answers this window with its own status line — `Queued message for
        // after compaction` (`interactive-mode.js:3916`, in
        // `queueCompactionMessage`). The pending row will show the text too once
        // pi's `queue_update` lands (`core/agent-session.js:1767`); the notice is
        // what says *why* it is waiting, which the row does not.
        pushNotice(tr("已排队，压缩结束后投递", "Queued; will deliver after compaction"), Notice.Tone.Info)
        return
    }
    // Otherwise: one entry point, two delivery choices — pi's own shape. Its TUI
    // submits every non-built-in message through `session.prompt(text, {
    // streamingBehavior: "steer" })` while a turn is running
    // (`interactive-mode.js:2717-2723`, the call itself at `:2720`) and through
    // an ordinary submit when the agent is idle (`:2726-2734`).
    //
    // What `prompt` adds over the bare `steer` command: pi's own pre-flight —
    // the compaction check above, the model/credential validation and the rest
    // of `prompt`'s checks — and it is the path pi's TUI exercises, which is why
    // `docs/feature-gaps.md:96` recorded the old app as never sending
    // `streamingBehavior` on `prompt` ("used only through `follow_up`"). It is
    // **not** "the only path that runs the input handlers": `_queueUserInput`
    // runs those (`core/agent-session.js:1722-1740`) for the bare commands too.
    //
    // The echo is `PiEngineSession.prompt`'s own, and it is no longer done here:
    // it publishes the row *and* registers it in the reducer's pending-echo
    // queue, which is what makes pi's later `message_end(role="user")` a
    // confirmation instead of a second bubble (`protocol/.../Transcript.kt`
    // records the echo, `:1065-1068` matches it by text). Echoing here as well
    // would render the row twice and leave a stale pending echo behind — the same
    // failure the queue fix removes for queued messages.
    //
    // `streamingBehavior` now goes out **always**. pi reads it only inside its
    // `if (this.isStreaming)` branch (`core/agent-session.js:1635`) and ignores
    // it otherwise, falling through to an ordinary turn at `:1663`, so no state
    // makes sending it wrong. What the app's own flag still decides is only the
    // echo: `queued` says whether this message will wait in pi's queue rather
    // than be delivered now, which is precisely what official pi draws in its
    // pending area instead of the chat (`interactive-mode.js:3873-3889`).
    engine.prompt(
        message = trimmed,
        images = images,
        streamingBehavior = StreamingBehavior.Steer,
        queued = engine.transcript.streaming,
    )
    // Published by `prompt` only when it echoed; a queued message publishes when
    // pi confirms it instead.
    syncTranscript(engine, engine.publication.value)
}

/**
 * Invoke one palette command whose action is [ChatAction.Prompt].
 *
 * Always through `prompt`, **never** `steer`, even mid-turn: pi's
 * `_queueUserInput` calls `_throwIfExtensionCommand` first, so a `steer` or
 * `follow_up` carrying `/name` fails with an error instead of running the
 * command (`agent-session.ts:1390-1400`). `prompt` executes extension
 * commands immediately, "even during streaming" (`:1181-1190`), and expands
 * skill commands and prompt templates for the same text.
 */
internal fun PiSessionViewModel.runPromptCommandImpl(command: PiSlashCommand, args: String) {
    // Same hold as [send]: a palette command picked in the first second of a
    // launch is remembered, not swallowed.
    if (parkUntilAttached { runPromptCommand(command, args) }) return
    val engine = session ?: return
    val text = if (args.isBlank()) command.invocation else "${command.invocation} ${args.trim()}"
    if (command.source == PiCommandSource.Extension) {
        // pi answers an extension command inside its own process and emits no
        // user message at all: `prompt()` calls `_tryExecuteExtensionCommand`
        // and returns on success (`agent-session.ts:1181-1190`, `:1331-1356`).
        // pi's TUI therefore shows only what the handler sends — usually a
        // `pi.sendMessage(...)`, which this app already renders from the
        // `role: "custom"` event. Echoing here would leave a bubble pi never
        // confirms, and that unconfirmed row would then be mistaken for the
        // confirmation of a later message.
        //
        // `send`, not `prompt`: only `PiEngineSession.prompt` echoes, and this
        // is the one `/` path that must not.
        engine.fire("session.prompt", app.pi.host.sendArgs(text, emptyList()))
    } else {
        // Templates and skills are expanded inside pi into a real user message
        // (`core/agent-session.js:1631-1632`), so the optimistic echo is confirmed
        // by that event and replaced by pi's own projection of it.
        //
        // Mid-turn the submission needs pi's `streamingBehavior`, exactly as
        // pi's own TUI sends it (`interactive-mode.js:2717-2723`, the call at
        // `:2720`: `session.prompt(text, { streamingBehavior: "steer" })` for
        // every non-built-in submit while streaming). Without it pi rejects the
        // `prompt` outright — "Agent is already processing. Specify
        // streamingBehavior ('steer' or 'followUp') to queue the message"
        // (`core/agent-session.js:1637`) — so selecting a template or a skill
        // from the palette during a turn raised that error instead of queueing,
        // while the same selection works in pi's TUI. `steer` is pi's own choice
        // for Enter; the follow-up gesture is separate and still goes through
        // [sendFollowUp].
        //
        // `queued` is this app's belief, and it gates the echo only: a palette
        // skill or template picked mid-turn waits in pi's queue like any other
        // mid-turn message, so it belongs in the pending row until pi delivers it.
        engine.prompt(
            message = text,
            streamingBehavior = StreamingBehavior.Steer,
            queued = engine.transcript.streaming,
        )
    }
    syncTranscript(engine, engine.publication.value)
}

/**
 * `follow_up` — pi's `alt+enter` (`interactive-mode.js:3653-3682`).
 *
 * The delivery choice *is* the difference between the two queueing commands:
 * `steer` lands after this turn's tool calls (`_queueSteer`,
 * `core/agent-session.js:1765`), `follow_up` only once the agent would otherwise
 * stop (`_queueFollowUp`, `:1781`), and `set_follow_up_mode` configures the
 * second one. pi's TUI queues a follow-up only while the agent is streaming
 * (`interactive-mode.js:3671-3677`); when it is idle alt+enter is an ordinary
 * submit (`:3679-3682`), so the composer offers this only while streaming and
 * [send] handles the idle case.
 *
 * [images] travels the whole way because pi's follow-up carries them: the
 * TUI hands its editor attachments to `session.prompt(text, {
 * streamingBehavior: "followUp" })` (`interactive-mode.js:3674`), which
 * reaches `_queueFollowUp(expandedText, currentImages)`
 * (`core/agent-session.js:1639-1642`). F21's investigation in
 * `docs/gap-disposition.md` §10 found that the wire command already had the
 * parameter and this signature did not, so the 后续 chip silently dropped an
 * attachment the user had added — a visible action with no effect, the same
 * class of bug F19 removed elsewhere.
 */
internal fun PiSessionViewModel.sendFollowUpImpl(text: String, images: List<PiImage> = emptyList()) {
    if (parkUntilAttached { sendFollowUp(text, images) }) return
    val engine = session ?: return
    val trimmed = text.trim()
    if (trimmed.isEmpty() && images.isEmpty()) return
    // Compacting: [send] documents the window — pi's `prompt` throws
    // (`core/agent-session.js:1619`) and the bare `follow_up` command queues the
    // text instead (`_queueUserInput`, `:1722-1740`, no compaction check). Same
    // trade, same worst case. No echo, for the same reason as [send].
    if (_state.value.meta.compacting) {
        engine.fire("session.followUp", app.pi.host.sendArgs(trimmed, images))
        syncTranscript(engine, engine.publication.value)
        // Same status line as [send]'s compaction branch, and pi's own wording
        // for it (`interactive-mode.js:3916`).
        pushNotice(tr("已排队，压缩结束后投递", "Queued; will deliver after compaction"), Notice.Tone.Info)
        return
    }
    // pi's `alt+enter` is the *same* submit with the other delivery choice:
    // `session.prompt(text, { streamingBehavior: "followUp" })`
    // (`interactive-mode.js:3671-3677`), not the bare `follow_up` command — see
    // [send] for what the command form gives up (pi's pre-flight checks). The
    // echo is `PiEngineSession.prompt`'s, for the same single-render reason.
    //
    // `streamingBehavior` goes out always: it is what pi consults *if* it is
    // streaming (`core/agent-session.js:1635`), and it is ignored otherwise, so
    // with the agent idle alt+enter still becomes an ordinary submit — pi's own
    // `:3679-3682` behavior — without this app having to guess. `queued` carries
    // this app's guess separately, because only the echo depends on it: a
    // follow-up that pi queues must not be drawn in the transcript, since
    // official draws it in the pending area (`interactive-mode.js:3873-3889`) and
    // adds the chat row when it is delivered.
    engine.prompt(
        message = trimmed,
        images = images,
        streamingBehavior = StreamingBehavior.FollowUp,
        queued = engine.transcript.streaming,
    )
    syncTranscript(engine, engine.publication.value)
}

/** pi's Escape: abort, and hand the queued text back so the composer can restore it. */
internal fun PiSessionViewModel.stopImpl(onRestored: (List<String>) -> Unit = {}) {
    val engine = session ?: return
    viewModelScope.launch {
        val restored = runSuspendCatching { engine.stopAndDrainQueue() }.getOrDefault(emptyList())
        syncTranscript(engine, engine.publication.value)
        // viewModelScope already runs on the main dispatcher, so this is
        // called from the UI thread without needing Dispatchers.Main.
        onRestored(restored)
    }
}

/**
 * pi's `app.message.dequeue` (`alt+up`): take the queued messages back out of
 * pi and hand them to the composer **without aborting the turn**
 * (`interactive-mode.js:3684-3693` — `handleDequeue`, wired to the keybinding at
 * `:2463` — → `restoreQueuedMessagesToEditor()` with no options,
 * `:3891-3910`).
 *
 * The difference from [stop] is exactly the missing `abort`, and it is pi's
 * whole point of the action: the current turn keeps running, only the queue
 * moves back into the editor. `clear_queue` is all-or-nothing
 * (`rpc-types.d.ts:35`), so "one message at a time" is not on offer here — nor in
 * pi, whose pending-messages list is read-only and whose hint restores them all.
 *
 * Both answers are reported, matching pi's own two status lines: an empty one is
 * `No queued messages to restore` (`interactive-mode.js:3687`) and it is the only
 * signal that the dequeue raced the turn's own consumption of the queue; a
 * non-empty one is `Restored N queued messages to editor` (`:3690`), which this
 * app was missing entirely — the text reappeared in the composer with nothing
 * saying that it had come *back* rather than been typed.
 */
internal fun PiSessionViewModel.restoreQueueImpl(onRestored: (List<String>) -> Unit = {}) {
    val engine = session ?: return
    viewModelScope.launch {
        val restored = runSuspendCatching { engine.drainQueue() }.getOrDefault(emptyList())
        syncTranscript(engine, engine.publication.value)
        if (restored.isEmpty()) {
            pushNotice(tr("队列里没有待收回的消息", "No queued messages to restore"), Notice.Tone.Warning)
        } else {
            pushNotice(tr("已收回 ${restored.size} 条排队消息到输入框", "Restored ${restored.size} queued message(s) to composer"), Notice.Tone.Info)
        }
        onRestored(restored)
    }
}

/**
 * `set_thinking_level`.
 *
 * pi clamps to what the model supports and only emits
 * `thinking_level_changed` when the level actually changes
 * (`agent-session.ts` `setThinkingLevel`), so the state update is left to that
 * event rather than written optimistically here — a level the model cannot
 * use would otherwise be displayed as if it had taken effect.
 */
internal fun PiSessionViewModel.setThinkingLevelImpl(level: String, persist: Boolean = false) {
    call(tr("切换思考等级", "Change thinking level")) { api ->
        api.setThinkingLevel(level, persist)
        val applied = session?.commands?.stateStore?.state?.value?.thinkingLevel?.takeIf { it.isNotBlank() } ?: level
        _state.update { s -> s.copy(meta = s.meta.copy(thinkingLevel = applied)) }
    }
}

/** `cycle_thinking_level`. `null` is pi's documented answer. */
internal fun PiSessionViewModel.cycleThinkingLevelImpl() {
    call(tr("切换思考等级", "Change thinking level")) { api ->
        val result = api.cycleThinkingLevel()
        if (result == null) {
            pushNotice(tr("当前模型不支持思考等级", "Current model does not support thinking levels"), Notice.Tone.Warning)
            return@call
        }
        val level = result.level
        if (!level.isNullOrBlank()) {
            _state.update { s -> s.copy(
                meta = s.meta.copy(thinkingLevel = level),
            ) }
        }
    }
}

/**
 * `model.cycle`：按作用域顺序切到下一个模型（pi 的 Ctrl+P）。
 * 只有一个可选模型时宿主答 null，给一句提示而不是静默。
 * 宿主应答已附带最新 `withState`（含新模型的 `availableThinkingLevels` 与 `contextUsage`），无需补发 `snapshot`/`stats`。
 */
internal fun PiSessionViewModel.cycleModelImpl() {
    call(tr("切换模型", "Switch model")) { api ->
        val result = api.cycleModel()
        val model = result?.model
        if (model == null) {
            pushNotice(tr("没有其他可切换的模型", "No other models available to cycle"), Notice.Tone.Warning)
            return@call
        }
        _state.update { s -> s.copy(meta = s.meta.copy(model = model)) }
        applyLatestHostState()
    }
}

internal fun PiSessionViewModel.seedModelPickerImpl(text: String) {
    _modelPickerSeed.value = text
}

/**
 * `/model <引用>`（官方 `handleModelCommand`）：精确匹配就直接切（只改本会话，`persist:false`），
 * 否则打开选择器并预填 [term]。[openPicker] 在没有精确匹配时回到界面去开弹层。
 */
internal fun PiSessionViewModel.runModelCommandImpl(term: String, openPicker: () -> Unit) {
    call(tr("切换模型", "Switch model")) { api ->
        val ref = api.resolveModel(term)
        if (ref == null) {
            _modelPickerSeed.value = term
            openPicker()
            return@call
        }
        val applied = api.setModel(ref.first, ref.second)
        _state.update { s -> s.copy(meta = s.meta.copy(model = applied)) }
        applyLatestHostState()
    }
}

/** `set_model`. pi answers with the model it actually switched to + embedded `withState` snapshot. */
internal fun PiSessionViewModel.setModelImpl(model: PiResponses.ModelInfo, persist: Boolean = false) {
    val provider = model.provider
    if (provider.isNullOrBlank()) {
        fail(tr("该模型没有 provider，pi 无法按 provider/id 定位它", "Model has no provider and cannot be resolved by provider/id"))
        return
    }
    call(tr("切换模型", "Switch model")) { api ->
        val applied = api.setModel(provider, model.id, persist = persist)
        _state.update { s -> s.copy(meta = s.meta.copy(model = applied)) }
        applyLatestHostState()
    }
}

/** 立刻折叠 `withState` 刚写进 `stateStore` 的快照（新模型思考档位 + 上下文窗口），省去额外 RPC 往返。 */
internal fun PiSessionViewModel.applyLatestHostState() {
    val hostState = session?.commands?.stateStore?.state?.value ?: return
    hostState.toSessionState()?.let { remote ->
        applySessionState(remote, hostState.availableThinkingLevels, hostState)
    }
    _state.update { s ->
        s.copy(stats = hostState.toSessionStats(previousToolResults = s.stats?.toolResults ?: 0))
    }
}

/**
 * `set_steering_mode` / `set_follow_up_mode`.
 *
 * Both persist to pi's own settings (`settings-manager.ts:758-774`), and
 * `get_state` is the only readback — so the mirror is updated with the value
 * this app just sent, and the next `get_state` corrects it if pi disagreed.
 */
internal fun PiSessionViewModel.setSteeringModeImpl(mode: QueueMode) {
    call(tr("设置引导模式", "Set steering mode")) { api ->
        api.setSteeringMode(mode)
        _state.update { s -> s.copy(meta = s.meta.copy(steeringMode = mode)) }
    }
}

internal fun PiSessionViewModel.setFollowUpModeImpl(mode: QueueMode) {
    call(tr("设置后续模式", "Set follow-up mode")) { api ->
        api.setFollowUpMode(mode)
        _state.update { s -> s.copy(meta = s.meta.copy(followUpMode = mode)) }
    }
}

/**
 * `compact`. pi first aborts any in-flight turn and then runs a full
 * summarization call, so it is one of the few commands with a slow timeout and
 * a progress label the user can see.
 */
internal fun PiSessionViewModel.compactImpl(customInstructions: String? = null) {
    call(tr("压缩上下文", "Compact context")) { api ->
        val result = try {
            api.compact(customInstructions?.takeIf { it.isNotBlank() })
        } catch (error: HostCommandException) {
            // pi 用英文原文说明「没什么可压」的两种情形
            // (`core/agent-session.ts:1985-1992`)，原样弹出来就是中文界面里的一句
            // 英文。只映射这两条**已知**原因，其余 reason 一字不改地透出：这里不是
            // 一个把 pi 的话吞掉的翻译层，用户拿它去搜/去报错仍然要对得上。
            throw HostCommandException(error.command, compactReasonInChinese(error.reason))
        }
        val before = result.tokensBefore
        val after = result.estimatedTokensAfter
        val detail = if (before != null && after != null) "（$before → $after tokens）" else ""
        pushNotice(tr("上下文已压缩$detail", "Context compacted$detail"), Notice.Tone.Info)
    }
}

internal fun PiSessionViewModel.setAutoCompactionImpl(enabled: Boolean) {
    call(tr("设置自动压缩", "Set auto-compaction")) { api ->
        api.setAutoCompaction(enabled)
        _state.update { s -> s.copy(meta = s.meta.copy(autoCompaction = enabled)) }
    }
}

internal fun PiSessionViewModel.setAutoRetryImpl(enabled: Boolean) {
    call(tr("设置自动重试", "Set auto-retry")) { api ->
        api.setAutoRetry(enabled)
        _state.update { s -> s.copy(meta = s.meta.copy(autoRetry = enabled)) }
    }
}

/** `abort_retry` — cancel the pending retry delay and stop retrying. */
internal fun PiSessionViewModel.abortRetryImpl() {
    call(tr("取消重试", "Cancel retry")) { it.abortRetry() }
}

/**
 * pi's `!` / `!!` composer mode (`interactive-mode.ts:3106-3116`: `!` runs the
 * command, `!!` additionally keeps the output out of the model's context).
 *
 * One command at a time, as in pi: a second run while one is in flight is
 * refused instead of interleaving two commands in one panel. The output joins
 * the model's context on the next prompt unless [excludeFromContext]
 * (`agent-session.ts` `executeBash` → `recordBashResult`).
 */
internal fun PiSessionViewModel.runBashImpl(command: String, excludeFromContext: Boolean) {
    val trimmed = command.trim()
    if (trimmed.isEmpty()) return
    if (_state.value.bash?.running == true) {
        pushNotice(tr("已有 bash 命令在运行，先停止再执行新的命令", "A bash command is already running; stop it before running another"), Notice.Tone.Warning)
        return
    }
    bashStream.setLength(0)
    lastBashPublishAt = 0L
    bashStreamTrimmed = false
    _state.update { s -> s.copy(
        bash = BashRun(command = trimmed, excludeFromContext = excludeFromContext),
    ) }
    call(tr("执行命令", "Run command")) { api ->
        val result = api.bash(trimmed, excludeFromContext = excludeFromContext.takeIf { it })
        _state.update { s -> s.copy(
            bash = BashRun(
                command = trimmed,
                excludeFromContext = excludeFromContext,
                // The response repeats the whole output, so it replaces the
                // accumulated deltas rather than appending to them.
                output = result.output,
                running = false,
                exitCode = result.exitCode,
                cancelled = result.cancelled,
                truncated = result.truncated,
                fullOutputPath = result.fullOutputPath,
                fullOutputError = result.fullOutputError,
            ),
        ) }
    }
}

internal fun PiSessionViewModel.abortBashImpl() {
    call(tr("停止命令", "Stop command")) { it.abortBash() }
}

internal fun PiSessionViewModel.dismissBashImpl() {
    // The panel is gone, so its accumulation has no reader. Dropping it here is what
    // keeps a dismissed 50 MiB output from sitting in the heap until the next run.
    bashStream.setLength(0)
    lastBashPublishAt = 0L
    bashStreamTrimmed = false
    _state.update { s -> s.copy(bash = null) }
}

