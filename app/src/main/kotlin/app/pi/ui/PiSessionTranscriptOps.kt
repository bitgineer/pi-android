package app.pi.ui

import app.pi.concurrency.rethrowIfCancellation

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
 * Republish the engine's projection into [UiState].
 *
 * Two rendering-review defects are fixed here, both in the app's own layer:
 *
 *  - **F2**: a tool card must not keep claiming "运行中" after the turn it
 *    belonged to has ended. pi closes every pending tool with
 *    `updateResult({isError:true})` when a turn stops for `aborted`/`error`
 *    (`interactive-mode.ts:3294-3302`), and the reducer now does the same on
 *    `message_end` (the `PiEvent.MessageEnd` arm of `TranscriptReducer.onEvent`
 *    calls `TranscriptReducer.failTurn`),
 *    so what remains uncovered is the path pi never models: **the engine was
 *    killed or restarted mid-turn**, where no `message_end` ever arrives. The
 *    pending rows are therefore closed here, and the card says the turn ended
 *    without a result instead of looking like a hang. Scope, exactly: only a
 *    row still at `ToolStatus.Pending` is touched — `status` becomes
 *    `ToolStatus.Error` / `isError = true`, and `output` is filled **only when
 *    it is empty** (`ifEmpty`), so a result the reducer already wrote is never
 *    replaced.
 *  - **F7**: the engine publishes the rows that actually moved
 *    (`PiEngineSession.TranscriptPublication.changedIndices`, an identity diff
 *    it already has to compute), so this function updates those indices instead
 *    of copying the whole list and diffing it here. The old check — "scan every
 *    row, skip the copy when none moved" — was an O(n) scan per streamed delta,
 *    which is what F7/RR-P7 asked to remove.
 *
 * ## Adopting wholesale, and why four cases do
 *
 * `changedIndices` describes the engine's *previous* snapshot, so it is only
 * usable while this consumer is exactly one publication behind holding those
 * same rows ([appliedRevision] is that bookkeeping):
 *
 *  1. [PiEngineSession.TranscriptPublication.replaced] — the list was rebuilt
 *     (`seedHistory`) and indices mean nothing;
 *  2. `revision != pub.revision - 1` — a `StateFlow` conflates and the engine
 *     publishes from its own reader thread, so a gap is normal and the only
 *     safe move is to adopt the rows again;
 *  3. the streaming flag flipped — the F2 projection below rewrites *every*
 *     pending tool card, which no per-index list can describe;
 *  4. this list is shorter than `pub.rows` — it is behind, and the missing
 *     tail would otherwise be dropped.
 *
 * **Work is decided by `changedIndices`, never by `change`.** F8's throttled
 * `tool_execution_update` mutates its row and answers `TranscriptChange.None`
 * on purpose (the throttle branch of `TranscriptReducer.onToolUpdate`), so a
 * `null`-looking change can
 * still carry a row: branching on the change kind would freeze that row's
 * streamed output forever.
 *
 * When there is no row work at all, the list is left alone but [UiState] is
 * still rewritten: the revision always advances, so a publication that carried
 * only `usage` or `thinkingLevel` still wakes its readers (that wake-up is what
 * a future usage row depends on). `StateFlow` drops an assignment that is
 * `equals` to the current value, so this costs a comparison, not a
 * recomposition, when nothing moved.
 *
 * No turn-outcome row lives here any more: the reducer appends it from
 * `stopReason` itself (`TranscriptReducer.failTurn`), and every event publishes
 * except the tool updates F8 throttles away (`PiEngineSession.foldEvent`), so
 * keeping a second copy in the ViewModel
 * would have rendered the same failure twice, with different wording.
 */
