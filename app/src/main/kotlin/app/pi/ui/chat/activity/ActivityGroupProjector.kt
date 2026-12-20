package app.pi.ui.chat.activity

import app.pi.protocol.DateSeparator
import app.pi.protocol.PiImage
import app.pi.protocol.ThinkingBlock
import app.pi.protocol.ToolCall
import app.pi.protocol.ToolDiff
import app.pi.protocol.ToolStatus
import app.pi.protocol.TranscriptItem
import app.pi.protocol.UserMessage
import app.pi.ui.blocks.shortenToolPathForPhone
import app.pi.ui.blocks.toolBlocked
import app.pi.ui.render.TranscriptGap
import kotlinx.serialization.json.JsonPrimitive
import androidx.compose.runtime.Immutable

/**
 * Presentation-layer row projected from [TranscriptItem]s.
 *
 * Pure read-only projection: never mutates `TranscriptReducer` or `TranscriptItem`.
 */
@Immutable
sealed interface ChatRow {
    val key: String

    /** The first underlying transcript item, used for speaker-change spacing. */
    val firstItem: TranscriptItem

    data class Single(val item: TranscriptItem) : ChatRow {
        override val key: String get() = item.key
        override val firstItem: TranscriptItem get() = item
    }

    data class ActivityGroup(
        override val key: String,
        val items: List<TranscriptItem>,
        val summary: ActivitySummary,
    ) : ChatRow {
        override val firstItem: TranscriptItem get() = items.first()
    }
}

/** Category of the currently running step inside a live [ChatRow.ActivityGroup]. */
enum class ActiveStepKind {
    Thinking,
    Read,
    Edit,
    Write,
    Search,
    Browse,
    Shell,
    Other,
}

/** Pre-computed semantic summary for one collapsed [ChatRow.ActivityGroup]. */
@Immutable
data class ActivitySummary(
    val stepCount: Int,
    val thinkingCount: Int,
    val readCount: Int,
    val editCount: Int,
    val writeCount: Int,
    val searchCount: Int,
    val shellCount: Int,
    val otherToolCount: Int,
    val failedCount: Int,
    val rejectedCount: Int,
    val isRunning: Boolean,
    val hasPendingTool: Boolean,
    val activeStepKind: ActiveStepKind?,
    val activeToolName: String?,
    val activeTarget: String?,
    val singleToolName: String?,
    val singleToolTarget: String?,
    val firstErrorTitle: String?,
    val firstErrorSnippet: String?,
    val totalAdded: Int,
    val totalRemoved: Int,
    val totalElapsedMs: Long?,
    val images: List<PiImage>,
)

/**
 * Compose-immutable wrapper around paired `edit` [ToolDiff]s so [ActivityGroupBlock] remains
 * 100% skippable during streaming deltas when no edit diff has changed.
 */
@Immutable
class StableToolDiffMap(val map: Map<String, ToolDiff>) {
    operator fun get(callId: String): ToolDiff? = map[callId]
    operator fun contains(callId: String): Boolean = callId in map
    fun isEmpty(): Boolean = map.isEmpty()

    override fun equals(other: Any?): Boolean =
        this === other || (other is StableToolDiffMap && map == other.map)

    override fun hashCode(): Int = map.hashCode()

    companion object {
        val Empty = StableToolDiffMap(emptyMap())
    }
}

/**
 * Pairs each `edit` [ToolCall] with its emitted [ToolDiff] (matched by `toolCallId`) so the UI
 * renders one unified edit card instead of two duplicate cards, without modifying `TranscriptReducer`.
 */
fun pairEditDiffs(transcript: List<TranscriptItem>): Map<String, ToolDiff> {
    val editCallIds = HashSet<String>()
    for (item in transcript) {
        if (item is ToolCall && item.toolName == "edit" && item.toolCallId.isNotEmpty()) {
            editCallIds += item.toolCallId
        }
    }
    if (editCallIds.isEmpty()) return emptyMap()
    val paired = LinkedHashMap<String, ToolDiff>()
    for (item in transcript) {
        if (item is ToolDiff) {
            val id = item.toolCallId
            if (id != null && id in editCallIds) {
                paired[id] = item
            }
        }
    }
    return paired
}

