package app.pi.ui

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
/**
 * Owns the engine for the life of the UI and projects it into renderable state.
 *
 * The app has no "connect" concept and no connection UI: opening the app starts
 * the local engine. Booting is multi-stage —
 * unpack the runtime the first time, verify it can execute, then spawn pi — and
 * each stage is surfaced rather than hidden behind a spinner, because the first
 * one takes tens of seconds and the second one can legitimately fail.
 *
 * Note what this class does **not** do: it never re-derives conversation state.
 * pi owns the session; the transcript here is a projection, and re-attaching
 * replays pi's own records from `get_entries`. Every RPC call goes through
 * [HostEngineApi] — the typed façade over pi's command surface — so a command pi
 * can answer is never a hand-built `JsonObject` here.
 *
 * It *is* the owner of the extension UI protocol, because that protocol is a
 * request/response conversation on the same stream and needs one authority for
 * "which request is still answerable" — see [onExtensionUi].
 */
class PiSessionViewModel(app: Application) : AndroidViewModel(app) {

    /**
     * The `@` mention candidates for one open token.
     *
     * [query] is the prefix they answer, kept so the composer can tell a list that
     * belongs to what is on screen right now from the previous keystroke's answer
     * arriving late. Empty [items] is a real answer (fd matched nothing, or there is
     * no fd) and the composer shows no list for it, exactly as pi's autocomplete
     * does not appear when it has no suggestions
     * (`packages/tui/src/autocomplete.ts:305`).
     */
    /** 命令参数补全的一次应答：对 [command] 的 [prefix] 给出的候选（`catalog.commandCompletions`）。 */
    data class ArgCompletions(
        val command: String,
        val prefix: String,
        val items: List<PiResponses.CommandCompletion>,
    )

    /** 扩展 `addAutocompleteProvider` 补全链的一次应答。 */
    data class ExtensionCompletions(
        val draft: String,
        val cursorOffset: Int,
        val prefix: String,
        val items: List<app.pi.host.HostCommands.ExtensionCompletion>,
    )

    data class MentionList(
        val query: String,
        val items: List<PiFileMentions.Item>,
    )

    /**
     * Live facts about the session, mirrored from pi.
     *
     * Everything here is read back from the SDK host (`session.open` / `state`
     * snapshots, `session.thinkingLevels`, `session.stats`) rather than tracked
     * optimistically.
     *
     * [thinkingLevel] is likewise not written optimistically:
     * `set_thinking_level` clamps to the model's supported set and only emits
     * `thinking_level_changed` when the value actually changes
     * (`agent-session.ts` `setThinkingLevel`), so that event is the truth.
     */
    data class EngineMeta(
        val model: PiResponses.ModelInfo? = null,
        /** pi's own default (`core/defaults.ts:3`), until the first `get_state` lands. */
        val thinkingLevel: String = "medium",
        /** `get_available_thinking_levels`; the set is derived from the model. */
        val thinkingLevels: List<String> = emptyList(),
        val steeringMode: QueueMode = QueueMode.OneAtATime,
        val followUpMode: QueueMode = QueueMode.OneAtATime,
        val autoCompaction: Boolean = false,
        val autoRetry: Boolean = true,
        val sessionName: String? = null,
        val sessionId: String? = null,
        val sessionFile: String? = null,
        val messageCount: Int = 0,
        /**
         * pi is compacting the context right now.
         *
         * This flag exists because of one hard behaviour in pi: `session.prompt()`
         * **throws** while a compaction is in progress —
         * `Cannot submit a prompt while compaction is in progress…`
         * (`core/agent-session.ts:1192-1196`) — so a message sent in that window
         * must not go through `prompt` at all (see [send]). It is tracked from the
         * two events and reconciled against `get_state`, because the event channel
         * is documented to drop events under load (`docs/hang-and-crash-review.md`
         * B6): a missed `compaction_end` would otherwise leave this true forever.
         */
        val compacting: Boolean = false,
        /** pi 正在执行自动退避重试（`state.isRetrying`）。 */
        val retrying: Boolean = false,
        /** 当前重试次数（`state.retryAttempt`）。 */
        val retryAttempt: Int = 0,
        /** 宿主当前是否有 `!` bash 命令在跑（`state.isBashRunning`）。 */
        val bashRunning: Boolean = false,
        /** 已配置的模型轮换范围数量（`state.scopedModelCount`）。 */
        val scopedModelCount: Int = 0,
        /** 自动路由命中的实际模型（`provider/id`），未触发路由或与主模型一致时为空。 */
        val routedModel: String? = null,
        /** 当前模型是否支持思考深度（直连官方 SDK `session.supportsThinking()`）。 */
        val supportsThinking: Boolean = false,
    )

    data class UiState(
        val boot: Boot = Boot.Idle,
        val engine: PiEngineSession.EngineState? = null,
        val transcript: List<TranscriptItem> = emptyList(),
        val revision: Int = 0,
        val streaming: Boolean = false,
        /**
         * 所有「已运行 N 秒」读数共用的那个粗时钟；转写里没有 pending 的行时为 null。
         *
         * **为什么必须由这里发布，而不是在组合里现读。** 工具卡的耗时原来是在组合时算的
         * （`ShellBlock`：`System.currentTimeMillis() - item.ts`），于是那个数字是「这一行
         * 上一次重组是什么时候」的函数。安静跑着的命令既没有流式文本也没有输出块推过来，
         * 没人重组它，读数就冻在那儿，直到点一下卡或切屏逼出一次新组合才跳一下。时钟得
         * **被推**，不能被读。
         *
         * **为什么是 1 秒。** 读数用的是 pi 自己的写法（`ToolOutputParse.formatDuration`：
         * `0.9s` / `1m 30s`），而 pi 的 bash 渲染器就是**每秒刷一次**同一个读数
         * （`renderers/bash.ts:122`）。跟它同拍最省：更密的心跳只会为同一个数字多重组几次。
         *
         * null 是**空闲**态，也是消费者的回退契约：为 null 时没有任何东西在滴答（见
         * ViewModel 里的发布者），消费者保持自己原来的行为，而不是编一个读数出来。
         */
        val nowMs: Long? = null,
        val queueSteering: Int = 0,
        val queueFollowUp: Int = 0,
        /**
         * The queued messages themselves, in pi's own order, as `queue_update`
         * reported them.
         *
         * pi sends the text, not just a count — `queue_update` is
         * `{type, steering: string[], followUp: string[]}`
         * (`core/agent-session.js:655`, emitted at `:1767` on a steer enqueue, `:1783`
         * on a follow-up, `:1920` on `clearQueue`) and RPC forwards the whole event
         * verbatim (`modes/rpc/rpc-mode.js:265-270`; `modes/json-event.js:17-19` only
         * rewrites `message_update`). The app used to keep `.size` alone, which made
         * the two counts below the only trace of a queue whose *content* the user
         * cannot otherwise see — a queued message is deliberately not in the
         * transcript until pi delivers it (see `PiEngineSession.prompt`), and
         * official pi prints the text (`interactive-mode.js:3879` `Steering: …`,
         * `:3883` `Follow-up: …`).
         *
         * The counts are kept beside them because the engine line reads them on its
         * own ([engineLabel]) and a count is the honest reading of "is anything
         * waiting"; the lists are what the pending row draws.
         */
        val queueSteeringTexts: List<String> = emptyList(),
        val queueFollowUpTexts: List<String> = emptyList(),
        val lastError: String? = null,
        /**
         * The blocking `extension_ui_request` on screen right now — the head of
         * the ViewModel's FIFO queue. Null when nothing is pending.
         */
        val extensionDialog: ExtensionDialog? = null,
        /** Requests waiting behind [extensionDialog], in arrival order. */
        val extensionDialogBacklog: Int = 0,
        /** `setStatus` entries, oldest key first. */
        /** 扩展 UI 的全部状态（状态行、小组件、header/footer、custom 表面、工作中提示……），来自宿主 `ui.*` 事件。 */
        val ext: ExtUiState = ExtUiState(),
        /** 被扩展接管渲染的内置工具名集合（来自宿主 `state.extensions.overriddenNativeTools`）。 */
        val overriddenNativeTools: Set<String> = emptySet(),
        /** `setWidget` panels. Empty lines cleared the key, so none here are empty. */
        /** `setTitle`: the name pi wants this session shown under. */
        val windowTitle: String? = null,
        /** A `set_editor_text` waiting to be applied to the composer, then cleared. */
        val composerFill: ComposerFill? = null,
        /** Snackbar queue for `notify` and `extension_error`, oldest first. */
        val notices: List<ExtensionNotice> = emptyList(),

        // -------------------------------------------------------- session facts
        /** Model, thinking level, queue modes, session identity — see [EngineMeta]. */
        val meta: EngineMeta = EngineMeta(),
        /** `get_available_models`, loaded when the model picker opens. */
        val models: List<PiResponses.ModelInfo> = emptyList(),
        /**
         * The `/` palette: pi's built-ins plus `get_commands`. Empty until the
         * first load — an empty palette is ambiguous, hence [commandsLoaded].
         */
        val commands: List<PiSlashCommand> = emptyList(),
        val commandsLoaded: Boolean = false,
        /** `pi.registerShortcut(...)` registered by extensions — surfaced in the Extension Hub, not the `/` command palette. */
        val extensionShortcuts: List<PiResponses.ExtensionShortcut> = emptyList(),
        /** `get_session_stats`, loaded when the stats sheet opens. */
        val stats: PiResponses.SessionStats? = null,
        /** `get_tree` — branches, for the session tree overlay. */
        val tree: PiResponses.TreePage? = null,
        /** Last error from `refreshTree()`, shown with a retry button instead of an infinite spinner. */
        val treeError: String? = null,
        /** 分支跳转或会话替换后自增，让对话页清空旧锚点并重新触底到新分支末尾。 */
        val transcriptResetSeq: Long = 0L,
        /** `get_entries` — the append-only entry log, for the same overlay. */
        val entries: List<SessionEntry> = emptyList(),
        /**
         * How much of the session's history the transcript currently holds.
         *
         * Null means "the transcript was not built from the session file" (no
         * session yet, or a `get_entries` replay in flight), which the UI reads as
         * "no earlier history to fetch" rather than as an error. See [HistoryCursor].
         */
        val history: HistoryCursor? = null,
        /** `get_fork_messages` — user messages a fork can start from. */
        val forkMessages: List<PiResponses.ForkMessage> = emptyList(),
        /** The running or last `bash` command, if any. */
        val bash: BashRun? = null,
        /** The `@` mention list for the token in the composer, if one is open. */
        val mentions: MentionList? = null,
        val argCompletions: ArgCompletions? = null,
        /** 扩展通过 `ctx.ui.addAutocompleteProvider` 返回的补全候选。 */
        val extCompletions: ExtensionCompletions? = null,
        /** Label of the long RPC call in flight, for a progress line. */
        val busy: String? = null,
        /**
         * The `/export` that just finished, until the user dismisses it or the
         * session changes. See [ExportedSession] for why the app keeps it: the file
         * is the deliverable and it lives where no other app can open it.
         */
        val exported: ExportedSession? = null,
        /** Set by the ViewModel, consumed by `PiRoot`. */
        val navRequest: NavRequest? = null,
        /**
         * [navRequest] 的序号 —— "这一条请求"的身份。`PiRoot` 拿它去
         * [PiSessionViewModel.claimNav] 领处理权：只处理**新的**请求，`0` 表示没有请求。
         */
        val navSeq: Long = 0,
        /**
         * pi's latest provider-reported usage, straight off the reducer
         * (`TranscriptReducer.lastUsage`, fed by `message_update.usage` and
         * `message_end.message.usage`). F10: every one of those payloads was
         * parsed and then dropped.
         *
         * **It is the last message's figure, not the turn's** — pi's cache-hit rate
         * is defined on one message (`components/footer.ts:94-100`:
         * `cacheRead ÷ (input + cacheRead + cacheWrite)`), so a reader that wants
         * 命中率 wants this field, and a reader that wants "what did this turn cost"
         * wants [turnUsage] instead.
         */
        val lastUsage: app.pi.protocol.TokenUsage? = null,
        /**
         * **This turn's** usage: every assistant reply since the turn started, summed
         * (`TranscriptReducer.turnUsage` — read its KDoc for the definition, for why
         * only settled `message_end` figures are added, and for what it deliberately
         * leaves out).
         *
         * `null` when the turn reported no usage at all, or before any turn has run;
         * a reader hides its group rather than printing zeros.
         */
        val turnUsage: app.pi.protocol.TokenUsage? = null,
        /**
         * App-local UI preferences read from pi's settings documents. Seeded at
         * boot and refreshed whenever the settings stack writes a key that the
         * app itself consumes — see [onSettingWritten].
         */
        val prefs: UiPrefs = UiPrefs(),
        /**
         * Which workspace this session is in, and [WorkspaceState.revision] — the
         * draft-clearing signal the composer keys on. Seeded from
         * [WorkspaceStore] when the ViewModel is built, moved by
         * [switchWorkspace].
         */
        val workspace: WorkspaceState = WorkspaceState(),
        /** Pi 1.7.0+ 持久运行时诊断（`runtime.diagnostics` + `session.open.diagnostics`）。 */
        val runtimeDiagnostics: List<RuntimeDiagnostic> = emptyList(),
        /** `/bug` 问题报告是否正在生成（用于聊天页显示可取消状态条）。 */
        val bugReportRunning: Boolean = false,
    ) {
        /**
         * [nowMs] 的发布判据，全 App 只有这一处：转写里有没有一行工具调用还在等结果。
         *
         * **为什么是 `ToolStatus.Pending` 而不是 [streaming] 或 `bash.running`。** 它是
         * 「谁真的会去读这个时钟」的那个集合：一行工具卡是不是「运行中」只看它自己的
         * `status`（`toolStateOf`，`ui/blocks/ToolBlockChrome.kt:152-153`），而只有「运行中」
         * 的行会要一个走动的耗时（`ShellBlock`）。`streaming` 覆盖同一件事但**更宽**——
         * 它从 `agent_start` 一直真到 `agent_end`（`TranscriptReducer`），所以一段几分钟
         * 没有工具卡的纯文本回答也会命中了，而那时屏幕上没有任何读数在走。
         *
         * **安静跑着的 bash 掉不出去。** 一条命令的 `ToolCall` 行会一直停在 Pending，直到
         * `tool_execution_end` 把它翻成成功/失败（`protocol/.../Transcript.kt` →
         * `finalizeTool`，`:1685`）；`tool_execution_update` 的 200 ms 节流省掉的是**发布**，
         * 不是行的状态，而一条什么都不打印的命令更是一条发布都没有——这正是时钟必须按自己的
         * 节拍重新问这个问题、而不是等某次发布顺手把答案带过来的原因。
         *
         * `state.bash`（`BashRun.running`）故意**不在**判据里：它确实也 pending，但没有读者
         * 会为它读时钟——`BashRun` 没有开始时间戳（`ui/screens/ProjectScreen.kt:1571-1573`
         * 记着这件事），`BashPanel` 自己写着「没有耗时读数」（`ui/chat/BashPanel.kt:73`），
         * 收进来就是每秒白白发一次没人看的滴答。哪天 `BashRun` 有了时间戳，往这里加一项。
         *
         * 这一次 O(行数) 扫描的代价和 `syncTranscript` 为它的 `interrupted` 投影每次发布
         * 都要跑的那次判据是同一条（`:2659`），而且它跑在时钟自己的节拍上，不是每帧。
         */
        val hasPendingToolClock: Boolean
            get() {
                var seenUsers = 0
                for (i in transcript.lastIndex downTo 0) {
                    when (val item = transcript[i]) {
                        is ToolCall -> if (item.status == ToolStatus.Pending) return true
                        is UserMessage -> if (++seenUsers >= 2) return false
                        else -> Unit
                    }
                }
                return false
            }
    }

