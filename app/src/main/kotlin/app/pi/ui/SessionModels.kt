package app.pi.ui

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import app.pi.engine.EngineFailure
import app.pi.engine.EngineFailureClassify
import app.pi.protocol.PiImage
import app.pi.runtime.GuestWorkspacePath
import app.pi.runtime.RuntimeProvisioner
import app.pi.runtime.WorkspaceStore
import app.pi.session.SessionExportNaming
import app.pi.service.PiEngineService
import app.pi.ui.theme.PiTypographyProfile
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.Immutable

/** 会话页的数据模型：启动态、工作区、导航请求、输入草稿、偏好等。从 PiSessionViewModel.kt 拆出（同包，无行为变化）。 */

/**
 * Boot progress, as a first-class state rather than a boolean.
 *
 * Top-level rather than nested inside the ViewModel because the screens render
 * it: [BootScreen] takes one to draw the unpacking steps and the failure detail,
 * and nesting it would force every call site to qualify through the ViewModel
 * for no benefit.
 */
@Immutable
sealed interface Boot {
    data object Idle : Boot

    /** First-time onboarding: let the user pick Ubuntu 24.04 or built-in Termux Second System. */
    data object ChooseSystem : Boot

    /** Unpacking the runtime, with the step to show. */
    data class Working(val step: RuntimeProvisioner.Step) : Boot

    /** The engine process is up; the transcript can be rendered. */
    data object Ready : Boot

    /**
     * Boot failed. [message] is written for a person; [detail] carries the raw
     * stderr or exception text, which is the only thing that lets a failure be
     * diagnosed remotely.
     */
    /**
     * 失败页的内容，由 [EngineFailureClassify] 按**真实原因**算出来。
     *
     * 以前这里只有 `message`/`detail` 两个字符串，三种完全不同的失败共用一句
     * 「引擎没有在运行」和同一组按钮（含会删掉 guest 安装物的「重建运行时」）。现在
     * 每一类有自己的标题、解释和该不该给重建按钮。
     */
    data class Failed(
        val failure: EngineFailure,
        val fallback: app.pi.runtime.DualSystemSwitchState.FallbackOption? = null,
    ) : Boot
}

/**
 * In-flight status for an atomic dual-system switch or Ubuntu container engine switch.
 * Replaces the legacy 60-second probe state machine (`RuntimeSwitchAction`).
 */
@Immutable
data class RuntimeSwitchState(
    val inFlight: Boolean = false,
    val label: String? = null,
    val targetEngine: app.pi.runtime.GuestEngine? = null,
    val targetSystem: app.pi.runtime.termux.GuestSystem? = null,
)

/** Pi 1.7.0+ `runtime.diagnostics` 持久诊断条目（models.json 报错、资源/模型解析告警等）。 */
@Immutable
data class RuntimeDiagnostic(
    val type: String,
    val message: String,
    val path: String? = null,
)

/**
 * Which workspace the engine is in, and the one signal the composer needs about a
 * switch.
 *
 * Top-level for the same reason as [Boot]: the chat screen renders it, and the
 * screen is not allowed to know how a workspace is chosen — only that one was.
 *
 * ## [revision] is the draft-clearing signal
 *
 * The user's ruling on the composer is "草稿就清空就行": a draft typed for one
 * workspace must not be sendable to another. [revision] is the *fact* that a new
 * session context has begun; the composer's unsent content now lives in this
 * ViewModel (`PiSessionViewModel.composerDraft`, [ComposerDraft]), so the clearing
 * happens here too — at the one place this state is published,
 * [PiSessionViewModel.publishWorkspaceState], through
 * `PiSessionViewModel.alignComposerToWorkspace`. The `>` rule in that method is the
 * whole ruling: **a switch clears, an alignment does not.**
 *
 * (Until this moved, the screen keyed its own `rememberSaveable` on this field. The
 * field is unchanged; only its reader is. What forced the move is in [ComposerDraft]:
 * the pending images' base64 text was being written into the saved instance state,
 * and a phone photo is past Binder's transaction limit on its own.)
 *
 * It is bumped **once per successful switch** — and also when the startup
 * reconcile has to move the process back to the default workspace, because that is
 * a different session context too even though the user did not press anything. It
 * is never bumped for a switch that failed or was refused, because nothing about
 * the session changed.
 */