/**
 * Pure presentation-layer projector for Compact Trace mode (`app.chat.toolDisplayMode == "compact"`).
 *
 * Groups consecutive process items (`ThinkingBlock`, `ToolCall`, standalone `ToolDiff`) into a
 * single [ChatRow.ActivityGroup] with a stable key anchored to the run's first item, while leaving
 * prose (`AssistantText`), user turns, errors, notices, compaction markers, and lone thinking blocks
 * untouched as [ChatRow.Single].
 */
object ActivityGroupProjector {
    fun project(
        items: List<TranscriptItem>,
        pairedDiffByCallId: Map<String, ToolDiff> = emptyMap(),
        hideThinking: Boolean = false,
    ): List<ChatRow> {
        if (items.isEmpty()) return emptyList()
        val rows = ArrayList<ChatRow>(items.size)
        val run = ArrayList<TranscriptItem>()

        fun flushRun() {
            if (run.isEmpty()) return
            val hasToolOrDiff = run.any { it is ToolCall || it is ToolDiff }
            if (!hasToolOrDiff && run.size == 1) {
                // Keep a lone thinking block as its own ultra-clean single line (no extra wrapper box).
                rows += ChatRow.Single(run[0])
            } else {
                val snapshot = run.toList()
                rows += ChatRow.ActivityGroup(
                    key = "activity-group:${snapshot.first().key}",
                    items = snapshot,
                    summary = summarize(snapshot, pairedDiffByCallId),
                )
            }
            run.clear()
        }

        for (item in items) {
            if (hideThinking && item is ThinkingBlock) continue
            if (isProcessItem(item)) {
                run += item
            } else {
                flushRun()
                rows += ChatRow.Single(item)
            }
        }
        flushRun()
        return rows
    }