    internal val container: PiAppContainer =
        (app as? app.pi.PiApplication)?.container ?: PiAppContainer(app)
    internal val settingsRepo = container.settings
    internal val workspaceRepo = container.workspaces
    internal val sessionLibraryRepo = container.sessionLibrary
    internal val extensionRenderRepo = container.extensionRender
    internal val autocompleteRepo = container.autocomplete
    internal val navOverlayRepo = container.navigationOverlay
    internal val engineRuntimeRepo = container.engineRuntime
    internal val extensionUiRepo = container.extensionUi
    internal val host: PiEngineHost = container.engineHost
    internal var session: PiEngineSession? = null

    /** Guards concurrent backward SDK history page fetches on the same session. */
    internal var historyLoadJob: Job? = null

    /**
     * Prompts typed before an engine attached, replayed in order by [attach].
     *
     * `Boot.Idle` is the window between "the app is up" and "pi answered the first
     * `get_state`" — 1–2 s on this device, every launch. The chat page is fully
     * usable there (D31: the boot surface is drawn for `Boot.Working` and
     * `Boot.Failed` only), so the composer is live and Enter reaches [send] while
     * [session] is still `null`. The old code answered that with
     * `val engine = session ?: return` — **the message vanished, with no bubble and
     * no error**, the exact class of silent drop this round exists to remove. So the
     * call is remembered and replayed verbatim once a session exists; a boot that
     * fails leaves it parked until a retry succeeds.
     *
     * Only the paths a user can reach without an engine are held: [send], [sendFollowUp],
     * [runPromptCommand] and [newSession] (the last one is the 「我新建对话，点第一下新建不了，
     * 再点第二下」 defect — it used to go straight to `call`'s not-ready branch and never ran).
     * `stop`, `restoreQueue` and the rest are *about* a live engine and mean nothing without one.
     */
    internal val pendingPrompts = mutableListOf<() -> Unit>()

    /**
     * Park [action] unless this engine can actually execute it now; `true` when it was parked.
     *
     * **The predicate is [api], not `session`, and that difference is the 「新建会话点 1/2/3 次」
     * defect.** [api]'s own KDoc says it is "null exactly when there is no engine to talk to,
     * which is what every action below checks before doing anything" — [call], the only thing
     * that actually runs an action, does check it. This function checked `session` instead, so
     * the two asked *different questions*: `attach` sets both fields together, but engine death
     * clears them **in the opposite order** (`api = null` before `session = null`). A click
     * landing in that window was therefore **neither parked nor executed** — it fell through to
     * [call]'s not-ready branch and left one notice, which is precisely the user-visible shape
     * this mechanism was built for (「我新建对话，点第一下新建不了，再点第二下」). The old
     * predicate narrowed that window; this one closes it, because the field it asks about is
     * the field that decides.
     *
     * The closure re-enters the public function it came from, so the replay runs the
     * same checks (compaction window, streaming behavior, optimistic echo) as a live
     * call rather than a copy of them that could drift.
     */
    internal fun parkUntilAttached(action: () -> Unit): Boolean {
        if (api != null) return false
        pendingPrompts += action
        val current = _state.value
        if (!bootInFlight &&
            !engineTransition &&
            current.boot is Boot.Ready &&
            current.engine == PiEngineSession.EngineState.Stopped
        ) {
            boot()
        }
        return true
    }

    /**
     * The engine's last exit, captured at the instant the state collector sees it
     * die.
     *
     * Kept as a field and not read back off the session because the death branch
     * drops that session on purpose (a dead object must not be left where the UI can
     * talk to it). Without this capture the evidence is unreachable by the time
     * anything wants it — which is what made 设置 → 导出诊断报告 say the exit code was
     * "not recorded" for the one failure it exists to explain, and what left the
     * failure screen with an empty detail line while the user's only report was
     * `rpc: engine exited with code 1`.
     */
    internal var lastEngineExit: EngineDiagnostics?
        get() = engineRuntimeRepo.lastEngineExit
        set(value) { engineRuntimeRepo.lastEngineExit = value }

    /**
     * The typed façade over the live engine, rebuilt whenever an engine is
     * attached. Null exactly when there is no engine to talk to, which is what
     * every action below checks before doing anything.
     */
    internal var api: HostEngineApi? = null

    /**
     * The engine's own teardown, handed to the foreground service.
     *
     * The service cannot stop the engine itself: the process is a child of this app
     * process, spawned by [host], and the service has no reference to it. Until this
     * hook existed, the notification's 「停止」 walked
     * `PiEngineService.stopEngineAndSelf` → `PiEngineController.stop()`, which only
     * wrote an enum **no code ever read** — so it removed the notification, released
     * the wake lock and left pi running with nothing keeping its process alive.
     *
     * It runs on [teardownScope], not on the caller's thread: the caller is a service
     * callback on the main thread, and `PiEngineHost.shutdown` settles a running turn
     * (up to `SETTLE_TIMEOUT_MS`) before closing pi — the same ordering a restart
     * uses, because a closed stdin makes pi exit without writing the turn it is in
     * (`PiEngineSession.closeAfterSettling`).
     */
    private val stopEngineHook: () -> Unit = { teardownScope.launch { host.shutdown() } }

    init {
        extensionRenderRepo.bind(
            commands = { session?.commands },
            columns = { extensionRenderColumns() },
        )
        PiEngineController.registerStopHandler(stopEngineHook)
    }

    /**
     * True while [PiEngineHost.boot] or [restart] is replacing the engine.
     *
     * Only read and written on the main dispatcher (`viewModelScope`, the engine
     * state collector), which is why it is a plain field. It exists because "the
     * engine went away" and "we are deliberately putting a new one in its place" look
     * identical from the state collector's seat: both publish `Stopped` while
     * `session` still points at the engine being retired. Acting on the first
     * (stopping the service, resetting the resume marker) during a restart would
     * remove the foreground protection the *new* engine is about to need and can
     * silently switch the user's session — see [attach] and [restartEngine].
     */
    internal var engineTransition: Boolean
        get() = engineRuntimeRepo.engineTransition
        set(value) { engineRuntimeRepo.engineTransition = value }

    /**
     * 这条会话里已经替用户**静默重启**过几次引擎（见 [EngineCrashRecovery]）。
     *
     * 不清零会在一个长会话里把"三次抖动"误判成"引擎坏了"：只要引擎重新起来，这个
     * 计数就归零（[attach]），所以它数的是**连续**失败。用户从失败页点「重试」也走
     * [boot]，那条路上计数不归零没关系 —— 下一次起来时 [attach] 会清。
     */
    internal var autoEngineRestarts: Int
        get() = engineRuntimeRepo.autoEngineRestarts
        set(value) { engineRuntimeRepo.autoEngineRestarts = value }