@Immutable
data class WorkspaceState(
    /** The current project's identity (directory name under `/root/projects`, or absolute host path). */
    val name: String = WorkspaceStore.DEFAULT_NAME,
    /** Human-facing display name (`Default Project` / real folder name / custom label). */
    val displayName: String = app.pi.runtime.WorkspaceChoice.displayName(WorkspaceStore.DEFAULT_NAME, null),
    /** Canonical guest cwd as seen by Pi (`/root/projects/default`, `/storage/emulated/0/...`, etc.). */
    val guestPath: String = GuestWorkspacePath.DEFAULT_GUEST,
    /** The host directory, for a screen that wants to show it. Null if not resolvable. */
    val hostPath: String? = null,
    /** True when the project lives outside `/root/projects`. */
    val isExternal: Boolean = false,
    /** Bumped on every successful switch; see the class KDoc. Starts at 0. */
    val revision: Int = 0,
    /**
     * Why the current project is not the stored choice, when the stored choice
     * was unusable. Shown to the user once; null on the normal path.
     */
    val note: String? = null,
)

/**
 * The outcome of a workspace switch.
 *
 * Four shapes, and they exist so the screen can say the right thing without
 * inspecting engine internals: a refusal changed nothing, a failure changed the
 * engine but not the workspace, and only [Ok] means "you are now in the new one".
 *
 * @see PiSessionViewModel.switchWorkspace
 */
@Immutable
sealed interface WorkspaceSwitch {
    /**
     * The engine is now running in [name].
     *
     * @param interruptedTurn true when a turn was in flight and the switch
     *        deliberately killed it (`allowInterrupt`). The screen asked first
     *        ([PiSessionViewModel.wouldInterruptTurn]) and the ViewModel posts the
     *        warning notice after, so this is only the machine-readable half of a
     *        warning the user has already had twice.
     */
    data class Ok(val name: String, val interruptedTurn: Boolean) : WorkspaceSwitch

    /** [name] was already current; the engine was not touched. */
    data class AlreadyCurrent(val name: String) : WorkspaceSwitch

    /**
     * **Nothing changed.** The target is not a workspace we own, is not writable,
     * or a turn is running and the caller did not accept interrupting it. The old
     * engine is still running in the old workspace.
     */
    data class Refused(val message: String) : WorkspaceSwitch

    /**
     * The switch was attempted and did not complete. [rolledBackTo] names the
     * workspace the engine was put back into, or null when it could not be
     * restarted at all — in which case [message] and [detail] are the only
     * description of a stopped engine, and the persisted choice was never changed.
     */
    data class Failed(
        val message: String,
        val detail: String? = null,
        val rolledBackTo: String? = null,
    ) : WorkspaceSwitch
}

/**
 * A navigation the ViewModel asks the UI to perform.
 *
 * Requested through state rather than a callback because the action that needs
 * it usually ends in a coroutine after an RPC answer (`switch_session`, a
 * palette row) — by then there is no composable on the stack to call. pi itself
 * has no navigation API at all, so this vocabulary is the app's own and belongs
 * to the layer that knows the answer arrived.
 *
 * Only [Chat] and [Settings] name a top-level destination — the vocabulary and
 * `PiDestination` are kept in step on purpose, so a request can never ask for a
 * destination the app does not have. Everything else here raises an overlay or
 * focuses a screen.
 *
 * 工作区 is deliberately absent for that reason: nothing in the app asks to *go*
 * there (the sessions page and the chat 「⋯」 menu are the two doors), so there is
 * no request for it. It used to be named by a `Workbench` member whose one
 * consumer was the chat composer's
 * terminal chip — removed with the chip when the terminal became a settings row.
 */
@Immutable
sealed interface NavRequest {
    /**
     * Open the session list over the current destination — **and nothing else**.
     *
     * This replaced a `Sessions` member that switched to a 会话 *destination*.
     * The list is a selector, not a place (`03-navigation-decision.md`), and once
     * it became an overlay the request had to stop moving the destination: which
     * session the user is in is answered by picking a row, not by the picker
     * appearing.
     *
     * ## Why `/resume` does not switch to 对话 first either
     *
     * `/resume` is one of this member's callers, and it was worth deciding once
     * rather than per call site: the palette row is typed **in the composer**, so
     * the user is already on 对话 with the session they intend to leave in front of
     * them. Switching destinations first would rebuild the transcript and move the
     * ground under the list they are about to read, for no gain — and if they pick a
     * row, the pick moves them then, which is exactly the moment the move carries
     * information. The app-bar entry does the same thing for the same reason.
     */
    data object SessionList : NavRequest

    data object Chat : NavRequest