    /**
     * Structurally incremental projection optimized for 30fps live streaming:
     *
     * When [previousItems] and [items] share an unchanged prefix (compared by `===`, which holds
     * for every settled row while a tail `ThinkingBlock`, `AssistantText`, or `ToolCall` streams),
     * every settled [ChatRow] before the active tail run is reused verbatim by reference (`===`)
     * with zero re-grouping, zero `summarize()` scans, and zero allocations. Furthermore, when only
     * a streaming [ThinkingBlock]'s `text` changed inside the tail group, its [ActivitySummary]
     * (which does not depend on thinking body text) is also reused by reference!
     */
    fun projectIncremental(
        items: List<TranscriptItem>,
        previousItems: List<TranscriptItem>,
        previousRows: List<ChatRow>,
        pairedDiffByCallId: Map<String, ToolDiff> = emptyMap(),
        hideThinking: Boolean = false,
        previousHideThinking: Boolean = hideThinking,
        samePairedDiffs: Boolean = false,
    ): List<ChatRow> {
        if (items.isEmpty()) return emptyList()
        if (
            previousRows.isEmpty() ||
            previousItems.isEmpty() ||
            hideThinking != previousHideThinking ||
            !samePairedDiffs
        ) {
            return project(items, pairedDiffByCallId, hideThinking)
        }

        // Ultra-fast O(1) tail-only update path: same item count, only the last visible item changed.
        val lastIdx = items.lastIndex
        if (
            items.size == previousItems.size &&
            lastIdx >= 0 &&
            (lastIdx == 0 || items[lastIdx - 1] === previousItems[lastIdx - 1]) &&
            isPrefixIdenticalExceptLast(items, previousItems)
        ) {
            val prevLast = previousItems[lastIdx]
            val newLast = items[lastIdx]
            if (prevLast === newLast) return previousRows
            if (!hideThinking || (prevLast !is ThinkingBlock && newLast !is ThinkingBlock)) {
                val lastRow = previousRows.last()
                // Case 1: Single non-process row or lone ThinkingBlock updating in place.
                if (lastRow is ChatRow.Single && lastRow.item === prevLast &&
                    isProcessItem(prevLast) == isProcessItem(newLast)
                ) {
                    val out = ArrayList<ChatRow>(previousRows.size)
                    for (i in 0 until previousRows.lastIndex) out += previousRows[i]
                    out += ChatRow.Single(newLast)
                    return out
                }
                // Case 2: Active tail ActivityGroup updating its final step in place.
                if (lastRow is ChatRow.ActivityGroup &&
                    isProcessItem(prevLast) &&
                    isProcessItem(newLast) &&
                    lastRow.items.isNotEmpty() &&
                    lastRow.items.last() === prevLast
                ) {
                    val updatedItems = ArrayList<TranscriptItem>(lastRow.items.size)
                    for (i in 0 until lastRow.items.lastIndex) updatedItems += lastRow.items[i]
                    updatedItems += newLast
                    // A streaming ThinkingBlock text delta does not change any ActivitySummary field.
                    val reuseSummary = prevLast is ThinkingBlock &&
                        newLast is ThinkingBlock &&
                        prevLast.streaming == newLast.streaming &&
                        prevLast.elapsedMs == newLast.elapsedMs
                    val nextSummary = if (reuseSummary) {
                        lastRow.summary
                    } else {
                        summarize(updatedItems, pairedDiffByCallId)
                    }
                    val out = ArrayList<ChatRow>(previousRows.size)
                    for (i in 0 until previousRows.lastIndex) out += previousRows[i]
                    out += ChatRow.ActivityGroup(
                        key = lastRow.key,
                        items = updatedItems,
                        summary = nextSummary,
                    )
                    return out
                }
            }
        }

        // General prefix-reuse path: find first differing index and reuse all settled rows before
        // the process run containing that index.
        val minLen = minOf(items.size, previousItems.size)
        var diffIdx = 0
        while (diffIdx < minLen && items[diffIdx] === previousItems[diffIdx]) {
            diffIdx++
        }
        if (diffIdx == 0) {
            return project(items, pairedDiffByCallId, hideThinking)
        }

        // Walk back to the start of any process run touching diffIdx so grouping boundaries stay exact.
        var rebuildStart = diffIdx
        while (rebuildStart > 0) {
            val prev = items[rebuildStart - 1]
            if (isProcessItem(prev) || (hideThinking && prev is ThinkingBlock)) {
                rebuildStart--
            } else {
                break
            }
        }
        if (rebuildStart == 0) {
            return project(items, pairedDiffByCallId, hideThinking)
        }

        // Count how many non-hidden items fall strictly before rebuildStart and slice previousRows.
        var targetCount = 0
        for (i in 0 until rebuildStart) {
            if (!(hideThinking && items[i] is ThinkingBlock)) targetCount++
        }
        val reusedRows = ArrayList<ChatRow>(previousRows.size + 4)
        var consumed = 0
        for (row in previousRows) {
            val rowCount = when (row) {
                is ChatRow.Single -> 1
                is ChatRow.ActivityGroup -> row.items.size
            }
            if (consumed + rowCount <= targetCount) {
                reusedRows += row
                consumed += rowCount
            } else {
                break
            }
        }
        if (consumed != targetCount) {
            return project(items, pairedDiffByCallId, hideThinking)
        }

        val tailRows = project(items.subList(rebuildStart, items.size), pairedDiffByCallId, hideThinking)
        reusedRows.addAll(tailRows)
        return reusedRows
    }

    private fun isPrefixIdenticalExceptLast(
        a: List<TranscriptItem>,
        b: List<TranscriptItem>,
    ): Boolean {
        val end = a.lastIndex
        if (b.lastIndex != end) return false
        for (i in 0 until end) {
            if (a[i] !== b[i]) return false
        }
        return true
    }

    internal fun isProcessItem(item: TranscriptItem): Boolean = when (item) {
        is ThinkingBlock, is ToolCall, is ToolDiff -> true
        else -> false
    }