    /**
     * 这条启动链上是否已经试过**不删数据的修复**（`ensureReady(repair = true)`）。
     *
     * 「重试」曾经对"树里少文件/坏文件"这一类失败完全无效：快路径只比戳记，戳记相符就
     * 立刻返回成功，于是点一百次也是同一个结果，用户只能点「重建运行时」——而它会删掉
     * guest 里装的一切。现在第一次重试走修复（重新解包、不 wipe），再失败回到普通重试，
     * 重建仍然只由用户显式点。
     */
    internal var provisioningRepairAttempted: Boolean
        get() = engineRuntimeRepo.provisioningRepairAttempted
        set(value) { engineRuntimeRepo.provisioningRepairAttempted = value }

    /**
     * pi's settings documents, addressed exactly as a desktop install has them.
     *
     * The engine host owns the path layout, so the store is built from it rather
     * than from a second guess at where things live. Reads merge the project
     * document over the global one the way pi does; writes land in whichever file
     * already carries the key, so a project override is not shadowed.
     *
     * **Rebuildable, not `by lazy`.** The project document is
     * `<workspace>/.pi/settings.json`, so the store is bound to a workspace, and a
     * workspace switch moves it. A `lazy` value would keep reading and writing the
     * *old* project's settings while the engine runs in the new workspace — the
     * exact split this batch exists to remove. [rebuildWorkspaceScopedCaches] drops
     * this field, and the next read builds a store bound to the new cwd. Between
     * switches the instance is stable, so a reader that holds it sees no churn.
     */
    val settingsStore: PiSettingsStore
        get() = settingsRepo.settingsStore(host.paths().agentDir, defaultWorkspace())

    fun settingsStoreForSettingsUi(): PiSettingsStore =
        settingsRepo.settingsStoreForUi(host.paths().agentDir, defaultWorkspace())

    internal val extensionArgsStore: ExtensionArgsStore
        get() = settingsRepo.extensionArgsStore()

    internal val sessionLibrary: SessionLibrary
        get() = sessionLibraryRepo.library { session?.commands }

    internal val mentionSource: PiMentionSource
        get() = autocompleteRepo.mentionSource()

    /**
     * 会话列表（官方 `/resume` 选择器）的整个状态。排序 / 成树 / 过滤 / 搜索都由宿主用官方实现算好
     * （`commands/sessionlist.mjs`），这里只存「现在是什么视图、手上是哪些行、读到哪了」。
     *
     * 对照 `session-selector.js`：
     *  - [rows] 与 [loading] 分开：加载中也先画已有的行（官方 `onProgress` 的部分结果、上次的缓存），
     *    读完无声替换 —— 已经有行可看时不盖一层转圈；
     *  - [loaded] / [loadTotal] 就是官方头部的 `Loading n/m`；
     *  - [failed] 只在这一次没读到**且手上没有可显示的行**时才让界面说「读不到」，不把「没读到」说成「没有会话」；
     *  - [queryError]：搜索语法错（坏正则）。官方此时列表为空，这里多带一句原因。
     */
    data class SessionListState(
        val query: SessionListQuery = SessionListQuery(),
        val showPath: Boolean = false,
        val rows: List<SessionSummary> = emptyList(),
        /** 当前范围内、过滤前的会话总数（空态要区分「一个都没有」与「被过滤光了」）。 */
        val total: Int = 0,
        val loading: Boolean = false,
        /** 本系统至少完整从宿主读取过一次真实列表（区分「首次等待加载」与「真的 0 条会话」）。 */
        val loadedOnce: Boolean = false,
        val loaded: Int = 0,
        val loadTotal: Int = 0,
        /** [rows] 是上次存下来的（宿主还没读完），读完会换掉。 */
        val fromCache: Boolean = false,
        /** 无缓存首次扫描时正在流式接收 `sessions.progress` 部分行（1 → 10 → 20 …）。 */
        val streamingPartial: Boolean = false,
        val failed: Boolean = false,
        val queryError: String? = null,
    )

    internal val _sessionList: MutableStateFlow<SessionListState>
        get() = sessionLibraryRepo._sessionList
    val sessionList: StateFlow<SessionListState>
        get() = sessionLibraryRepo.sessionList

    internal var sessionListLoadedOnce: Boolean
        get() = sessionLibraryRepo.loadedOnce
        set(value) { sessionLibraryRepo.loadedOnce = value }

    /**
     * 列表屏挂载时立刻把当前活动会话叠加到列表头部（即使刚新建、尚无助手回复未落盘），
     * 并在引擎就绪时走增量索引静默刷新一次（~10ms，有缓存时不转圈、不清行），保证列表永远与现状同步。
     */
    fun ensureSessionList() {
        primeSessionList()
        applyActiveRow()
        val hasQuery = _sessionList.value.query.query.isNotBlank()
        val up = session?.state?.value.let { it == PiEngineSession.EngineState.Ready || it == PiEngineSession.EngineState.Busy }
        if (hasQuery && up) loadSessionList(refresh = false)
    }

    /**
     * 「现在在哪个会话 / 工作区」变了，列表要**立刻**跟上，而不是等一遍整盘重读：
     *  - 工作区换了：后台重读（别的目录的会话要进来）。
     *  - 当前会话换了 / 新会话新建或命名 / 首轮对话落盘：立刻通过 [applyActiveRow] 更新当前行，
     *    再安排一次后台增量重读换成宿主算的真数据。
     */
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    internal fun watchSessionListChanges() {
        viewModelScope.launch {
            var lastRevision = _state.value.workspace.revision
            _state
                .map {
                    listOf(
                        it.meta.sessionFile,
                        it.meta.sessionId,
                        it.meta.sessionName,
                        it.workspace.revision,
                        it.meta.messageCount.coerceAtMost(2),
                    )
                }
                .distinctUntilChanged()
                .drop(1)
                .debounce(120)
                .collect {
                    val revision = _state.value.workspace.revision
                    if (revision != lastRevision) {
                        lastRevision = revision
                        if (sessionListLoadedOnce) refreshSessions() else applyActiveRow()
                    } else {
                        val changed = applyActiveRow()
                        if (changed && sessionListLoadedOnce) {
                            sessionListReconcileJob?.cancel()
                            sessionListReconcileJob = viewModelScope.launch {
                                kotlinx.coroutines.delay(500)
                                refreshSessions()
                            }
                        }
                    }
                }
        }
    }

    private var sessionListReconcileJob: kotlinx.coroutines.Job? = null

    /**
     * 把当前会话反映到手上的行里：重算 `isCurrent` 与实时标题/消息数；
     * 即使刚点击「新建会话」尚无消息（官方懒落盘，磁盘上还没有 `.jsonl` 文件），也立刻在当前工作区置顶展示，
     * 避免出现「点了新建对话，列表里却找不到，重启 App 才能看见」的问题。
     * @return 是否有新增或更新（调用方据此决定是否安排后台对账重读）。
     */
    internal fun applyActiveRow(): Boolean {
        val st = _state.value
        val cur = _sessionList.value
        val guestFile = st.meta.sessionFile
        val hostFile = guestFile?.let { sessionLibrary.hostFileOf(it) }
        val activeId = st.meta.sessionId?.takeIf { it.isNotBlank() }
        if (hostFile == null && activeId == null) return false

        fun isRowCurrent(row: SessionSummary): Boolean =
            (hostFile != null && row.file.absolutePath == hostFile.absolutePath) ||
                (activeId != null && row.id.isNotBlank() && row.id == activeId)

        var rows = cur.rows.map { row ->
            val current = isRowCurrent(row)
            if (current) {
                row.copy(
                    isCurrent = true,
                    name = st.meta.sessionName ?: row.name,
                    messageCount = maxOf(row.messageCount, st.meta.messageCount),
                )
            } else if (row.isCurrent) {
                row.copy(isCurrent = false)
            } else {
                row
            }
        }

        // 在非搜索状态下（以及未开启「仅命名」或当前会话已命名时），确保当前活动会话始终可见。
        val visibleUnderFilter = cur.query.query.isBlank() &&
            (!cur.query.namedOnly || !st.meta.sessionName.isNullOrBlank())
        var added = false
        if (visibleUnderFilter && rows.none { it.isCurrent }) {
            val now = System.currentTimeMillis()
            val first = st.transcript.firstNotNullOfOrNull { (it as? UserMessage)?.text }?.trim().orEmpty()
            val cwd = guestWorkspace()
            val syntheticFile = hostFile ?: File(File(host.paths().agentDir, "sessions"), "${activeId ?: "current"}.jsonl")
            rows = listOf(
                SessionSummary(
                    file = syntheticFile,
                    id = activeId.orEmpty(),
                    cwd = cwd,
                    cwdShort = cwd,
                    pathShort = guestFile ?: syntheticFile.name,
                    startedAt = now,
                    lastActivityAt = now,
                    name = st.meta.sessionName,
                    firstMessage = first.ifEmpty { tr("新对话", "New Chat") },
                    messageCount = st.meta.messageCount,
                    parentSession = null,
                    isCurrent = true,
                ),
            ) + rows
            added = true
        }
        if (rows != cur.rows) {
            _sessionList.value = cur.copy(rows = rows, total = if (added) cur.total + 1 else cur.total)
            return true
        }
        return false
    }

    /**
     * 冷启动：宿主要几秒才起得来、SDK 还要逐个解析会话文件，这段时间先画**上次的列表**
     * （`SessionLibrary.writeCache`）。只在手上还没有行时用；宿主读完会换成新的。
     */
    internal fun primeSessionList() = sessionLibraryRepo.primeCache(
        scope = viewModelScope,
        commandsProvider = { session?.commands },
        onPrimed = { applyActiveRow() },
    )

    fun refreshSessions() = loadSessionList(refresh = true)

    fun cancelSessionListLoad() = sessionLibraryRepo.cancelLoading(
        scope = viewModelScope,
        commandsProvider = { session?.commands },
    )

    fun setSessionSort(sort: SessionSort) = sessionLibraryRepo.setSort(
        scope = viewModelScope,
        sort = sort,
        commandsProvider = { session?.commands },
        onLoaded = { applyActiveRow() },
    )

    fun setSessionNamedOnly(named: Boolean) = sessionLibraryRepo.setNamedOnly(
        scope = viewModelScope,
        named = named,
        commandsProvider = { session?.commands },
        onLoaded = { applyActiveRow() },
    )

    fun toggleSessionPath() = sessionLibraryRepo.togglePath()

    fun setSessionQuery(text: String) = sessionLibraryRepo.setQuery(
        scope = viewModelScope,
        text = text,
        commandsProvider = { session?.commands },
        onLoaded = { applyActiveRow() },
    )

    private fun loadSessionList(refresh: Boolean) = sessionLibraryRepo.load(
        scope = viewModelScope,
        refresh = refresh,
        commandsProvider = { session?.commands },
        onLoaded = { applyActiveRow() },
    )