    /**
     * The full-screen terminal, over whatever destination is active.
     *
     * This is what was `Workbench`. The rename is the point: the old name meant
     * 「去工作区」, which was true while the terminal *was* the 工作区 destination,
     * and became a lie the moment that destination turned into the project
     * overview. The terminal is not a place in the app; it is the fallback surface
     * for the handful of extension APIs the RPC path cannot carry, and the settings
     * home's one row is now the only door to it (`03-navigation-decision.md`).
     *
     * Reached from the settings row, which is why it is a request at all rather
     * than a callback: the row lives several composables down inside
     * [app.pi.ui.settings.PiSettingsStack], and the overlay it raises belongs to
     * `PiRoot`.
     */
    data object Terminal : NavRequest

    /** Open or focus a terminal tab directly inside a specific guest directory (e.g. from Project & Files). */
    data class TerminalAt(val guestCwd: String) : NavRequest

    data object Settings : NavRequest

    /**
     * The settings destination, positioned on one key.
     *
     * pi has no navigation API, so this vocabulary is the app's own. It exists
     * for the one built-in command that opens a *selector* pi implements inside
     * its TUI overlay: `/scoped-models` calls `showModelsSelector()`
     * (`interactive-mode.ts:2975-2978`; the method at `:5024`), which is a
     * different component from the plain `/model` picker (`showModelSelector`,
     * `:4987`) and what it toggles is persisted as `settings.enabledModels`
     * (`settings-manager.ts:1316-1326`). That key is a row in this app
     * (`PiSettingsRegistry.kt:355`), so the faithful mapping of "open the
     * scoped-models selector" is "open settings on that row".
     */
    data class SettingsFocus(val key: String) : NavRequest

    /** The session tree overlay (pi's `/tree`). */
    data object SessionTree : NavRequest
}

/**
 * One `bash` run, as the GUI needs to draw it.
 *
 * pi records a finished run as a `BashExecutionMessage` in the session
 * (`agent-session.ts` `recordBashResult`) and streams output as
 * `bash_execution_update` while it runs (`:3027`), but it emits **no event for
 * the result itself** — the only place the final `BashResult` appears is the
 * `bash` command's own response (`rpc-mode.ts:563-584`). This state is
 * therefore assembled from both: deltas from the event stream, the final fields
 * from the awaited response.
 */
@Immutable
data class BashRun(
    val command: String,
    /** pi's `!!` prefix: the output is not added to the model's context. */
    val excludeFromContext: Boolean,
    val output: String = "",
    val running: Boolean = true,
    /** Null while running, and for a run pi reports as cancelled. */
    val exitCode: Int? = null,
    val cancelled: Boolean = false,
    val truncated: Boolean = false,
    val fullOutputPath: String? = null,
    val fullOutputError: String? = null,
)

/**
 * A finished `/export` the user has not taken delivery of yet.
 *
 * pi writes an export into the user's own cwd and reports the path
 * (`interactive-mode.ts:6060-6075`, default destination
 * `core/export-html/index.ts:274-281`); this app's equivalent destination is its
 * private workspace, where nothing outside the app can open it. The file is the
 * deliverable, so the screen needs one more thing than "it worked": something to
 * hand to Download or the share sheet. This value is that handle — it exists
 * between the export and the user's choice, and it is the only reason the app
 * keeps a path to its own artifact in state.
 *
 * ## 一次导出是两份
 *
 * HTML 给人看/分享，**导不回来**（不是 pi 的会话格式）；所以同一份导出里还带着**会话文件本身**
 * —— 逐字节复制、连名字都不改，那份才是能 `importFromJsonl` 导回来的。
 *
 * [ExportedFile.path] 是 App 私有目录里的绝对路径，**从不渲染**：用户可见文案不出现内部目录。
 * [ExportedFile.name] 是用户看得到的文件名，也是交付时用的 Download 文件名。
 */
@Immutable
data class ExportedSession(val files: List<ExportedFile>) {
    /** 行上显示的那一行：两份的文件名并排，`.html` / `.jsonl` 一眼分清。 */
    val name: String get() = files.joinToString(" ＋ ") { it.name }
}

/** [ExportedSession] 里的一份产物（HTML 或那份逐字节复制的会话文件）。 */
@Immutable
data class ExportedFile(
    /** 文件名，也是交付时的 Download 文件名。 */
    val name: String,
    /** What the delivery channel calls the file — see `SessionExportNaming`. */
    val mimeType: String,
    /** Absolute path inside the app's private workspace. Not user-visible. */
    val path: String,
)