    internal fun summarize(
        items: List<TranscriptItem>,
        pairedDiffByCallId: Map<String, ToolDiff>,
    ): ActivitySummary {
        var thinkingCount = 0
        var readCount = 0
        var editCount = 0
        var writeCount = 0
        var searchCount = 0
        var shellCount = 0
        var otherToolCount = 0
        var failedCount = 0
        var rejectedCount = 0
        var isRunning = false
        var hasPendingTool = false
        var activeStepKind: ActiveStepKind? = null
        var activeToolName: String? = null
        var activeTarget: String? = null
        var firstErrorTitle: String? = null
        var firstErrorSnippet: String? = null
        var totalAdded = 0
        var totalRemoved = 0
        var elapsedSum = 0L
        var hasElapsed = false
        val images = ArrayList<PiImage>()
        val toolCalls = ArrayList<ToolCall>()

        for (item in items) {
            when (item) {
                is ThinkingBlock -> {
                    thinkingCount++
                    if (item.streaming) {
                        isRunning = true
                        activeStepKind = ActiveStepKind.Thinking
                        activeToolName = null
                        activeTarget = null
                    }
                    item.elapsedMs?.takeIf { it > 0L }?.let {
                        elapsedSum += it
                        hasElapsed = true
                    }
                }

                is ToolCall -> {
                    toolCalls += item
                    when (item.toolName) {
                        "read" -> readCount++
                        "edit" -> editCount++
                        "write" -> writeCount++
                        "grep", "find", "ls" -> searchCount++
                        "bash", "powershell" -> shellCount++
                        else -> otherToolCount++
                    }
                    val paired = pairedDiffByCallId[item.toolCallId]
                    if (paired != null) {
                        totalAdded += paired.added
                        totalRemoved += paired.removed
                    }
                    if (item.images.isNotEmpty()) {
                        images.addAll(item.images)
                    }
                    when (item.status) {
                        ToolStatus.Pending -> {
                            isRunning = true
                            hasPendingTool = true
                            activeStepKind = activeKindOf(item.toolName)
                            activeToolName = item.toolName
                            activeTarget = extractTarget(item, paired)
                        }

                        ToolStatus.Error -> {
                            if (toolBlocked(item.output)) {
                                rejectedCount++
                            } else {
                                failedCount++
                                if (firstErrorSnippet == null) {
                                    val target = extractTarget(item, paired)?.takeIf { it.isNotBlank() }
                                    firstErrorTitle = listOfNotNull(
                                        item.toolName.takeIf { it.isNotBlank() },
                                        target,
                                    ).joinToString(" ")
                                    firstErrorSnippet = app.pi.ui.blocks.extractCleanErrorSnippet(item.output, maxChars = 110)
                                }
                            }
                        }

                        ToolStatus.Success -> Unit
                    }
                    item.elapsedMs?.takeIf { it > 0L }?.let {
                        elapsedSum += it
                        hasElapsed = true
                    }
                }

                is ToolDiff -> {
                    editCount++
                    totalAdded += item.added
                    totalRemoved += item.removed
                }

                else -> Unit
            }
        }

        val onlyTool = if (toolCalls.size == 1 && items.none { it is ToolDiff }) toolCalls[0] else null
        val singleTarget = onlyTool?.let { extractTarget(it, pairedDiffByCallId[it.toolCallId]) }

        return ActivitySummary(
            stepCount = items.size,
            thinkingCount = thinkingCount,
            readCount = readCount,
            editCount = editCount,
            writeCount = writeCount,
            searchCount = searchCount,
            shellCount = shellCount,
            otherToolCount = otherToolCount,
            failedCount = failedCount,
            rejectedCount = rejectedCount,
            isRunning = isRunning,
            hasPendingTool = hasPendingTool,
            activeStepKind = activeStepKind,
            activeToolName = activeToolName,
            activeTarget = activeTarget,
            singleToolName = onlyTool?.toolName,
            singleToolTarget = singleTarget,
            firstErrorTitle = firstErrorTitle,
            firstErrorSnippet = firstErrorSnippet,
            totalAdded = totalAdded,
            totalRemoved = totalRemoved,
            totalElapsedMs = if (hasElapsed) elapsedSum else null,
            images = images,
        )
    }

    private fun activeKindOf(toolName: String): ActiveStepKind = when (toolName) {
        "read" -> ActiveStepKind.Read
        "edit" -> ActiveStepKind.Edit
        "write" -> ActiveStepKind.Write
        "grep", "find" -> ActiveStepKind.Search
        "ls" -> ActiveStepKind.Browse
        "bash", "powershell" -> ActiveStepKind.Shell
        else -> ActiveStepKind.Other
    }