internal fun PiSessionViewModel.syncTranscript(engine: PiEngineSession, pub: PiEngineSession.TranscriptPublication) {
    val previous = _state.value
    // An interrupted turn: a tool still pending can never receive its result
    // now.
    val interrupted = !pub.streaming && pub.rows.any { it is ToolCall && it.status == ToolStatus.Pending }
    val fullProbe = pub.replaced || appliedRevision != pub.revision - 1
    val adopt = fullProbe ||
        previous.streaming != pub.streaming ||
        previous.transcript.size < pub.rows.size

    val transcript = when {
        // `projectRow` is the identity unless `interrupted`, and adopting the
        // engine's snapshot as-is is safe because `rows` is documented
        // immutable and nothing below mutates a list in place. When `!interrupted`,
        // even incremental delta publications can adopt `pub.rows` directly in O(1)
        // without copying the whole list a second time on every 33ms streaming frame.
        adopt -> if (interrupted) pub.rows.map { row -> projectRow(row, true) } else pub.rows

        pub.changedIndices.isNotEmpty() -> if (!interrupted) {
            pub.rows
        } else {
            applyChanged(
                current = previous.transcript,
                rows = pub.rows,
                changedIndices = pub.changedIndices,
                interrupted = true,
            )
        }

        else -> previous.transcript
    }

    // The marker only moves once the list above is built from this revision:
    // if anything between here and the assignment could throw, the next
    // publication would still be treated as a gap and adopt wholesale.
    _state.update { s -> s.copy(
        transcript = transcript,
        revision = pub.revision,
        streaming = pub.streaming,
        // The latest assistant usage, published so the UI can read it.
        //
        // It has **no reader in the transcript any more**: the status row's
        // `latestUsage` parameter — which this comment used to name — was deleted
        // when the row was re-laid out to v2's own readings, and the row itself is
        // now folded into the composer's context ring and the 会话信息 sheet. Its
        // three fields (`input` / `cacheRead` / `cacheWrite`) are pi's inputs to
        // the cache-hit rate (`components/footer.ts:95-98`: `cacheRead ÷ (input +
        // cacheRead + cacheWrite)`), which is what the sheet's 命中率 row reads.
        // The reducer is still its writer (`TranscriptReducer.lastUsage`).
        lastUsage = engine.transcript.lastUsage,
        // The turn's own accounting, on the same publication (see `turnUsage`).
        turnUsage = engine.transcript.turnUsage,
    ) }
    appliedRevision = pub.revision
    if (fullProbe) {
        probeEntryTypes(transcript)
    } else if (pub.changedIndices.isNotEmpty()) {
        probeEntryTypes(transcript, pub.changedIndices)
    }
    // `streaming` moved, which is one of the two inputs to "does the CPU have to
    // stay awake" (`reportWakeLockNeed`). Change-gated there, so this costs one
    // field comparison per publication — not a notification per streamed token.
    reportWakeLockNeed()
}

/**
 * The F2 projection for one row: a tool card the engine never closed (the
 * process died mid-turn) is reported as interrupted rather than left saying
 * "运行中". See [syncTranscript].
 */
internal fun PiSessionViewModel.projectRow(item: TranscriptItem, interrupted: Boolean): TranscriptItem =
    if (interrupted && item is ToolCall && item.status == ToolStatus.Pending) {
        item.copy(
            status = ToolStatus.Error,
            isError = true,
            output = item.output.ifEmpty { tr("回合已结束，未收到工具结果（被停止或出错）", "Turn ended without a tool result (aborted or failed)") },
        )
    } else {
        item
    }

/**
 * Apply [changedIndices] to [current], projecting each row first.
 *
 * The engine's indices are ascending and always valid in [rows]
 * (`PiEngineSession.diffIndices` diffs against its own previous snapshot): an
 * index below the consumer's length is a replacement, one at or past it is an
 * append — which is why the list is grown rather than indexed blindly.
 */
internal fun PiSessionViewModel.applyChanged(
    current: List<TranscriptItem>,
    rows: List<TranscriptItem>,
    changedIndices: List<Int>,
    interrupted: Boolean,
): List<TranscriptItem> {
    val next = current.toMutableList()
    for (index in changedIndices) {
        val row = projectRow(rows[index], interrupted)
        if (index < next.size) next[index] = row else next.add(row)
    }
    return next
}