    internal fun onSessionLoadProgress(p: app.pi.session.SessionLoadProgress) =
        sessionLibraryRepo.onProgress(p)

    /**
     * 官方 `/resume` 的「会话记录的 cwd 在这台设备上不存在」流程（`session-cwd.js`
     * `MissingSessionCwdError` / `formatMissingSessionCwdPrompt`）：宿主回 `cwd_missing`，
     * 这里把它变成一个确认框，选「继续」就以当前工作区为 `cwdOverride` 重试，选「分支」走 `forkFrom`。
     */


    internal val _cwdMissing: MutableStateFlow<CwdMissingPrompt?>
        get() = navOverlayRepo._cwdMissing
    val cwdMissing: StateFlow<CwdMissingPrompt?>
        get() = navOverlayRepo.cwdMissing

    internal val sessionOpSeq = java.util.concurrent.atomic.AtomicLong(0L)

    internal val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /**
     * The composer's unsent text and staged images — see [ComposerDraft] for why the
     * ViewModel owns them rather than the screen and the Bundle.
     *
     * Declared before the `init` block at the end of this class on purpose:
     * `publishWorkspaceState` calls [alignComposerToWorkspace], which touches this
     * value, and property initialisers run in declaration order.
     */
    val composerDraft = ComposerDraft()

    /**
     * The workspace [WorkspaceState.revision] the content in [composerDraft] was
     * written in, or null until the first publication.
     *
     * The marker is what makes the clearing a *switch* rule rather than a
     * *revision-changed* rule. It replaces the `draftRevision` `rememberSaveable` the
     * screen used to carry, and it keeps that marker's semantics: it is aligned (never
     * cleared against) the first time this ViewModel publishes a workspace, which is
     * the startup reconcile — a fresh process has nothing to delete, and a draft typed
     * in the second before that reconcile lands must not be treated as belonging to an
     * old workspace.
     */
    private var composerRevision: Int? = null

    /**
     * Apply the user's ruling to the composer: **only a real workspace switch empties
     * it.**
     *
     * `>` rather than `!=`, from the screen version of this rule and for the same
     * reason: `revision` only ever grows inside one process, so a value below the
     * marker cannot be a switch. (In the screen that case was a marker restored from a
     * previous process, where the counter had restarted from 0; here the marker never
     * outlives the process, but the comparison is kept as the readable form of "a
     * switch moves the number forward".) A `false` [WorkspaceState.revision] bump —
     * the startup reconcile of a workspace the user did not choose — is an alignment,
     * and an alignment must not delete what the user wrote.
     */
    /**
     * 记下这次工作区版本。
     *
     * **不在这里清草稿。** 以前 revision 一变就 `composerDraft.clear()`，切工作区时用户
     * 正在打的字和已经选好的图片会**无声消失** —— 而切工作区本身已经是"换项目"这件
     * 大事，不该顺带吃掉输入。草稿留在输入框里由用户自己决定：接着发（新工作区里发）、
     * 或者手动清掉。两个工作区的草稿互相覆盖并不比"被清空"更糟，因为清空是**静默的**、
     * 而覆盖是用户自己按了发送。
     */
    internal fun alignComposerToWorkspace(revision: Int) {
        composerRevision = revision
    }

    // ------------------------------------------------------- theme and prefs

    /**
     * The palette the whole app paints with, resolved from the `theme` setting.
     *
     * pi's theme loader is the specification: `theme.ts:555` reads a theme file,
     * `theme.ts:228-244` resolves its colour values, and
     * `resource-loader.ts:872-902` decides which files exist at all. Reading it
     * here — rather than keeping two hand-written palettes in `PiPalette` — is
     * what makes a desktop-tuned theme change this app, which is the written
     * intent of `PiPalette.kt`.
     *
     * The value before the settings have been read follows the **system** night
     * mode, which is the same input `PiThemeLoader.load` uses when the `theme`
     * setting names nothing (`defaultSetting(systemDark)`) or names the automatic
     * pair. Hard-coding `true` here is what made a light-theme device paint one
     * dark frame and then swap: the composition's first frame read this flow, and
     * the resolved theme only arrived after a file read on `Dispatchers.IO`.
     */
    internal val _theme: MutableStateFlow<PiResolvedTheme>
        get() = settingsRepo._theme
    val theme: StateFlow<PiResolvedTheme>
        get() = settingsRepo.theme

    /**
     * Every theme name the picker may offer, with the file behind it.
     *
     * pi discovers `~/.pi/agent/themes` and the project's `.pi/themes` even when
     * the `themes` setting names neither (`resource-loader.ts:872-880`), so the
     * picker must not be limited to the setting's own list.
     */
    internal val _themeEntries: MutableStateFlow<List<PiThemeEntry>>
        get() = settingsRepo._themeEntries
    val themeEntries: StateFlow<List<PiThemeEntry>>
        get() = settingsRepo.themeEntries

    /** The system appearance, remembered so the `a/b` pair can be re-resolved. */
    internal var lastSystemDark: Boolean = true

    fun startUiPreferences(systemDark: Boolean) = startUiPreferencesImpl(systemDark)
    fun refreshTheme(systemDark: Boolean = lastSystemDark) = refreshThemeImpl(systemDark)
    fun refreshPrefs() = refreshPrefsImpl()
    fun onSettingWritten(key: String) = onSettingWrittenImpl(key)


    // ------------------------------------------------- 双系统与容器引擎切换

    internal val _runtimeSwitch: MutableStateFlow<RuntimeSwitchState>
        get() = engineRuntimeRepo._runtimeSwitch
    val runtimeSwitch: StateFlow<RuntimeSwitchState>
        get() = engineRuntimeRepo.runtimeSwitch

    internal var runtimeSwitchGeneration: Int
        get() = engineRuntimeRepo.runtimeSwitchGeneration
        set(value) { engineRuntimeRepo.runtimeSwitchGeneration = value }
    internal var runtimeSwitchJob: Job?
        get() = engineRuntimeRepo.runtimeSwitchJob
        set(value) { engineRuntimeRepo.runtimeSwitchJob = value }

    val activeGuestSystemFlow: StateFlow<app.pi.runtime.termux.GuestSystem>
        get() = app.pi.runtime.RuntimePreferences.get(getApplication()).selectedSystemFlow

    val selectedRuntimeEngineFlow: StateFlow<app.pi.runtime.GuestEngine>
        get() = app.pi.runtime.RuntimePreferences.get(getApplication()).selectedEngineFlow

    fun activeRuntimeEngine(): app.pi.runtime.GuestEngine? = activeRuntimeEngineImpl()
    fun activeGuestSystem(): app.pi.runtime.termux.GuestSystem =
        app.pi.runtime.RuntimePreferences.get(getApplication()).selectedSystem
    fun liveEngineState(): PiEngineSession.EngineState? = liveEngineStateImpl()
    fun selectRuntimeEngine(engine: app.pi.runtime.GuestEngine) = selectRuntimeEngineImpl(engine)

    internal var dualSystemState: app.pi.runtime.DualSystemSwitchState?
        get() = engineRuntimeRepo.dualSystemState
        set(value) { engineRuntimeRepo.dualSystemState = value }

    fun chooseInitialSystem(system: app.pi.runtime.termux.GuestSystem) = chooseInitialSystemImpl(system)

    fun selectGuestSystem(system: app.pi.runtime.termux.GuestSystem) = selectGuestSystemImpl(system)

    fun fallbackToSystem(system: app.pi.runtime.termux.GuestSystem) = fallbackToSystemImpl(system)

    fun uninstallTermux() = uninstallTermuxImpl()
    fun repairRuntime() = repairRuntimeImpl()
    fun invalidateSettingsCache() = invalidateSettingsCacheImpl()

    // ----------------------------------------------------- extension UI state

    /**
     * Outstanding blocking requests. The queue — not [UiState] — is the authority
     * on what is still answerable; see [ExtensionDialogQueue] for the policy.
     */
    internal val dialogs get() = extensionUiRepo.dialogs

    /** The countdown coroutine for the dialog named by [armedDialogId]. */
    internal var dialogTimeoutJob: Job?
        get() = extensionUiRepo.dialogTimeoutJob
        set(value) { extensionUiRepo.dialogTimeoutJob = value }

    /**
     * Which dialog the running [dialogTimeoutJob] belongs to. Without this a
     * countdown tick would re-arm its own timer (cancelling the coroutine that is
     * ticking) and the countdown would never reach zero.
     */
    internal var armedDialogId: String?
        get() = extensionUiRepo.armedDialogId
        set(value) { extensionUiRepo.armedDialogId = value }

    /**
     * The engine revision this consumer has already applied to [UiState]; `0` is
     * "nothing seen".
     *
     * A local marker rather than [UiState.revision] because the counter belongs to
     * one engine's publication stream: on [attach] a *new* engine starts again at
     * 1, and a leftover number from the previous one could make the gap check below
     * accept a publication whose `changedIndices` describe rows this consumer never
     * held — applying them to the old session's list. It is reset with the engine
     * for exactly that reason. See [syncTranscript].
     */
    internal var appliedRevision = 0

    /**
     * The three collectors [attach] starts for one engine, so the next [attach] can
     * stop them.
     *
     * `viewModelScope` is the ViewModel's scope, not the engine's, so without these
     * handles every engine ever attached left a permanent subscriber behind: three per
     * restart, three per workspace switch, each one still reading its retired engine's
     * flows. Cancelling them is the first half of the fix; the `session !== engine`
     * guards inside each collector are the second, because cancellation is
     * cooperative — a `PiEngineSession` reader already inside `handle()` finishes that
     * record and publishes (see the guards for the full chain).
     */
    internal var engineStateJob: Job? = null
    internal var enginePublicationJob: Job? = null
    internal var engineEventsJob: Job? = null

    /**
     * The running `bash` command's output, accumulated in place.
     *
     * A builder rather than `String` concatenation because a chatty command streams
     * hundreds of chunks: `output + delta` is quadratic in the output's length (measured:
     * ~2.4 s to accumulate 1 MiB from 200-char chunks on a desktop JVM), while an append
     * is amortised O(1). It is published as a `String` only when the throttle lets a
     * publication through ([TOOL_UPDATE_THROTTLE_MS]), and the `bash` response replaces
     * the whole output at the end of the run, so the builder never has to be handed out
     * mid-stream.
     *
     * Written and read on the main dispatcher only: the deltas arrive on the events
     * collector and the response replaces the state in `runBash`, both on
     * `viewModelScope`.
     */
    internal val bashStream: StringBuilder get() = extensionUiRepo.bashStream

    /**
     * Whether [bashStream] has had its front dropped for the run in flight.
     *
     * Sticky per run, and reset with the builder: the panel's 「输出被截断」 sentence is
     * driven by `BashRun.truncated`, and a run that once passed the bound must keep
     * saying so even on a publication that happens not to trim.
     */
    internal var bashStreamTrimmed: Boolean
        get() = extensionUiRepo.bashStreamTrimmed
        set(value) { extensionUiRepo.bashStreamTrimmed = value }