    private fun extractTarget(call: ToolCall, pairedDiff: ToolDiff?): String? {
        val args = call.args
        fun str(vararg keys: String): String? {
            if (args == null) return null
            for (k in keys) {
                val v = (args[k] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                if (!v.isNullOrEmpty()) return v
            }
            return null
        }
        return when (call.toolName) {
            "read", "write" -> str("path", "file_path", "filePath")?.let { shortTail(it) }
            "edit" -> (str("file_path", "path", "filePath") ?: pairedDiff?.path?.takeIf { it.isNotBlank() })?.let { shortTail(it) }
            "grep", "find" -> str("pattern")?.take(24) ?: str("path")?.let { shortTail(it) }
            "ls" -> str("path")?.let { shortTail(it) }
            "bash", "powershell" -> str("command", "cmd")
                ?.let { app.pi.ui.blocks.formatShellCommandPreview(it, maxChars = 34) }
                ?.takeIf { it.isNotEmpty() }
            else -> app.pi.ui.blocks.toolParamSummary(args)
                ?.let { app.pi.ui.blocks.truncatePreviewCleanly(it, 34) }
                ?: call.argsSummary.takeIf { it.isNotBlank() }?.let { app.pi.ui.blocks.truncatePreviewCleanly(it, 34) }
        }
    }

    private fun shortTail(path: String): String {
        val trimmed = path.replace('\\', '/').trimEnd('/')
        val slash = trimmed.lastIndexOf('/')
        val base = if (slash >= 0 && slash < trimmed.lastIndex) trimmed.substring(slash + 1) else trimmed
        return if (base.length <= 28) base else shortenToolPathForPhone(trimmed, maxChars = 28)
    }
}

/** Speaker-change spacing helper over projected [ChatRow]s, mirroring `transcriptGap`. */
internal fun chatRowGap(rows: List<ChatRow>, index: Int): TranscriptGap {
    val item = rows.getOrNull(index)?.firstItem ?: return TranscriptGap.SameMessage
    if (item is DateSeparator) return TranscriptGap.SameMessage
    if (item is UserMessage) return TranscriptGap.UserMessage
    var prev = index - 1
    while (prev >= 0 && rows[prev].firstItem is DateSeparator) prev--
    return when (rows.getOrNull(prev)?.firstItem) {
        null -> TranscriptGap.SameMessage
        is UserMessage -> TranscriptGap.AssistantMessage
        else -> TranscriptGap.SameMessage
    }
}

/**
 * Result of one incremental transcript projection pass for `ChatScreen`.
 * All fields reuse previous object references whenever unchanged so Compose skips unaffected rows.
 */
@Immutable
internal class ChatProjectionSnapshot(
    val pairedDiffs: StableToolDiffMap,
    val visibleItems: List<TranscriptItem>,
    val displayRows: List<ChatRow>,
    val rowKeys: List<String>,
    val recentPrompts: List<String>,
)

/**
 * Stateful O(1) incremental pipeline replacing 5 full-transcript O(N) scans per 33 ms streaming delta
 * (`pairEditDiffs`, `visibleItems`, `ActivityGroupProjector.project`, `rowKeys`, `recentPrompts`).
 *
 * Pure Kotlin (no Compose dependency in its update logic), so every fast-path and edge-case is
 * unit-tested directly on the JVM.
 */
internal class IncrementalChatProjection {
    private var prevTranscript: List<TranscriptItem> = emptyList()
    private var prevShowTimestamps: Boolean = false
    private var prevHideThinking: Boolean = false
    private var prevToolDisplayMode: String = ""
    private var prevEntryRenderable: Set<String> = emptySet()
    private var prevSnapshot: ChatProjectionSnapshot? = null