/**
 * App-local UI preferences: the settings whose only reader is this app.
 *
 * Every one of these keys is declared by the settings registry and by nothing
 * else, so before this type existed the rows wrote a JSON value that no code
 * ever consulted — a switch that looks like it works and cannot. They are read
 * here once and published through [UiState.prefs] so the transcript and the theme
 * actually follow them.
 *
 * `hideThinkingBlock` is the one exception: it is **pi's own** setting
 * (`core/settings-manager.ts:119`, `:962`), the registry row only mirrored it,
 * and the transcript was never told about it.
 *
 * The four `app.terminal.*` keys are siblings of these and deliberately not
 * repeated here: `ui/terminal/TerminalSettings.kt` is their consumer, so a second
 * reader in the ViewModel would be a second truth about the same key. (Their 设置
 * rows were deleted with the 终端与 Shell group; the keys still work when a
 * `settings.json` names them.)
 */
/** Reason a backward SDK history page request failed (shown as a clean retry pill). */
@Immutable
data class HistoryStop(val reason: String)

/**
 * Active-branch backward pagination cursor driven directly by `sdk-host` `session.entries`
 * (`sessionManager.getBranch()`):
 *  - Normal conversations (≤ 120 entries, ≤ 6 MB) arrive in one shot with [reachedStart] = true.
 *  - Very long or image-heavy sessions load the newest page immediately and silently auto-prepend
 *    older active-branch pages as the user scrolls near the top, without ever losing newly chatted
 *    live rows or leaking abandoned `/tree` branches.
 */
@Immutable
data class HistoryCursor(
    /** Oldest loaded entry id on the active branch (`null` when at root or empty). */
    val nextBeforeId: String? = null,
    /** True when the active branch root is already loaded — no earlier pages exist. */
    val reachedStart: Boolean,
    /** True while an older active-branch page is currently in flight. */
    val loading: Boolean = false,
    /** Non-null only when the last page request failed (allows manual retry without loop). */
    val stop: HistoryStop? = null,
    /** Total entries on the active branch as reported by `sdk-host`. */
    val totalBranchEntries: Int = 0,
) {
    /** Whether scrolling near the top should automatically fetch the next older page. */
    val hasEarlier: Boolean get() = !reachedStart && !loading && stop == null && !nextBeforeId.isNullOrEmpty()

    /** Only show a subtle top banner while actively loading or when a retryable error occurred. */
    val showsTopStatus: Boolean get() = !reachedStart && (loading || stop != null)
}

@Immutable
data class UiPrefs(
    /**
     * Complete modular editorial typography profile resolved once from `app.appearance.fontSize`,
     * `app.appearance.typography`, `app.appearance.proseFont`, `app.appearance.codeFont`, and
     * `app.appearance.codeLigatures`. Structural equality lets Compose `remember` skip rebuilds
     * when preferences are unchanged.
     */
    val typographyProfile: PiTypographyProfile = PiTypographyProfile.Default,
    /**
     * `app.appearance.showTimestamps`, **default off**. It gates three things: the clock on
     * the user's own bubble, the clock at the end of a notice line, and the date separators
     * `ChatScreen` inserts between days. The first two were unconditional until this switch
     * was made to mean something — which is what made the row look broken.
     */
    val showTimestamps: Boolean = false,
    val thinkingCollapsedByDefault: Boolean = true,
    val expandToolsByDefault: Boolean = false,
    /** Isolated tool & process presentation mode: `"cards"` (classic default) or `"compact"` (Compact Trace). */
    val toolDisplayMode: String = app.pi.ui.chat.activity.ActivityDisplayMode.CARDS,
    /** pi's `hideThinkingBlock`. */
    val hideThinkingBlock: Boolean = false,
    /**
     * Pi 1.6.1 `notices.compactionCosts` (migrated automatically from legacy `showCacheMissNotices`),
     * default `false`. Controls the compaction / branch-summary billed cost line.
     */
    val showCompactionCostNotices: Boolean = false,
)