internal fun PiSessionViewModel.onEvent(event: PiEvent) {
    when (event) {
        is PiEvent.QueueUpdate -> _state.update { s -> s.copy(
            queueSteering = event.steering.size,
            queueFollowUp = event.followUp.size,
            queueSteeringTexts = event.steering,
            queueFollowUpTexts = event.followUp,
        ) }

        // The window in which pi refuses a plain `prompt`
        // (`core/agent-session.js:1619`). Kept
        // here rather than read off the transcript reducer (which draws the
        // compaction card) because the *send* path is what needs it, and the
        // reconciliation in [refreshState] is what heals a dropped event.
        is PiEvent.CompactionStart -> setCompacting(true)
        is PiEvent.CompactionEnd -> setCompacting(false)

        // A turn that ends for a reason other than "stop"/"toolUse" is not a
        // finished answer, and pi says so under the partial text
        // (`components/assistant-message.ts:182-200`). The reducer renders that
        // row itself from `stopReason` now (`TranscriptReducer.failTurn`), and
        // every event publishes — except the `tool_execution_update` chunks F8
        // throttles away (`PiEngineSession.foldEvent`), whose rows the reducer
        // already holds — so nothing is projected here. This branch exists only
        // so the decision is visible where the old duplicate row used to be
        // built.
        is PiEvent.MessageEnd -> Unit

        // An extension that throws is otherwise invisible: pi reports it as
        // this event and nothing else, so a broken extension looks exactly
        // like an extension that chose to do nothing. The transcript reducer
        // already turns it into an `ErrorText` row (protocol/.../Transcript.kt), which
        // is only visible on the Chat destination — hence the snackbar too.
        // Both name the extension from `extensionPath` so a failure is
        // attributable; the reducer and this notice share the wording.
        is PiEvent.ExtensionError -> {
            _state.update { s -> s.copy(lastError = event.message) }
            pushNotice(
                message = extensionErrorHeadline(event.extensionPath) + "：" +
                    (event.message?.takeIf { it.isNotBlank() } ?: tr("pi 没有给出详情", "No details provided by pi")),
                tone = Notice.Tone.Error,
            )
        }

        // `set_thinking_level` clamps silently (`agent-session.ts`
        // `setThinkingLevel`), so this event — not the requested value — is
        // the truth. pi advertises the twin `thinking_level_changed` on the
        // wire precisely because `thinking_level_select` is extension-only.
        is PiEvent.ThinkingLevelChanged -> {
            val level = event.level
            if (!level.isNullOrBlank()) {
                _state.update { s -> s.copy(
                    meta = s.meta.copy(thinkingLevel = level),
                ) }
            }
        }

        // pi's rename path: `set_session_name` emits this, and it also fires
        // when an extension renames the session (`agent-session.ts:159`).
        is PiEvent.SessionInfoChanged -> _state.update { s -> s.copy(
            meta = s.meta.copy(sessionName = event.name?.takeIf { it.isNotBlank() }),
        ) }

        // An extension's own entry (`pi.appendEntry`) — the documented way to
        // keep extension state across restarts. Nothing to do here: the engine
        // already routes `entry_appended` through the reducer
        // (`PiEngineSession.foldEvent` folds it), and it bumps its revision for
        // every event it publishes, so the projection below republishes on its
        // own. Projecting a second time from this branch
        // (F5 in `docs/rendering-review.md`) would render every such entry
        // twice the moment the reducer gains a case for `custom` entries.
        is PiEvent.EntryAppended -> Unit

        // pi streams a running `bash` command as deltas and emits nothing else
        // until the response; accumulate here so the panel grows live.
        //
        // **The accumulation is a builder and the publication is throttled**, for the
        // two costs that made a chatty command (`yes`, a build log) stall the frame
        // thread:
        //
        //  - `current.output + delta` rebuilt the whole accumulated string per chunk,
        //    which is quadratic in the output's length: measured on a desktop JVM,
        //    ~2.4 s of CPU to accumulate 1 MiB from 200-char chunks. A builder appends
        //    in place and only `toString()`s at publication time.
        //  - every chunk published a new `UiState`, so the panel's single `Text` was
        //    re-laid out over the whole output per chunk. `TranscriptReducer` already
        //    has this exact rule for tool output (F8,
        //    `protocol/.../Transcript.kt` `TOOL_UPDATE_THROTTLE_MS`); bash had none.
        //
        // Nothing is lost by waiting: the deltas all land in the builder, and the
        // `bash` response replaces the whole output when the command ends
        // (`runBash`), so the tail cannot be dropped by a coalesced publication.
        //
        // The builder is also **bounded at the tail**, at the same number pi truncates
        // its own panel and its `bash` response at ([BASH_OUTPUT_MAX_CHARS],
        // `bash-execution.js:93-98`). Without that, a long-running command
        // (`!yes`, a build log) grew a `String` and a `Text` without any ceiling at
        // all; with it the panel shows the same window pi would, and nothing is
        // hidden about it — a trim sets `truncated`, which is the flag `BashPanel`
        // already turns into its 「输出被截断」 sentence.
        is PiEvent.BashExecutionUpdate -> {
            val delta = event.delta.orEmpty()
            val current = _state.value.bash ?: return
            if (delta.isEmpty()) return
            val trimmed = appendTailBounded(bashStream, delta, BASH_OUTPUT_MAX_CHARS)
            if (trimmed) bashStreamTrimmed = true
            val now = SystemClock.elapsedRealtime()
            if (lastBashPublishAt != 0L && now - lastBashPublishAt < TOOL_UPDATE_THROTTLE_MS) {
                return
            }
            lastBashPublishAt = now
            val outputSnapshot = bashStream.toString()
            val trimmedSnapshot = bashStreamTrimmed
            _state.update { s ->
                val latestBash = s.bash ?: return@update s
                s.copy(
                    bash = latestBash.copy(
                        output = outputSnapshot,
                        // Sticky for this run: once the front has been dropped the panel
                        // is showing a window, and a later publication that happens not to
                        // trim must not take the sentence away again. The `bash` response
                        // replaces the whole run at the end, so pi's own answer (and its
                        // own `fullOutputPath`) wins then.
                        truncated = latestBash.truncated || trimmedSnapshot,
                    ),
                )
            }
        }

        // 宿主已在 `agent_settled` 上自动推送完整 `state` 快照（含最新 model、thinkingLevel、
        // availableThinkingLevels、contextUsage、tokens、cost 与 messageCounts），经 `hostStateJob`
        // 自动折叠到 `_state.meta` 与 `_state.stats`；此处不再补发重复的 `session.snapshot` /
        // `session.stats` 往返，仅在扩展动态注册命令时刷新命令表。
        is PiEvent.AgentSettled -> {
            viewModelScope.launch {
                refreshCommands()
            }
        }

        is PiEvent.Response -> {
            val err = event.error
            val cmd = event.command
            if (!event.success && err != null && cmd != null) {
                _state.update { s -> s.copy(lastError = "$cmd: $err") }
                pushNotice(err, Notice.Tone.Error)
            }
        }

        else -> Unit
    }
}