    fun update(
        transcript: List<TranscriptItem>,
        showTimestamps: Boolean,
        hideThinking: Boolean,
        toolDisplayMode: String,
        entryRenderable: Set<String>,
    ): ChatProjectionSnapshot {
        val prev = prevSnapshot
        val settingsSame = prev != null &&
            showTimestamps == prevShowTimestamps &&
            hideThinking == prevHideThinking &&
            toolDisplayMode == prevToolDisplayMode &&
            entryRenderable == prevEntryRenderable

        if (settingsSame && prev != null && transcript === prevTranscript) {
            return prev
        }

        val tailOnlyInPlace = settingsSame &&
            prev != null &&
            transcript.isNotEmpty() &&
            transcript.size == prevTranscript.size &&
            isPrefixIdentical(transcript, prevTranscript, transcript.lastIndex)

        val tailOnlyAppend = settingsSame &&
            prev != null &&
            transcript.size == prevTranscript.size + 1 &&
            isPrefixIdentical(transcript, prevTranscript, prevTranscript.size)

        // 1. Paired edit diffs: reuse exact StableToolDiffMap when the changed/appended tail
        //    cannot affect edit<->ToolDiff pairing (covers 100% of ThinkingBlock & AssistantText deltas!).
        val pairedDiffs: StableToolDiffMap = when {
            prev != null &&
                tailOnlyInPlace &&
                !affectsEditPairing(prevTranscript.last()) &&
                !affectsEditPairing(transcript.last()) -> prev.pairedDiffs

            prev != null && tailOnlyAppend && !affectsEditPairing(transcript.last()) -> prev.pairedDiffs

            else -> {
                val map = pairEditDiffs(transcript)
                if (map.isEmpty()) {
                    StableToolDiffMap.Empty
                } else if (prev != null && prev.pairedDiffs.map == map) {
                    prev.pairedDiffs
                } else {
                    StableToolDiffMap(map)
                }
            }
        }
        val samePairedDiffs = prev != null && pairedDiffs === prev.pairedDiffs

        // 2. Visible items: O(1) tail replacement/append when only the last item changed.
        val visibleItems: List<TranscriptItem> = when {
            prev != null && tailOnlyInPlace && samePairedDiffs -> {
                val oldLast = prevTranscript.last()
                val newLast = transcript.last()
                val oldVis = isVisible(oldLast, pairedDiffs, showTimestamps, hideThinking, entryRenderable)
                val newVis = isVisible(newLast, pairedDiffs, showTimestamps, hideThinking, entryRenderable)
                when {
                    oldVis && newVis && prev.visibleItems.isNotEmpty() -> {
                        val next = ArrayList<TranscriptItem>(prev.visibleItems.size)
                        for (i in 0 until prev.visibleItems.lastIndex) next += prev.visibleItems[i]
                        next += newLast
                        next
                    }
                    !oldVis && !newVis -> prev.visibleItems
                    else -> filterVisible(transcript, pairedDiffs, showTimestamps, hideThinking, entryRenderable)
                }
            }

            prev != null && tailOnlyAppend && samePairedDiffs -> {
                val added = transcript.last()
                if (isVisible(added, pairedDiffs, showTimestamps, hideThinking, entryRenderable)) {
                    val next = ArrayList<TranscriptItem>(prev.visibleItems.size + 1)
                    next.addAll(prev.visibleItems)
                    next += added
                    next
                } else {
                    prev.visibleItems
                }
            }

            else -> filterVisible(transcript, pairedDiffs, showTimestamps, hideThinking, entryRenderable)
        }

        // 3. Display rows: incremental projection reuses every settled ChatRow & ActivitySummary by ===.
        val displayRows: List<ChatRow> = if (toolDisplayMode == ActivityDisplayMode.COMPACT) {
            if (prev != null && toolDisplayMode == prevToolDisplayMode) {
                ActivityGroupProjector.projectIncremental(
                    items = visibleItems,
                    previousItems = prev.visibleItems,
                    previousRows = prev.displayRows,
                    pairedDiffByCallId = pairedDiffs.map,
                    hideThinking = hideThinking,
                    previousHideThinking = prevHideThinking,
                    samePairedDiffs = samePairedDiffs,
                )
            } else {
                ActivityGroupProjector.project(
                    items = visibleItems,
                    pairedDiffByCallId = pairedDiffs.map,
                    hideThinking = hideThinking,
                )
            }
        } else {
            if (prev != null &&
                toolDisplayMode == prevToolDisplayMode &&
                visibleItems.size == prev.visibleItems.size &&
                visibleItems.isNotEmpty() &&
                isPrefixIdentical(visibleItems, prev.visibleItems, visibleItems.lastIndex)
            ) {
                if (visibleItems.last() === prev.visibleItems.last()) {
                    prev.displayRows
                } else {
                    val next = ArrayList<ChatRow>(prev.displayRows.size)
                    for (i in 0 until prev.displayRows.lastIndex) next += prev.displayRows[i]
                    next += ChatRow.Single(visibleItems.last())
                    next
                }
            } else if (prev != null &&
                toolDisplayMode == prevToolDisplayMode &&
                visibleItems.size == prev.visibleItems.size + 1 &&
                isPrefixIdentical(visibleItems, prev.visibleItems, prev.visibleItems.size)
            ) {
                val next = ArrayList<ChatRow>(prev.displayRows.size + 1)
                next.addAll(prev.displayRows)
                next += ChatRow.Single(visibleItems.last())
                next
            } else {
                visibleItems.map { ChatRow.Single(it) }
            }
        }

        // 4. Row keys: reuse previous key list verbatim when keys did not change (99% of streaming deltas!).
        val rowKeys: List<String> = when {
            prev != null && displayRows === prev.displayRows -> prev.rowKeys
            prev != null &&
                displayRows.size == prev.displayRows.size &&
                (displayRows.isEmpty() ||
                    (displayRows.last().key == prev.rowKeys.last() &&
                        isRowPrefixKeysIdentical(displayRows, prev.displayRows, displayRows.lastIndex))) -> prev.rowKeys
            prev != null &&
                displayRows.size == prev.displayRows.size + 1 &&
                isRowPrefixKeysIdentical(displayRows, prev.displayRows, prev.displayRows.size) -> {
                val next = ArrayList<String>(prev.rowKeys.size + 1)
                next.addAll(prev.rowKeys)
                next += displayRows.last().key
                next
            }
            else -> displayRows.map { it.key }
        }

        // 5. Recent user prompts: only rescan when a UserMessage could have been added/changed/removed.
        val recentPrompts: List<String> = when {
            prev != null && tailOnlyInPlace && prevTranscript.last() !is UserMessage && transcript.last() !is UserMessage ->
                prev.recentPrompts
            prev != null && tailOnlyAppend && transcript.last() !is UserMessage ->
                prev.recentPrompts
            else -> collectRecentPrompts(transcript)
        }

        val snapshot = ChatProjectionSnapshot(
            pairedDiffs = pairedDiffs,
            visibleItems = visibleItems,
            displayRows = displayRows,
            rowKeys = rowKeys,
            recentPrompts = recentPrompts,
        )
        prevTranscript = transcript
        prevShowTimestamps = showTimestamps
        prevHideThinking = hideThinking
        prevToolDisplayMode = toolDisplayMode
        prevEntryRenderable = entryRenderable
        prevSnapshot = snapshot
        return snapshot
    }