/**
 * The composer's unsent content: the text in the editor, and the images staged for
 * the message that has not been sent yet.
 *
 * ## Why this is not `rememberSaveable` — the crash this type exists to prevent
 *
 * Both halves used to be `rememberSaveable` in `ChatScreen`, and the attachments
 * went into the saved state as their **base64 text** (the `AttachmentListSaver` that
 * was deleted with this move). What `ChatScreen` stages is now compressed to pi's own
 * inline limits — longest edge 2000, base64 under 4.5 MB per image — and one message's
 * images are budgeted **together** against the framing cap (`AttachmentBudget`:
 * `JsonlFramer.DEFAULT_MAX_RECORD_CHARS` − 64 KiB ≈ **63.94 MiB of base64**, i.e.
 * ≈ 47.95 MB of bytes, or 14 pi-maximum images). That budget is what makes this type
 * necessary rather than optional: the smallest contribution one image can make to the
 * Bundle is still megabytes of text, and a legal message is now up to fourteen of them,
 * while Binder's per-transaction limit is ~1 MB — so the *first* image was already over it.
 *
 * `rememberSaveable` does not write those strings to a file. They go to
 * `androidx.compose.ui.platform.DisposableSaveableStateRegistry`, which registers a
 * `SavedStateRegistry` provider whose answer is
 * `SaveableStateRegistry.performSave().toBundle()` — `Bundle.putParcelableArrayList`
 * of exactly those strings (verified in the bytecode of `ui-android:1.12.1`,
 * `DisposableSaveableStateRegistry_androidKt.toBundle`) — and that Bundle is the
 * Activity's saved instance state, which `ActivityThread` hands to the system server
 * **over Binder**. Binder's per-transaction limit is ~1 MB, so as soon as the screen
 * was stopped with one image staged, the write blew the limit and the process was
 * killed. The picker is what stops it, which is the reported shape exactly:
 * 选一张不发送没事 (staged state is still empty when the picker opens the first time),
 * 再选第二张就退出软件 (the first image's base64 is in the saved state when the picker
 * opens the second time). A rotation with one image staged crashed the same way.
 *
 * ## Why the ViewModel holds it
 *
 * Everything the user keeps survives here, and **none of it is ever serialised**.
 * `AndroidViewModel` lives as long as the Activity's `ViewModelStore`, so
 *  - 切到工作区 / 设置 and back keeps the text and the images — which is the ruling
 *    D28/D30 actually makes ("切走之前是什么样，切回来什么样就可以了",
 *    `design/ui-refactor/07-construction-decisions.md:184`, `:194`), now kept by the
 *    ViewModel instead of by `PiRoot`'s `SaveableStateHolder`; and
 *  - a rotation keeps them (a config change does not clear the store); and
 *  - the saved instance state never sees them, whatever their size.
 *
 * What is given up is the restore **after process death**. That part was incidental:
 * D28's ruling is about a destination switch, and the Bundle was only ever the
 * mechanism, not the requirement. It is also the half that cannot be kept — the
 * Bundle is the one thing that survives process death, and it is exactly the thing
 * that cannot hold these bytes. Saving the *text* alone (it is small) was considered
 * and rejected: it would leave the staged images to vanish while the text stayed,
 * which reads as the app having eaten the pictures.
 *
 * ## Clearing
 *
 * "草稿就清空就行": a workspace switch ends the session context the text was typed
 * for, so both halves are emptied on a switch and only on a switch —
 * [PiSessionViewModel.alignComposerToWorkspace].
 *
 * The two values are Compose snapshot state rather than `StateFlow`s because they are
 * per-keystroke: a `UiState` copy per character would recompose the whole transcript
 * for a text field that lives above it.
 */
/**
 * A non-image file staged for the next message (already streamed into `<workspace>/attachments/`).
 * Displayed as a removable chip alongside image thumbnails instead of dumping bare paths into draft text.
 */
@Immutable
data class StagedFile(
    /** Workspace-relative path handed to Pi, e.g. `attachments/report.pdf`. */
    val relativePath: String,
    /** Clean filename shown on the chip, e.g. `report.pdf`. */
    val displayName: String,
    /** Copied file size in bytes. */
    val sizeBytes: Long,
    /** Host absolute path so removing the chip before sending can clean up the unused copy. */
    val hostPath: String? = null,
)

class ComposerDraft {
    /** The editor's text. */
    val text: MutableState<String> = mutableStateOf("")

    /** The images staged for the next message, in the order the user picked them. */
    val attachments: MutableState<List<PiImage>> = mutableStateOf(emptyList())

    /** Non-image files copied into `<workspace>/attachments/` and staged for the next message. */
    val files: MutableState<List<StagedFile>> = mutableStateOf(emptyList())

    /** 文字、待发图片与待发文件一起清空；`发送` 与用户主动清空走它，**工作区切换不走**。 */
    fun clear() {
        text.value = ""
        attachments.value = emptyList()
        files.value = emptyList()
    }
}