    /**
     * When [bashStream] was last published, as [SystemClock.elapsedRealtime], or `0` for
     * "the run has not published yet" — the first chunk of a command must appear at once
     * rather than after the first window.
     */
    internal var lastBashPublishAt: Long
        get() = extensionUiRepo.lastBashPublishAt
        set(value) { extensionUiRepo.lastBashPublishAt = value }

    /** Monotonic ids for snackbar notices and composer fills. */
    internal var noticeSeq: Long
        get() = extensionUiRepo.noticeSeq
        set(value) { extensionUiRepo.noticeSeq = value }
    internal var composerFillSeq: Long
        get() = extensionUiRepo.composerFillSeq
        set(value) { extensionUiRepo.composerFillSeq = value }


    fun ensureKeepAliveRunning() = ensureKeepAliveRunningImpl()


    /** 与 [reportWakeLockNeed] 同一组输入：引擎在忙、正在流式、或有一个工具在跑。 */
    internal fun turnRunning(): Boolean {
        val current = _state.value
        return current.engine == PiEngineSession.EngineState.Busy ||
            current.streaming ||
            current.busy != null
    }

    internal var reportedWork: Boolean? = null
    internal var reportedAgentStatus: PiEngineService.AgentStatus? = null

    fun workspaceEntries(): List<WorkspaceStore.Entry> = workspaceEntriesImpl()
    fun createWorkspace(name: String? = null): WorkspaceStore.Create = createWorkspaceImpl(name)
    fun createProjectInDirectory(parentDir: File, folderName: String): WorkspaceStore.Create = createProjectInDirectoryImpl(parentDir, folderName)
    fun registerProjectDirectory(dir: File): WorkspaceStore.Create = registerProjectDirectoryImpl(dir)
    fun renameWorkspace(name: String, label: String): WorkspaceStore.Rename = renameWorkspaceImpl(name, label)
    fun previewWorkspaceDelete(name: String): WorkspaceStore.Preview = previewWorkspaceDeleteImpl(name)
    fun deleteWorkspace(confirmation: WorkspaceStore.DeleteConfirmation): WorkspaceStore.Delete = deleteWorkspaceImpl(confirmation)
    suspend fun switchWorkspace(name: String, allowInterrupt: Boolean = true): WorkspaceSwitch = switchWorkspaceImpl(name, allowInterrupt)
    fun wouldInterruptTurn(): Boolean = wouldInterruptTurnImpl()


    /**
     * pi's **process** configuration, assembled from the App-side keys of
     * 设置 → 运行时与诊断 → 进程.
     *
     * pi has no settings keys for these — its `Settings` interface
     * (`core/settings-manager.ts:110-163` in 0.86.1) carries none of `offline`,
     * `cacheRetention`, `noContextFiles`, `noExtensions`, `noSkills`,
     * `noPromptTemplates` or `noThemes`; they exist only as CLI flags and environment
     * variables (`--offline` / `PI_OFFLINE=1`, `src/cli/args.ts:223`, `:433`;
     * `--no-context-files`, `:194`; `--no-extensions` / `--no-skills` /
     * `--no-prompt-templates` / `--no-themes`, `:169`, `:188`, `:190`, `:192`;
     * `PI_CACHE_RETENTION=long`, `packages/ai/src/api/anthropic-messages.ts:64`). So
     * the *keys* are ours and the *values* are pi's, handed over in [PiLaunchOptions]
     * because that is the only moment pi reads them (forwarded to SDK Host
     * `session.open` via `OpenArgsFactory`).
     *
     * **The two prompt rows are not here.** They were `--system-prompt` /
     * `--append-system-prompt` once; pi reads the same two values from
     * `<agentDir>/SYSTEM.md` / `<agentDir>/APPEND_SYSTEM.md`, and a flag on the command
     * line suppresses that discovery (`dist/core/resource-loader.js:475`). The rows edit
     * those files through [PromptFileSettingsStoreDecorator], which is also why changing
     * one does not need this process restarted: pi re-reads them when a session's
     * resource loader is rebuilt (`dist/core/agent-session-services.js:63-69`,
     * `dist/core/agent-session-runtime.js:116`).
     *
     * The four `--no-*` are passed 1:1 with pi and nothing else: opening
     * 「停用扩展发现」 also turns off the app's own shipped extensions, because pi's
     * `--no-extensions` stops discovery and the app deliberately passes no `-e`
     * (`protocol/.../PiLaunchOptions.kt` KDoc, `docs/pre-spawn-config.md` §2.2). Since pi
     * 0.99.0 it also turns off pi's **own built-in** extensions (`mcp`, `codemode`,
     * `tool-search`, `llama.cpp`), which used to sit outside that gate — see
     * [PiLaunchOptions.noExtensions] for the two measured releases.
     *
     * Only the file IO is here; the normalisation (`long` means long retention, a
     * missing boolean is false) lives in [PiLaunchOptions.fromSettingValues], where
     * the bare-JVM harness can execute it.
     *
     * Read fresh on every boot and every restart: a restart that replayed the
     * boot-time set would silently ignore a change made since.
     */

    /**
     * The engine's last exit, for 设置 → 运行时与诊断 → 导出诊断报告.
     *
     * A getter rather than the field itself because the diagnostic screen must read
     * the **newest** capture: the engine can die while that screen is open, and the
     * screen rebuilds from this lambda. Null until an engine has actually exited in
     * this process — the report says so in words rather than showing a fabricated
     * default.
     */
    fun engineDiagnostics(): EngineDiagnostics? = lastEngineExit

    /**
     * Which of pi's two entries this process's engine was last launched on, as
     * `PiEngineHost.EngineEntry.label` (`dist/bundle/index.js` or the unpacked
     * `dist/index.js` fallback), or null before the first launch.
     *
     * The host records it at launch; the diagnostic report prints it **whether or not the
     * engine has exited**, which is the whole point — a startup-time figure with no entry
     * beside it cannot be read (the two entries differ by an order of magnitude).
     */
    fun engineEntryLabel(): String? = host.lastEngineEntry?.label

    fun recentFailures(): List<String> = recentFailuresImpl()

    /**
     * Boot the engine, optionally through the **explicit repair path**.
     *
     * @param rebuild true only for the 「重建运行时」 action on the boot-failure card:
     *        it deletes the volatile runtime tree and extracts every payload again, so
     *        everything installed inside the guest (apt/pip packages, `npm -g`,
     *        `/usr/local/bin`, `/root` outside the bound agent dir) goes with it. The
     *        workspace, sessions, settings and credentials are outside that tree and
     *        survive. Forwarded verbatim to `PiEngineHost.boot(rebuild = …)`, which is
     *        the only path in the app that may delete the tree; a payload change never
     *        reaches it.
     */
    internal var bootInFlight: Boolean = false

    fun boot(
        rebuild: Boolean = false,
        forceRepair: Boolean = false,
        targetSystemOverride: app.pi.runtime.termux.GuestSystem? = null,
        awaitHandshake: Boolean = false,
        allowFromWorking: Boolean = false,
    ) = bootImpl(rebuild, forceRepair, targetSystemOverride, awaitHandshake, allowFromWorking)

    suspend fun restartEngine(
        reason: String,
        allowInterrupt: Boolean,
    ): EngineRestartCoordinator.Outcome = restartEngineImpl(reason, allowInterrupt)

    /**
     * Live turn state for callers that must not interrupt a turn.
     * [EngineRestartCoordinator.isTurnRunning] is documented as "normally
     * `{ engineHost.turnRunning }`"; this is that answer without exposing the
     * host.
     */
    fun isTurnRunning(): Boolean = host.turnRunning

    // ---------------------------------------------------------- extension UI

    fun answerDialog(id: String, answer: ExtensionAnswer) = answerDialogImpl(id, answer)
    fun consumeComposerFill(seq: Long) = consumeComposerFillImpl(seq)
    fun consumeNotice(seq: Long) = consumeNoticeImpl(seq)

    /**
     * Queue a snackbar. Bounded because notifications are advisory — `docs/rpc.md`
     * says the client "can display the information or ignore it" — so the oldest
     * is dropped when nothing is on screen to show them. Dialog requests are
     * never dropped: they are the blocking half and live in their own queue.
     */

    internal fun pushNotice(message: String, tone: Notice.Tone) {
        if (message.isBlank()) return
        noticeSeq += 1
        val notice = ExtensionNotice(seq = noticeSeq, message = message, tone = tone)
        _state.update { s -> s.copy(
            // The eviction rule lives in `ui/extension/NoticeQueue.kt` and is pinned by a
            // bare-JVM harness: an overflowing queue drops the oldest **pending** notice,
            // never the head — the head is the one `ExtensionUiHost` is showing, and
            // `takeLast` used to delete it out from under the reader.
            notices = trimNoticeQueue(s.notices + notice, MAX_PENDING_NOTICES),
        ) }
    }

    /** A user-visible failure: a snackbar plus the AppBar's error line. */
    internal fun fail(message: String) {
        _state.update { s -> s.copy(lastError = message) }
        pushNotice(message, Notice.Tone.Error)
    }

    /**
     * What a command does when there is no engine to run it on.
     *
     * This used to be "nothing", and that silence was a lie with two faces: an
     * action the user just tapped appeared to do nothing, and a sheet that had
     * opened on a read (会话信息 → `get_session_stats`, 分支 → `get_fork_messages`)
     * kept its own wording — 「正在读取…」, 「没有可分叉的用户消息。」 — about data that
     * was never read. Both are statements about the session, and both were false.
     */
    internal enum class NoEngine {
        /**
         * The user asked for this just now (a tap, or a screen that opened on this
         * data). The truthful sentence goes through [fail], i.e. a snackbar: it is
         * the only channel this app has for "that did not happen".
         */
        Notify,

        /**
         * A background re-read nobody asked for — the state refresh after boot, a
         * settle or a session swap. The engine's own state already says it is gone
         * (`引擎已退出` in the AppBar, the boot screen), and one snackbar per
         * internal refresh would be noise rather than information. The read still
         * does **not** fabricate a value: it simply leaves the previous one, which
         * is why every caller of this kind is a refresh rather than a first read.
         */
        Quiet,
    }

    /**
     * Run one RPC call, surfacing failure the way a user can act on it.
     *
     * [label] doubles as the progress line and as the "who owns busy" token, so a
     * finished call cannot clear a newer call's label. `CancellationException` is
     * rethrown: it means the ViewModel is going away, not that the command
     * failed.
     *
     * With no engine attached, [noEngine] decides between a snackbar and silence —
     * see [NoEngine]. An identical message is not stacked twice: several refreshes
     * can run in the same frame when an engine dies, and four copies of one
     * sentence read as four failures.
     */


    // -------------------------------------------------------- the status line
    //
    // One line, one owner — the ownership rule itself lives in [EngineStatusLine],
    // where `app/src/test/kotlin/app/pi/ui/EngineStatusLineCheck.kt` pins it without a
    // device (see `tools/run-app-pure-checks.sh`). These two are only the `UiState`
    // half of it.
    internal val statusLine = EngineStatusLine()

    /** Take the status line for [label] and return the token [releaseBusy] needs. */
    internal fun claimBusy(label: String): Long {
        val token = statusLine.claim()
        _state.update { s -> s.copy(busy = label) }
        return token
    }

