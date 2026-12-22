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
import app.pi.ui.PiSessionViewModel.UiState

/**
 * Refresh the `@` mention list for [prefix], the mention token the composer is
 * typing (see `PiFileMentions.prefixOf`).
 *
 * pi resolves these candidates with `fd` in its own process
 * (`packages/tui/src/autocomplete.ts:289-311`); this app has no such process, so
 * the lookup is a guest command (see [PiMentionSource]) and therefore costs a
 * process. Three consequences, all of them the caller's contract:
 *
 *  - the composer debounces before calling this, so a burst of keystrokes is not
 *    a burst of proot spawns;
 *  - only the newest request publishes a result ([mentionRequestId]); an answer
 *    that arrives after the user typed on is dropped rather than replacing the
 *    list with one for a prefix that is no longer on screen;
 *  - [PiMentionSource] runs them one at a time, so a superseded request that is
 *    still queued is skipped instead of being executed.
 */
internal fun PiSessionViewModel.requestMentionsImpl(prefix: String) {
    val id = autocompleteRepo.nextMentionSeq()
    viewModelScope.launch {
        val answer = mentionSource.query(prefix) { id != autocompleteRepo.currentMentionSeq() }
        if (id != autocompleteRepo.currentMentionSeq()) return@launch
        when (answer) {
            null -> Unit

            is MentionLookup.Candidates -> {
                autocompleteRepo.lastMentionFailure = null
                _state.update { s ->
                    s.copy(mentions = MentionList(query = prefix, items = answer.items))
                }
            }

            is MentionLookup.Unavailable -> {
                if (_state.value.mentions != null) {
                    _state.update { s -> s.copy(mentions = null) }
                }
                if (autocompleteRepo.lastMentionFailure != answer.sentence) {
                    autocompleteRepo.lastMentionFailure = answer.sentence
                    pushNotice(answer.sentence, Notice.Tone.Warning)
                }
            }
        }
    }
}

internal fun PiSessionViewModel.requestArgCompletionsImpl(name: String, prefix: String) {
    val id = autocompleteRepo.nextArgSeq()
    val engine = session ?: return
    val api = this.api ?: return
    viewModelScope.launch {
        if (!awaitServing(engine)) return@launch
        val items = runSuspendCatching { api.getCommandCompletions(name, prefix) }.getOrNull() ?: return@launch
        if (id != autocompleteRepo.currentArgSeq()) return@launch
        _state.update { s -> s.copy(argCompletions = ArgCompletions(name, prefix, items)) }
    }
}

internal fun PiSessionViewModel.dismissArgCompletionsImpl() {
    autocompleteRepo.nextArgSeq()
    if (_state.value.argCompletions != null) {
        _state.update { s -> s.copy(argCompletions = null) }
    }
}

internal fun PiSessionViewModel.requestExtensionAutocompleteImpl(draft: String, cursorOffset: Int = draft.length) {
    val id = autocompleteRepo.nextExtSeq()
    val commands = session?.commands ?: return
    val clamped = cursorOffset.coerceIn(0, draft.length)
    viewModelScope.launch {
        val (lines, cursorLine, cursorCol) = autocompleteRepo.lineColOf(draft, clamped)
        val reply = runSuspendCatching { commands.uiAutocomplete(lines, cursorLine, cursorCol) }.getOrNull() ?: return@launch
        if (id != autocompleteRepo.currentExtSeq()) return@launch
        _state.update { s -> s.copy(
            extCompletions = if (reply.items.isNotEmpty()) {
                ExtensionCompletions(draft = draft, cursorOffset = clamped, prefix = reply.prefix, items = reply.items)
            } else {
                null
            },
        ) }
    }
}

/** 调官方 `AutocompleteProvider.applyCompletion` 精确应用补全并回传新光标位置，失败时在光标处安全回退前缀替换。 */
internal fun PiSessionViewModel.applyExtensionCompletionImpl(
    draft: String,
    item: app.pi.host.HostCommands.ExtensionCompletion,
    prefix: String,
    cursorOffset: Int = draft.length,
    onApplied: (nextDraft: String, nextCursor: Int) -> Unit,
) {
    val commands = session?.commands
    val clamped = cursorOffset.coerceIn(0, draft.length)
    dismissExtensionAutocomplete()
    fun fallbackApply(): Pair<String, Int> {
        val trig = item.trigger?.takeIf { it.isNotEmpty() }
        val plain = if (trig != null && item.value.startsWith(trig)) item.value.removePrefix(trig) else item.value
        return autocompleteRepo.applyFallbackCompletion(draft, clamped, prefix, plain)
    }
    if (commands == null) {
        val (text, nextCursor) = fallbackApply()
        onApplied(text, nextCursor)
        return
    }
    viewModelScope.launch {
        val (lines, cursorLine, cursorCol) = autocompleteRepo.lineColOf(draft, clamped)
        val applied = runSuspendCatching {
            commands.uiAutocompleteApply(lines, cursorLine, cursorCol, item, prefix)
        }.getOrNull()
        if (applied != null) {
            val nextText = applied.lines.joinToString("\n")
            val nextCursor = autocompleteRepo.offsetOfLineCol(applied.lines, applied.cursorLine, applied.cursorCol)
            onApplied(nextText, nextCursor)
        } else {
            val (text, nextCursor) = fallbackApply()
            onApplied(text, nextCursor)
        }
    }
}

internal fun PiSessionViewModel.dismissExtensionAutocompleteImpl() {
    autocompleteRepo.nextExtSeq()
    if (_state.value.extCompletions != null) {
        _state.update { s -> s.copy(extCompletions = null) }
    }
}

internal fun PiSessionViewModel.dismissMentionsImpl() {
    autocompleteRepo.nextMentionSeq()
    if (_state.value.mentions != null) {
        _state.update { s -> s.copy(mentions = null) }
    }
}