/**
 * Rebuild the transcript directly from the official Pi SDK active branch (`session.entries`
 * with `branchOnly = true`, backed by `sessionManager.getBranch()`).
 *
 *  - For ordinary conversations (≤ [PiSessionViewModel.HISTORY_PAGE_ENTRIES] entries and ≤ [PiSessionViewModel.HISTORY_PAGE_CHARS]),
 *    the entire active branch arrives in one fast SDK call (`reachedStart = true`).
 *  - For giant or multi-image sessions, the newest bounded page lands immediately and older
 *    active-branch pages silently auto-prepend via [expandEarlierHistory] as the user scrolls
 *    near the top — never leaking abandoned `/tree` branches, never wiping newly chatted live
 *    messages, and completely independent of Ubuntu vs Termux host file paths.
 */
internal suspend fun PiSessionViewModel.replayHistory(engine: PiEngineSession, brandNew: Boolean = false) {
    historyLoadJob?.cancel()
    historyLoadJob = null
    if (brandNew) {
        engine.seedHistory(emptyList())
        _state.update { s ->
            s.copy(
                history = HistoryCursor(
                    nextBeforeId = null,
                    reachedStart = true,
                    totalBranchEntries = 0,
                ),
            )
        }
        syncTranscript(engine, engine.publication.value)
        return
    }
    val page = try {
        engine.api.getBranchPage(
            beforeId = null,
            limit = PiSessionViewModel.HISTORY_PAGE_ENTRIES,
            maxChars = PiSessionViewModel.HISTORY_PAGE_CHARS,
        )
    } catch (e: HostCommandException) {
        fail(tr("读取会话内容失败：${e.reason}。", "Failed to read session: ${e.reason}."))
        return
    } catch (e: Exception) {
        e.rethrowIfCancellation()
        fail(tr("引擎没能返回这个会话的内容，可以重新打开这个会话再试一次。", "Engine did not return session contents. Reopen the session and try again."))
        return
    }
    engine.seedHistory(page.entries)
    _state.update { s ->
        s.copy(
            history = HistoryCursor(
                nextBeforeId = page.nextBeforeId,
                reachedStart = !page.hasMore,
                totalBranchEntries = page.totalCount,
            ),
        )
    }
    syncTranscript(engine, engine.publication.value)
}