    /**
     * Give the status line back — only if [token] still owns it.
     *
     * A `false` from [EngineStatusLine.release] means a newer claim owns the line now,
     * so `busy` is left alone: the operation that is still running is not this one.
     *
     * **这就是「读取会话树 ↔ 就绪」疯狂来回刷的根因修复。** 旧规则拿**标签**当所有权
     * （`busy == label` 才允许清），而 `refreshTree()` 的合并补读是在前一次读的 block
     * `finally` 里派发的、两次标签都是「读取会话树」——前一次结束会**把后一次仍在跑的
     * 那一行抹掉**，顶栏在没读完时就先跳到「就绪」；后一次自己的清理再什么都找不到。
     * 一对合并读就产生一次假翻转，用户看到的就是字面上的「读取会话树 ↔ 就绪」。令牌规则
     * 下这种翻转**结构上不可能**：无论期间开了多少次读，行一直归最新的那次，只有它释放
     * 才回到「就绪」。
     *
     * A writer that clears `busy` outright (the engine dying, `:2486`) leaves the token
     * stale on purpose: the next claim supersedes it, and the dead call's release is then
     * a no-op — the correct reading of "that operation's status is moot".
     */
    internal fun releaseBusy(token: Long) {
        if (statusLine.release(token) && _state.value.busy != null) {
            _state.update { s -> s.copy(busy = null) }
        }
    }

    // ----------------------------------------------------------- session facts

    /**
     * Rebuild the transcript from the session's own records, **newest first**.
     *
     * ## Why the file and not `get_entries`
     *
     * `get_entries` is the documented re-attach path (`docs/rpc.md` §get_entries),
     * but it has no pagination: it answers with the **whole session inside one
     * JSONL record** and its `since` cursor only moves forwards
     * (`modes/rpc/rpc-mode.ts:638-648`). Opening a conversation that way therefore
     * cost O(entire history) on the frame path — and past
     * `JsonlFramer.DEFAULT_MAX_RECORD_CHARS` it cost nothing at all, because the
     * record was discarded, which is the user's "两张图片就进不去聊天历史".
     *
     * The session file is the same truth pi reads: `SessionManager.open` loads this
     * exact file and `getEntries()` returns its non-header entries in file order
     * (`core/session-manager.ts:659-663`, `:1315-1317`). [SessionFileReader] reads
     * the **tail** of it inside a fixed character budget, so the first paint is
     * bounded by the window and not by the session. Everything older is loaded by
     * [expandEarlierHistory] when the user scrolls up, and the `session-replay-cost`
     * harness asserts the windowed read reproduces the whole-file read exactly
     * (order, ids, types, branches, compaction and `custom` entries).
     *
     * ## The fallback is not dead code
     *
     * A file this reader cannot use — not a session, unreadable, or a line past
     * [SessionFileReader.DEFAULT_MAX_LINE_CHARS] — falls back to the old
     * whole-session `get_entries`. That path still exists for the tree overlay and
     * for export, so it is exercised either way; and a session pi holds in memory
     * before writing a header is answered by `get_entries` and not by disk.
     *
     * ## Failure is reported, not swallowed
     *
     * Both failure paths used to `return` silently, which is what "tapping an old
     * conversation does nothing" looked like from the user's seat
     *. The transcript is still not cleared on
     * failure: a rebuild that cannot repopulate its rows must not destroy them.
     */

    /** Kept only for source compatibility while callers clear stale hints on session switch. */
    internal object SessionHints {
        var file: File? = null
    }

    fun expandEarlierHistory() = expandEarlierHistoryImpl()

    fun loadAllEarlierHistory() = loadAllEarlierHistoryImpl()


    fun refreshState() = refreshStateImpl()

    fun refreshThinkingLevels() = refreshThinkingLevelsImpl()

    fun refreshModels() = refreshModelsImpl()

    fun refreshModelsCatalog() = refreshModelsCatalogImpl()

    fun refreshCommands() = refreshCommandsImpl()

    fun refreshStats() = refreshStatsImpl()

    /**
     * `get_tree` for the session tree overlay.
     *
     * Only the tree. The overlay's other tab is the raw entry log, and that is a
     * **whole-session** read either way — from the file now ([refreshEntries]), not
     * from `get_entries`. Keeping the two apart is what lets the branch view, which
     * is what the overlay opens on, paint as soon as pi answers without waiting on a
     * read proportional to the conversation.
     */
    // 合并连发：`call()` 没有 in-flight 守卫，N 次 refreshTree = N 个并发 get_tree
    // 排进引擎、每个完成都翻一次 `busy`/`state` —— 打开会话树后「疯狂刷新好几秒、
    // 期间返回键像被吞掉」就是这个形状（入口个个单发，但 ⋮→树 + 分段切换 + 刷新钮
    // 可以叠在同一瞬）。飞行中再来的要求折叠成**一次**补读：树是当前状态的快照，
    // 晚一拍的这次读回答得同样好。
    //
    // **守卫的两个标志只有一个清除点，而 `call()` 有一条不会执行 block 的早退**
    // （`:api == null` 时它只推一条通知就返回）。`refreshTree` 上面那次 `api == null`
    // 判断进的是另一条路、不落守卫，所以这个洞要两个 `api` 读数之间被换掉才成立 ——
    // 但代价不对称：一旦 `treeRefreshInFlight` 留在 `true`，此后每次 `refreshTree()`
    // 都只置 `treeRefreshQueued` 就返回，而唯一会排空那个标志的地方正是**不会执行的
    // block** ⇒ 这棵树在这一代 ViewModel 里再也不会被读（顶栏可能永远停在「读取会话树」
    // 或永远停在「就绪」，而树本身不再更新）。所以派发本身被包住：block 没跑起来，
    // 标志在这里释放。
    internal var treeRefreshInFlight = false
    internal var treeRefreshQueued = false

    fun setEntryLabel(entryId: String, label: String?) = setEntryLabelImpl(entryId, label)

    fun hideEntryFromContext(entryId: String) = hideEntryFromContextImpl(entryId)

    // ------------------------------------------------------ 消息长按面的动作（见 chat/MessageActions.kt）

    fun generateBugReport(hint: String?, deliver: (String) -> Unit) = generateBugReportImpl(hint, deliver)

    fun cancelBugReport() = cancelBugReportImpl()

    fun dismissRuntimeDiagnostics() {
        _state.update { s -> if (s.runtimeDiagnostics.isEmpty()) s else s.copy(runtimeDiagnostics = emptyList()) }
    }

    internal var reloadingResources = false

    fun reloadResources() = reloadResourcesImpl()

    fun retryLastPrompt() = retryLastPromptImpl()

    fun quoteIntoComposer(text: String) = quoteIntoComposerImpl(text)

    fun continueFromMessage(item: TranscriptItem) = continueFromMessageImpl(item)

    fun labelMessage(item: TranscriptItem, label: String?) = labelMessageImpl(item, label)

    fun hideMessageFromContext(item: TranscriptItem) = hideMessageFromContextImpl(item)

    /** 宿主的高级命令入口；引擎没跑时 null。 */
    fun advanced(): app.pi.host.HostAdvanced? = session?.advanced

    internal var extUiJob: Job? = null
    internal var hostStateJob: Job? = null
    internal var panelColumns = 0
    internal var panelResizeJob: Job? = null


    fun setPanelColumns(columns: Int) = setPanelColumnsImpl(columns)


    fun extensionsAccess(): app.pi.host.ExtensionsAccess? = extensionsAccessImpl()

    internal val _trustPrompt: MutableStateFlow<app.pi.packages.PiProjectTrust.State?>
        get() = extensionUiRepo._trustPrompt
    val trustPrompt: StateFlow<app.pi.packages.PiProjectTrust.State?>
        get() = extensionUiRepo.trustPrompt


    suspend fun answerTrust(option: app.pi.packages.PiProjectTrust.Option): String? = answerTrustImpl(option)

    fun openProjectTrustPrompt() = openProjectTrustPromptImpl()

    /** 先不决定：这次不再问（下次开这个项目还会问）。 */
    fun dismissTrustPrompt() { _trustPrompt.value = null }

    /** 宿主命令入口（引擎没起来为 null）。资源 / 信任这类「问宿主」的界面用它，不自己开 guest 进程。 */
    fun hostCommands(): app.pi.host.HostCommands? = session?.commands

    /** 宿主认证入口（引擎没起来为 null），供 `/logout` 等就地管理登录态使用。 */
    fun hostAuth(): app.pi.host.HostAuth? = session?.auth

    fun logoutProvider(providerId: String) = logoutProviderImpl(providerId)

    fun pushExtensionPalette(palette: Map<String, String>, themeName: String? = null) = pushExtensionPaletteImpl(palette, themeName)

    internal var renderInvalidateJob: Job? = null
    internal var hostRequestJob: Job? = null
    internal val _renderRev: MutableStateFlow<Int>
        get() = extensionRenderRepo._renderRev
    val renderRev: StateFlow<Int>
        get() = extensionRenderRepo.renderRev

    internal val toolRenderCache get() = extensionRenderRepo.toolRenderCache
    internal val messageRenderCache get() = extensionRenderRepo.messageRenderCache
    internal val entryRenderCache get() = extensionRenderRepo.entryRenderCache
    internal val markdownTransformCache get() = extensionRenderRepo.markdownTransformCache

    val messageRenderer: MessageRenderer get() = extensionRenderRepo.messageRenderer
    val entryRenderer: EntryRenderer get() = extensionRenderRepo.entryRenderer
    val markdownTransform: MarkdownTransform get() = extensionRenderRepo.markdownTransform
    val toolRenderer: ToolRenderer get() = extensionRenderRepo.toolRenderer

    internal val _entryRenderable: MutableStateFlow<Set<String>>
        get() = extensionRenderRepo._entryRenderable
    val entryRenderable: StateFlow<Set<String>>
        get() = extensionRenderRepo.entryRenderable

    fun sendSurfaceInput(surfaceId: String, data: String) = sendSurfaceInputImpl(surfaceId, data)

    fun sendSurfaceMouse(
        surfaceId: String,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        type: String = "click",
        wheelDelta: Int? = null,
    ) = sendSurfaceMouseImpl(surfaceId, x, y, width, height, type, wheelDelta)

    internal var surfaceResizeJob: Job? = null

    fun resizeSurface(surfaceId: String, columns: Int, rows: Int) = resizeSurfaceImpl(surfaceId, columns, rows)

    fun resetSurfaceSize(surfaceId: String) = resetSurfaceSizeImpl(surfaceId)

    internal var editorSyncJob: Job? = null
    internal var lastSyncedEditorText: String? = null

    fun syncEditorState(text: String) = syncEditorStateImpl(text)

    fun setToolsExpandedRemote(expanded: Boolean) = setToolsExpandedRemoteImpl(expanded)

    fun triggerExtensionShortcut(shortcut: String) = triggerExtensionShortcutImpl(shortcut)

    fun dispatchTerminalInput(
        data: String,
        onResult: ((consumed: Boolean, rewritten: String) -> Unit)? = null,
    ) = dispatchTerminalInputImpl(data, onResult)

    fun sendTerminalInput(data: String) = sendTerminalInputImpl(data)