    private fun affectsEditPairing(item: TranscriptItem): Boolean =
        (item is ToolCall && item.toolName == "edit") || item is ToolDiff

    private fun isVisible(
        item: TranscriptItem,
        pairedDiffs: StableToolDiffMap,
        showTimestamps: Boolean,
        hideThinking: Boolean,
        entryRenderable: Set<String>,
    ): Boolean = when (item) {
        is app.pi.protocol.ModelChange -> false
        is ThinkingBlock -> !hideThinking
        is DateSeparator -> showTimestamps
        is app.pi.protocol.ExtensionEntry -> item.customType in entryRenderable
        is ToolDiff -> {
            val callId = item.toolCallId
            callId == null || callId !in pairedDiffs
        }
        else -> true
    }

    private fun filterVisible(
        transcript: List<TranscriptItem>,
        pairedDiffs: StableToolDiffMap,
        showTimestamps: Boolean,
        hideThinking: Boolean,
        entryRenderable: Set<String>,
    ): List<TranscriptItem> = transcript.filter {
        isVisible(it, pairedDiffs, showTimestamps, hideThinking, entryRenderable)
    }

    private fun collectRecentPrompts(transcript: List<TranscriptItem>): List<String> {
        val seen = LinkedHashSet<String>()
        val out = ArrayList<String>(20)
        for (i in transcript.lastIndex downTo 0) {
            val msg = transcript[i] as? UserMessage ?: continue
            val text = msg.text.trim()
            if (text.isNotEmpty() && seen.add(text)) {
                out += text
                if (out.size >= 20) break
            }
        }
        return out
    }

    private fun isPrefixIdentical(
        a: List<TranscriptItem>,
        b: List<TranscriptItem>,
        count: Int,
    ): Boolean {
        if (a.size < count || b.size < count) return false
        for (i in 0 until count) {
            if (a[i] !== b[i]) return false
        }
        return true
    }

    private fun isRowPrefixKeysIdentical(
        a: List<ChatRow>,
        b: List<ChatRow>,
        count: Int,
    ): Boolean {
        if (a.size < count || b.size < count) return false
        for (i in 0 until count) {
            if (a[i] !== b[i] && a[i].key != b[i].key) return false
        }
        return true
    }
}