/**
 * Fetch the previous page of the **active branch** strictly before [HistoryCursor.nextBeforeId]
 * from `sdk-host` and losslessly prepend it ahead of the current transcript via
 * [PiEngineSession.prependHistory].
 *
 * Safe while the user is chatting or while the assistant is streaming at the tail: never clears
 * newly sent messages, never cancels streaming deltas, and never pulls in abandoned `/tree`
 * branches.
 */
internal fun PiSessionViewModel.expandEarlierHistoryImpl() {
    val engine = session ?: return
    val cursor = _state.value.history ?: return
    val beforeId = cursor.nextBeforeId
    if (cursor.reachedStart || cursor.loading || beforeId.isNullOrEmpty()) return
    if (_state.value.engine != PiEngineSession.EngineState.Ready &&
        _state.value.engine != PiEngineSession.EngineState.Busy
    ) {
        return
    }
    _state.update { s -> s.copy(history = cursor.copy(loading = true, stop = null)) }
    historyLoadJob?.cancel()
    historyLoadJob = viewModelScope.launch {
        val page = try {
            engine.api.getBranchPage(
                beforeId = beforeId,
                limit = PiSessionViewModel.HISTORY_PAGE_ENTRIES,
                maxChars = PiSessionViewModel.HISTORY_PAGE_CHARS,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: HostCommandException) {
            _state.update { s ->
                s.copy(
                    history = s.history?.copy(
                        loading = false,
                        stop = HistoryStop(tr("读取更早记录失败：${e.reason}", "Failed to load earlier history: ${e.reason}")),
                    ),
                )
            }
            return@launch
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            val detail = e.message?.trim()?.take(100)?.takeIf { it.isNotEmpty() }
            val msg = if (detail != null) {
                tr("读取更早记录失败：$detail", "Failed to load earlier history: $detail")
            } else {
                tr("读取更早记录失败，点此重试", "Failed to load earlier history; tap to retry")
            }
            _state.update { s ->
                s.copy(history = s.history?.copy(loading = false, stop = HistoryStop(msg)))
            }
            return@launch
        }
        if (session !== engine || _state.value.history?.nextBeforeId != beforeId) return@launch
        if (page.entries.isNotEmpty()) {
            engine.prependHistory(page.entries)
        }
        _state.update { s ->
            if (s.history?.nextBeforeId != beforeId) {
                s
            } else {
                s.copy(
                    history = HistoryCursor(
                        nextBeforeId = page.nextBeforeId,
                        reachedStart = !page.hasMore || page.entries.isEmpty(),
                        loading = false,
                        stop = null,
                        totalBranchEntries = page.totalCount,
                    ),
                )
            }
        }
        syncTranscript(engine, engine.publication.value)
    }
}

/**
 * Load all remaining older active-branch pages in one smooth batch so tapping "Scroll to top"
 * reaches the real beginning of the conversation in a single tap instead of stepping page by
 * page. Bounded by [PiSessionViewModel.HISTORY_JUMP_TOP_MAX_CHARS] so gigantic base64-image sessions stay OOM-safe.
 */
internal fun PiSessionViewModel.loadAllEarlierHistoryImpl() {
    val engine = session ?: return
    val cursor = _state.value.history ?: return
    val initialBeforeId = cursor.nextBeforeId
    if (cursor.reachedStart || initialBeforeId.isNullOrEmpty()) return
    if (_state.value.engine != PiEngineSession.EngineState.Ready &&
        _state.value.engine != PiEngineSession.EngineState.Busy
    ) {
        return
    }
    _state.update { s -> s.copy(history = cursor.copy(loading = true, stop = null)) }
    historyLoadJob?.cancel()
    historyLoadJob = viewModelScope.launch {
        var currentBeforeId: String? = initialBeforeId
        var totalCharsLoaded = 0L
        val collectedPagesNewestFirst = ArrayList<List<JsonObject>>()
        var reachedStart = false
        var lastTotalCount = cursor.totalBranchEntries
        var pageCount = 0

        while (!currentBeforeId.isNullOrEmpty() && pageCount < 25) {
            val page = try {
                engine.api.getBranchPage(
                    beforeId = currentBeforeId,
                    limit = PiSessionViewModel.HISTORY_PAGE_ENTRIES,
                    maxChars = PiSessionViewModel.HISTORY_PAGE_CHARS,
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: HostCommandException) {
                if (session !== engine) return@launch
                _state.update { s ->
                    val h = s.history
                    if (h == null || h.nextBeforeId != initialBeforeId) s
                    else s.copy(
                        history = h.copy(
                            loading = false,
                            stop = HistoryStop(tr("读取更早记录失败：${e.reason}", "Failed to load earlier history: ${e.reason}")),
                        ),
                    )
                }
                return@launch
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                if (session !== engine) return@launch
                val detail = e.message?.trim()?.take(100)?.takeIf { it.isNotEmpty() }
                val msg = if (detail != null) {
                    tr("读取更早记录失败：$detail", "Failed to load earlier history: $detail")
                } else {
                    tr("读取更早记录失败，点此重试", "Failed to load earlier history; tap to retry")
                }
                _state.update { s ->
                    val h = s.history
                    if (h == null || h.nextBeforeId != initialBeforeId) s
                    else s.copy(history = h.copy(loading = false, stop = HistoryStop(msg)))
                }
                return@launch
            }
            if (session !== engine || _state.value.history?.nextBeforeId != initialBeforeId) return@launch
            pageCount++
            lastTotalCount = page.totalCount
            if (page.entries.isNotEmpty()) {
                collectedPagesNewestFirst += page.entries
                totalCharsLoaded += withContext(Dispatchers.Default) {
                    var sum = 0
                    for (entry in page.entries) {
                        sum += entry.toString().length
                    }
                    sum
                }
            }
            if (!page.hasMore || page.entries.isEmpty() || page.nextBeforeId.isNullOrEmpty()) {
                reachedStart = true
                currentBeforeId = null
                break
            }
            currentBeforeId = page.nextBeforeId
            if (totalCharsLoaded >= PiSessionViewModel.HISTORY_JUMP_TOP_MAX_CHARS) {
                break
            }
        }

        if (session !== engine || _state.value.history?.nextBeforeId != initialBeforeId) return@launch
        if (collectedPagesNewestFirst.isNotEmpty()) {
            val chronological = ArrayList<JsonObject>()
            for (i in collectedPagesNewestFirst.lastIndex downTo 0) {
                chronological.addAll(collectedPagesNewestFirst[i])
            }
            engine.prependHistory(chronological)
        }
        _state.update { s ->
            if (s.history?.nextBeforeId != initialBeforeId) s
            else s.copy(
                history = HistoryCursor(
                    nextBeforeId = if (reachedStart) null else currentBeforeId,
                    reachedStart = reachedStart,
                    loading = false,
                    stop = null,
                    totalBranchEntries = lastTotalCount,
                ),
            )
        }
        syncTranscript(engine, engine.publication.value)
    }
}

/**
 * Host path of a guest session path, or null.
 *
 * The inverse of [guestSessionPath], and the same mapping the export's byte copy applies
 * ([exportedSessionFile]). The guards matter: `get_state`'s `sessionFile`
 * comes from pi, so a malformed or escaping value must not become an arbitrary
 * read — only a path under the guest's session directory that resolves inside
 * the host's is accepted, and only when it is a regular file.
 */
internal fun PiSessionViewModel.hostSessionFile(guestPath: String?): File? {
    val path = guestPath ?: return null
    val prefix = "${host.guestAgentDir}/sessions/"
    if (!path.startsWith(prefix)) return null
    val relative = path.removePrefix(prefix)
    if (relative.isEmpty() || relative.contains("..")) return null
    val root = File(host.paths().agentDir, "sessions")
    val file = File(root, relative)
    val rootPath = root.absolutePath
    val filePath = file.absolutePath
    if (filePath != rootPath && !filePath.startsWith(rootPath + File.separator)) return null
    if (!file.isFile) return null
    return file
}