    fun openCustomEditor() = openCustomEditorImpl()

    fun closeSurface(surfaceId: String) = closeSurfaceImpl(surfaceId)

    fun modelsHost(): app.pi.ui.models.ModelsHost? = modelsHostImpl()

    fun replaceEntryInContext(entryId: String, text: String) = replaceEntryInContextImpl(entryId, text)

    fun abortCompaction() = abortCompactionImpl()

    fun abortBranchSummary() = abortBranchSummaryImpl()

    fun refreshTree() = refreshTreeImpl()

    fun refreshEntries() = refreshEntriesImpl()


    fun refreshForkMessages() = refreshForkMessagesImpl()

    // ------------------------------------------------------------------ actions

    fun send(text: String, images: List<PiImage> = emptyList()) = sendImpl(text, images)

    fun runPromptCommand(command: PiSlashCommand, args: String) = runPromptCommandImpl(command, args)

    fun sendFollowUp(text: String, images: List<PiImage> = emptyList()) = sendFollowUpImpl(text, images)

    fun stop(onRestored: (List<String>) -> Unit = {}) = stopImpl(onRestored)

    fun restoreQueue(onRestored: (List<String>) -> Unit = {}) = restoreQueueImpl(onRestored)

    fun setThinkingLevel(level: String, persist: Boolean = false) = setThinkingLevelImpl(level, persist)

    fun cycleThinkingLevel() = cycleThinkingLevelImpl()

    fun cycleModel() = cycleModelImpl()

    /** 模型选择器打开时预填的搜索词（`/model <词>` 没有精确匹配时）。 */
    internal val _modelPickerSeed: MutableStateFlow<String>
        get() = navOverlayRepo._modelPickerSeed
    val modelPickerSeed: StateFlow<String>
        get() = navOverlayRepo.modelPickerSeed

    fun seedModelPicker(text: String) = seedModelPickerImpl(text)

    fun runModelCommand(term: String, openPicker: () -> Unit) = runModelCommandImpl(term, openPicker)

    fun setModel(model: PiResponses.ModelInfo, persist: Boolean = false) = setModelImpl(model, persist)


    fun setSteeringMode(mode: QueueMode) = setSteeringModeImpl(mode)

    fun setFollowUpMode(mode: QueueMode) = setFollowUpModeImpl(mode)

    fun compact(customInstructions: String? = null) = compactImpl(customInstructions)

    fun setAutoCompaction(enabled: Boolean) = setAutoCompactionImpl(enabled)

    fun setAutoRetry(enabled: Boolean) = setAutoRetryImpl(enabled)

    fun abortRetry() = abortRetryImpl()

    // ---------------------------------------------------------------- mentions

    fun requestMentions(prefix: String) = requestMentionsImpl(prefix)

    fun requestArgCompletions(name: String, prefix: String) = requestArgCompletionsImpl(name, prefix)

    fun dismissArgCompletions() = dismissArgCompletionsImpl()

    fun requestExtensionAutocomplete(draft: String, cursorOffset: Int = draft.length) = requestExtensionAutocompleteImpl(draft, cursorOffset)

    fun applyExtensionCompletion(
        draft: String,
        item: app.pi.host.HostCommands.ExtensionCompletion,
        prefix: String,
        cursorOffset: Int = draft.length,
        onApplied: (nextDraft: String, nextCursor: Int) -> Unit,
    ) = applyExtensionCompletionImpl(draft, item, prefix, cursorOffset, onApplied)

    fun dismissExtensionAutocomplete() = dismissExtensionAutocompleteImpl()

    fun dismissMentions() = dismissMentionsImpl()

    // -------------------------------------------------------------------- bash

    fun runBash(command: String, excludeFromContext: Boolean) = runBashImpl(command, excludeFromContext)

    fun abortBash() = abortBashImpl()

    fun dismissBash() = dismissBashImpl()

    // --------------------------------------------------------- session actions

    fun newSession() = newSessionImpl()
    fun deleteSession(summary: SessionSummary) = deleteSessionImpl(summary)
    fun switchSession(summary: SessionSummary) = switchSessionImpl(summary)
    fun forkSessionToCurrentWorkspace(summary: SessionSummary) = forkSessionToCurrentWorkspaceImpl(summary)
    fun resolveCwdMissingContinue() = resolveCwdMissingContinueImpl()
    fun resolveCwdMissingFork() = resolveCwdMissingForkImpl()
    fun dismissCwdMissing() = dismissCwdMissingImpl()
    fun importSession(source: Uri) = importSessionImpl(source)
    fun importSessionPath(rawPath: String) = importSessionPathImpl(rawPath)
    fun forkFrom(entryId: String) = forkFromImpl(entryId)
    fun forkFromMessage(key: String, ordinal: Int, text: String) = forkFromMessageImpl(key, ordinal, text)
    fun cloneSession() = cloneSessionImpl()
    fun navigateTo(
        entryId: String,
        choice: BranchSummaryChoice,
        customInstructions: String? = null,
        onAborted: () -> Unit = {},
    ) = navigateToImpl(entryId, choice, customInstructions, onAborted)
    fun treeFilterMode(): app.pi.session.tree.TreeFilter = treeFilterModeImpl()
    fun branchSummarySkipPrompt(): Boolean = branchSummarySkipPromptImpl()
    fun renameSession(name: String) = renameSessionImpl(name)
    fun renameSessionFromList(summary: SessionSummary, name: String) = renameSessionFromListImpl(summary, name)
    fun exportSession(fileName: String? = null) = exportSessionImpl(fileName)
    fun shareSession(fileName: String? = null, onExported: (ExportedSession) -> Unit) = exportSessionImpl(fileName, onExported = onExported)
    fun dismissExport() = dismissExportImpl()
    fun copyLastAssistantText(onText: (String) -> Unit) = copyLastAssistantTextImpl(onText)


    /**
     * 导航请求的序号：**「这一条请求」的身份**，`requestNav` 每次分配一个、从不复用。
     *
     * 为什么需要它：请求是在 `PiRoot` 的 `LaunchedEffect(navRequest)` 里落地的，而**效果
     * 体要等下一帧才跑**。主线程被别的工作占满时（用户读数：消息越多越明显、有时要等
     * 一秒多），那条已经被点下去的请求会**在用户关掉覆盖层之后才落地**，把会话树又举
     * 回来 —— 用户原话：「点进会话树，一直显示读取会话树，这个时候我点叉，点出去，
     * 1 秒内就给我拉回来」。`NavRequest.SessionTree` 是 `data object`，"这一次请求"与
     * "上一次"在状态里长得一模一样，所以**值本身不足以判断一条请求该不该被执行**。
     *
     * 高水位 [navHandled] 放在**普通字段**里、不属于 `UiState`：任何过期状态快照都带不
     * 走它。[discardPendingNav] 把它推到 [navIssued]，于是"关掉覆盖层"同时作废**所有
     * 还没落地的请求** —— 一条请求最多被处理一次，而且关掉之后永远不会再被处理。
     */
    fun requestNav(request: NavRequest) {
        val seq = navOverlayRepo.issueNavSeq()
        _state.update { s -> s.copy(navRequest = request, navSeq = seq) }
    }

    fun claimNav(seq: Long): Boolean {
        if (!navOverlayRepo.claimNavSeq(seq)) return false
        if (_state.value.navSeq == seq) {
            _state.update { s -> s.copy(navRequest = null) }
        }
        return true
    }

    val overlay: StateFlow<OverlayState?>
        get() = navOverlayRepo.overlay

    val pendingShare: StateFlow<IncomingShare?>
        get() = navOverlayRepo.pendingShare

    fun enqueueIncomingShare(text: String?, uris: List<android.net.Uri>) =
        navOverlayRepo.enqueueIncomingShare(text, uris)

    fun consumeIncomingShare(id: Long) =
        navOverlayRepo.consumeIncomingShare(id)

    fun raiseOverlay(slot: OverlaySlot, view: OverlayView) =
        navOverlayRepo.raiseOverlay(slot, view)

    fun closeOverlay() {
        navOverlayRepo.closeOverlay()
        if (_state.value.navRequest != null) {
            _state.update { s -> s.copy(navRequest = null) }
        }
    }

    fun discardPendingNav() {
        navOverlayRepo.discardPendingNav()
        if (_state.value.navRequest != null) {
            _state.update { s -> s.copy(navRequest = null) }
        }
    }

    /**
     * A user-visible note from the UI layer, for failures the ViewModel does not
     * own (a picker that returned nothing readable). Same channel as every other
     * notice, so it cannot be missed silently.
     */
    fun notifyUser(message: String, warning: Boolean = false) {
        pushNotice(message, if (warning) Notice.Tone.Warning else Notice.Tone.Info)
    }

    /** Unknown `/name`: audit §6.4 — never let it reach the model as prose. */
    fun notifyUnknownCommand(name: String) {
        pushNotice(
            message = tr("「/$name」不是已安装的扩展命令、模板或技能；如果要把它作为消息发给模型，请去掉开头的 /", "\"/$name\" is not an installed command, template, or skill. Remove the leading / to send as text."),
            tone = Notice.Tone.Warning,
        )
    }

    /**
     * The one-line status the AppBar shows. Deliberately terse and in pi's own
     * vocabulary (working / queued / idle) rather than inventing new states.
     *
     * `Starting` is listed separately from the boot's own "启动中" because they are
     * different waits with the same word: the boot one ends when the process is
     * spawned, and this one ends when pi has answered its first command — under
     * proot on a phone the second is by far the longer of the two. Both say 启动中
     * because that is what the user is waiting for; the difference is what the chat's
     * empty state explains.
     */
    fun engineLabel(current: UiState = _state.value): String = when {
        current.busy != null -> current.busy
        // 扩展用 ctx.ui.setWorkingMessage 给的一句话（"索引中 3/12"）取代泛泛的「工作中」；只取第一行、去掉颜色码。
        current.streaming -> current.ext.working.message?.takeIf { current.ext.working.visible }?.let { chromeText(it).lineSequence().firstOrNull()?.trim() }
            ?.takeIf { it.isNotEmpty() } ?: tr("工作中", "Working")
        current.boot !is Boot.Ready -> tr("启动中", "Starting")
        current.engine == PiEngineSession.EngineState.Failed -> tr("引擎已退出", "Engine exited")
        current.engine == PiEngineSession.EngineState.Stopped -> tr("引擎已停止", "Engine stopped")
        current.engine == PiEngineSession.EngineState.Starting -> tr("启动中", "Starting")
        current.queueSteering > 0 || current.queueFollowUp > 0 -> tr("排队中", "Queued")
        else -> tr("就绪", "Ready")
    }

    /**
     * True while the engine exists but has not yet answered its first command.
     *
     * Kept though nothing calls it today: it is the single readable statement of the
     * "engine up, not serving yet" window, and the *reason* a message sent there is
     * safe is that pi does not read stdin until its startup is over, so the bubble
     * appears at once and the answer follows. The empty-state paragraph that used to
     * ask this question is deleted (D31), and the strictly earlier window — no engine
     * at all — is now handled by [pendingPrompts] instead of by a boot screen. Both
     * are still this one question's neighbours, so the predicate stays until
     * something else needs to ask it.
     */
    fun engineStarting(current: UiState = _state.value): Boolean =
        current.boot is Boot.Ready && current.engine == PiEngineSession.EngineState.Starting

    /**
     * Resolve the current workspace before anything can read it, and publish it.
     *
     * Placed at the **end** of the class body on purpose: an `init` block runs in
     * declaration order, and this one pushes a notice, which touches state declared
     * further down ([noticeSeq]). Running it up next to [_state] would read that
     * counter before its initializer and let a later notice reuse a sequence number.
     *
     * What this does beyond [WorkspaceStore.refresh]: if the stored workspace was
     * deleted or is not one of ours, the store has already moved the process to the
     * default and written that correction back — this records it in the UI state
     * and, when the answer was *not* what the user chose, pushes the sentence
     * explaining the move. "明确回退，不要静默换目录" is this notice plus the write in
     * [WorkspaceStore.refresh]; neither half stands alone.
     *
     * Synchronous and tiny (one cached JSON read, one `isDirectory`), on the same
     * thread the ViewModel is constructed on — the settings stack's own stores are
     * built the same way.
     */
    init {
        viewModelScope.launch {
            val resolved = withContext(Dispatchers.IO) { WorkspaceStore.reconcile(getApplication()) }
            publishWorkspaceState(resolved.name, resolved.note, bumped = resolved.note != null)
        }
        primeSessionList()
        watchSessionListChanges()
    }

    /**
     * 那个粗时钟：只要还有 pending 的工具行，就每秒往 [UiState.nowMs] 写一次；没有就一次
     * 都不写。
     *
     * 放在类体最后，理由和上面那个 `init` 一样——它在 `init` 里被启动，读的是 [_state]，
     * 声明序在它之前的字段才保证已经初始化。`viewModelScope` 是 `Main.immediate`，构造在
     * 主线程时 `launch` 的循环体是**同步**跑起来的：首帧那次 `state` 的重放值判为「没有
     * pending」，于是直接挂在收集上，构造期不会碰任何后声明的字段。
     *
     * **空闲零发布 / 有 pending 每秒一次，两半都在这里保证**：
     *  - 空闲：判据为假时走 `if (!pending)` 那一支，只有 `nowMs` 还不是 null（也就是刚从
     *    pending 落回来）才写一次收尾；此后没有任何 `delay` 在跑，这条协程挂在 StateFlow
     *    的收集上，转写里的 200 ms 发布也只是重新过一次 [UiState.hasPendingToolClock] 的
     *    判断，不再写状态；
     *  - pending：`while (true)` 的每一次迭代**恰好写一次**再 `delay(TOOL_CLOCK_TICK_MS)`，
     *    即一秒一个发布。`delay` 刻意不放在前面：先写第一跳，`nowMs` 从 pending 出现的那一刻
     *    起就是非 null；反过来会留一段「行已经 pending、时钟还没 armed」的窗口，只能靠
     *    `ShellBlock` 自己的回退读数兜着。
     *
     * `collectLatest` 而不是 `collect`：pending 翻回 false 的时候要把还在 `delay` 的那个
     * 循环连人带 `delay` 一起取消掉，否则它会继续每秒写 nowMs——那正是「空闲零发布」的反面。
     * `distinctUntilChanged` 挂在**布尔**上，所以 pending 期间流式文本每 200 ms 推来的
     * 发布不会重启这个循环（重启会让节拍跟着发布走，又回到「有人推才走」的老毛病）。
     */
    init {
        viewModelScope.launch {
            state
                .map { it.hasPendingToolClock }
                .distinctUntilChanged()
                .collectLatest { pending ->
                    if (!pending) {
                        if (_state.value.nowMs != null) {
                            _state.update { s -> s.copy(nowMs = null) }
                        }
                        return@collectLatest
                    }
                    while (true) {
                        _state.update { s -> s.copy(nowMs = System.currentTimeMillis()) }
                        delay(TOOL_CLOCK_TICK_MS)
                    }
                }
        }
    }

    override fun onCleared() {
        // Answer anything outstanding before the engine is torn down, so a
        // still-live pi is not left blocked on a dialog whose UI just vanished.
        cancelAllDialogs()
        session = null
        api = null
        // Give the service its "no engine" answer *after* the settle, and give up
        // this ViewModel's claim on the engine's stop hook so a later one can own it.
        PiEngineController.unregisterStopHandler(stopEngineHook)
        // A turn that is still streaming has not reached pi's session file yet
        // (persistence happens on `message_end`), and a hard close drops it — so the
        // teardown settles the turn first. That cannot run on `viewModelScope`
        // because `onCleared` is what cancels it; see [teardownScope].
        //
        // Through `host.shutdown()`, not `engine.closeAfterSettling()`: the host holds
        // the **process-wide** lifecycle lock, and closing the session directly
        // bypassed it. That bypass was the one window in which two engines could
        // genuinely be alive on one cwd — this teardown settling for up to a minute
        // while the next ViewModel (a relaunch) boots a new engine on the same session
        // file (`PiEngineHost.PROCESS_LOCK`). The service is stopped after the settle,
        // so a backgrounded app does not keep a notification claiming 「PI 正在运行」.
        val myGen = viewModelGeneration
        if (activeViewModelGeneration.get() == myGen) {
            extensionRenderRepo.unbind()
        }
        teardownScope.launch {
            // Only shut down the process-wide engine/service if a newer ViewModel has not already
            // replaced this one during Activity recreation.
            if (activeViewModelGeneration.get() == myGen) {
                host.shutdown()
                if (activeViewModelGeneration.get() == myGen) {
                    PiEngineService.stopServiceOnly()
                }
            }
        }
        super.onCleared()
    }

    // ----------------------------------------------------------------- helpers

    /**
     * pi's wire spelling of a queue mode back into the enum. An unknown value maps
     * to `null` rather than a default, so a newer pi's new mode is not silently
     * displayed as `one-at-a-time`.
     */
    internal fun queueModeOf(wire: String?): QueueMode? =
        QueueMode.entries.firstOrNull { it.wire == wire }

    /**
     * The guest spelling of a session file the app found on disk.
     *
     * Null when the file is outside the agent dir, which would mean the index and
     * pi disagree about where sessions live — better to refuse than to hand pi a
     * path it will fail to open.
     */
    @Volatile internal var sessionOpenGeneration = 0L
    internal val internalSessionTransitions = java.util.concurrent.atomic.AtomicInteger(0)

    internal inline fun <T> withInternalSessionTransition(block: () -> T): T {
        internalSessionTransitions.incrementAndGet()
        return try {
            block()
        } finally {
            internalSessionTransitions.decrementAndGet()
        }
    }

    internal fun guestSessionPath(file: File): String? {
        val sessionsRoot = runCatching { File(host.paths().agentDir, "sessions").canonicalPath }.getOrNull() ?: return null
        val path = runCatching { file.canonicalPath }.getOrNull() ?: return null
        if (path != sessionsRoot && !path.startsWith(sessionsRoot + File.separator)) return null
        val relative = path.removePrefix(sessionsRoot).trimStart('/')
        return "${host.guestAgentDir}/sessions/$relative"
    }

    private val viewModelGeneration: Long = activeViewModelGeneration.incrementAndGet()

    internal companion object {
        private val activeViewModelGeneration = java.util.concurrent.atomic.AtomicLong(0L)
        /**
         * 「启动续接最近会话」那一行的键。默认值不在这里 —— 它在注册表那一行
         * （`PiSettingsCatalog`，`defaultValue = bool(true)`），这里只放键名，免得两处各写一遍。
         */
        const val RESUME_LAST_SETTING_KEY = "app.sessions.resumeLast"

        /**
         * Where [onCleared]'s teardown runs.
         *
         * `viewModelScope` is cancelled *by* `onCleared`, so the graceful stop cannot
         * run there: the abort would be cancelled mid-flight and pi would be killed
         * with the turn still unwritten (`PiEngineSession.closeAfterSettling` has the
         * chain). This scope belongs to the process, which is what a teardown needs —
         * the engine has to outlive the ViewModel long enough to finish writing. IO,
         * and supervised so one failed stop cannot take the scope down before a later
         * teardown uses it.
         */
        val teardownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** Notifications held for the snackbar before the oldest is dropped. */
        const val MAX_PENDING_NOTICES = 8

        /**
         * Character budget for a single backward page fetched from `sdk-host` `session.entries`
         * (`branchOnly = true`, backed by `sessionManager.getBranch()`).
         *
         * 6 MiB covers normal text conversations in a single fast round-trip (hundreds of messages
         * or a multi-photo turn), while keeping very large or image-heavy sessions bounded on first
         * paint. The newest entry on a page is always admitted whole so an oversized multi-image
         * turn is never skipped or wedged.
         */
        const val HISTORY_PAGE_CHARS = 6 * 1024 * 1024

        /**
         * Entry cap for a single backward page fetched from `sdk-host` `session.entries`.
         * Ordinary conversations (≤ 120 entries) arrive completely in one shot with
         * `HistoryCursor.reachedStart == true`; huge sessions silently auto-prepend older pages
         * when scrolling near the top.
         */
        const val HISTORY_PAGE_ENTRIES = 240

        /** Safety memory budget for a single 1-tap Jump-to-Top multi-page load (24 MiB). */
        const val HISTORY_JUMP_TOP_MAX_CHARS = 24 * 1024 * 1024

        /**
         * How many recorded failures the diagnostic report carries.
         *
         * The report is a text file a person reads and sends back; the first few
         * failures are the ones that matter, and `lastError` plus the error notices
         * can otherwise repeat the same sentence for every failed call in a long
         * session.
         */
        const val MAX_REPORTED_FAILURES = 12

    }
}

/**
 * [UiState.nowMs] 的节拍：一秒。它不是随手取的数——pi 给同一个读数用的就是这个周期
 * （`ShellBlock` 的 KDoc：pi 的 bash 渲染器 `:122` 每秒刷新一次 `Elapsed`），而我们的读数
 * 用的也是 pi 自己的写法（`ToolOutputParse.formatDuration`）。比 1 s 更密的心跳除了多重组
 * 几次什么都不改。只在有 pending 行时存在，见发布者那段 KDoc。
 */
internal const val TOOL_CLOCK_TICK_MS = 1_000L

/**
 * 覆盖层的**槽位**：这个 App 只有一个覆盖层，会话列表与 pi 的 `/tree` 是它的两种视图
 * （见 [OverlayView]），终端是另一个槽位。
 */
enum class OverlaySlot { SessionList, Terminal }

/** 会话覆盖层打开时停在哪个视图：`SessionsScreen` 的列表，或 pi 的 `/tree`。 */
enum class OverlayView { List, Tree }

/** [PiSessionViewModel.overlay] 的读数：哪一层、哪一屏。 */
data class OverlayState(val slot: OverlaySlot, val view: OverlayView)

/** 跳转进行中的忙碌文案；会话树据此显示「停止摘要」。 */
val NAVIGATE_BUSY_LABEL: String get() = tr("跳转到会话位置…", "Navigating session…")

internal const val PANEL_RESIZE_DEBOUNCE_MS = 100L
internal const val SURFACE_ESC_GRACE_MS = 250L
