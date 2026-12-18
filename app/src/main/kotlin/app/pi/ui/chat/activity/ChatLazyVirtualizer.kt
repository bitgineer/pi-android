package app.pi.ui.chat.activity

import androidx.compose.runtime.Immutable
import app.pi.protocol.AssistantText
import app.pi.protocol.ThinkingBlock
import app.pi.protocol.TranscriptItem
import app.pi.ui.render.IncrementalMarkdownStreamSplitter
import app.pi.ui.render.StreamingMarkdownChunk
import app.pi.ui.render.TranscriptGap
import app.pi.ui.render.containsCrossDocLinksOrFootnotes

/**
 * Styling & spine metadata carried by slices that belong to an expanded [ChatRow.ActivityGroup],
 * allowing every step — including an expanded multi-minute [ThinkingBlock] inside the group —
 * to be individually virtualized as top-level `LazyColumn` items with seamless card borders and
 * a continuous vertical timeline rail.
 */
@Immutable
internal data class ActivitySliceCardMeta(
    val groupKey: String,
    val groupRunning: Boolean,
    val activeStepKind: ActiveStepKind?,
    val hasAbove: Boolean,
    val hasBelow: Boolean,
    val isLastInCard: Boolean,
)

/**
 * One top-level `LazyColumn` item produced by [IncrementalChatVirtualizer].
 *
 * Short/collapsed rows pass through as [Row] untouched. Long or live-streaming expanded
 * [ThinkingBlock]s, [AssistantText]s, and expanded [ChatRow.ActivityGroup]s are flattened into
 * bounded ~750-char chunk slices so Compose's `LazyColumn` recycles all off-screen chunks:
 * O(viewport) composition, layout, and GPU draw cost regardless of thinking/reply length.
 */
@Immutable
internal sealed interface LazyChatItem {
    val key: String
    val sourceRowIndex: Int

    /**
     * Inter-row spacing above this item, or `null` when this slice joins seamlessly (`0.dp`)
     * underneath the preceding slice of the same card/block.
     */
    val topGap: TranscriptGap?

    /** Normal un-split row (user message, tool call, collapsed thinking/activity card, short reply). */
    @Immutable
    data class Row(
        override val key: String,
        override val sourceRowIndex: Int,
        override val topGap: TranscriptGap?,
        val row: ChatRow,
    ) : LazyChatItem

    /**
     * Header of a virtualized expanded [ThinkingBlock] (standalone or inside an expanded activity group).
     * Intentionally omits `text` so header composition is 100% skipped across all streaming deltas.
     */
    @Immutable
    data class ThinkingHeader(
        override val key: String,
        override val sourceRowIndex: Int,
        override val topGap: TranscriptGap?,
        val itemKey: String,
        val level: String?,
        val streaming: Boolean,
        val elapsedMs: Long?,
        val hasBodyChunks: Boolean,
        val inActivityGroup: ActivitySliceCardMeta? = null,
    ) : LazyChatItem

    /** One virtualized chunk (~500–1200 chars) of an expanded [ThinkingBlock]'s body. */
    @Immutable
    data class ThinkingChunk(
        override val key: String,
        override val sourceRowIndex: Int,
        override val topGap: TranscriptGap?,
        val parentKey: String,
        val level: String?,
        val streaming: Boolean,
        val chunkIndex: Int,
        val text: String,
        val isFirstChunk: Boolean,
        val isLastChunk: Boolean,
        val tightGapBefore: Boolean,
        val isLiveTail: Boolean,
        val inActivityGroup: ActivitySliceCardMeta? = null,
    ) : LazyChatItem

    /**
     * One virtualized chunk of a streaming or long settled [AssistantText].
     * Stores only stable identity fields (`parentKey`, `parentTs`, `parentStreaming`) instead of the
     * mutating full `AssistantText` so all settled chunks keep identical `===` references per delta.
     */
    @Immutable
    data class AssistantChunk(
        override val key: String,
        override val sourceRowIndex: Int,
        override val topGap: TranscriptGap?,
        val parentKey: String,
        val parentTs: Long,
        val parentStreaming: Boolean,
        val chunkIndex: Int,
        val text: String,
        val isFirstChunk: Boolean,
        val isLastChunk: Boolean,
        val tightGapBefore: Boolean,
        val isLiveTail: Boolean,
    ) : LazyChatItem

    /** Header of an expanded [ChatRow.ActivityGroup], seamlessly joined to its spine slices below. */
    @Immutable
    data class ActivityHeader(
        override val key: String,
        override val sourceRowIndex: Int,
        override val topGap: TranscriptGap?,
        val groupKey: String,
        val summary: ActivitySummary,
        val hasSteps: Boolean,
    ) : LazyChatItem

    /** One non-chunked step inside an expanded [ChatRow.ActivityGroup] (tool call, diff, or collapsed thinking). */
    @Immutable
    data class ActivityStep(
        override val key: String,
        override val sourceRowIndex: Int,
        override val topGap: TranscriptGap?,
        val meta: ActivitySliceCardMeta,
        val child: TranscriptItem,
    ) : LazyChatItem
}

/**
 * Pure Kotlin snapshot returned by [IncrementalChatVirtualizer.update].
 */
@Immutable
internal class VirtualizedChatSnapshot(
    val items: List<LazyChatItem>,
    val itemKeys: List<String>,
)

/**
 * Stateful O(1) incremental virtualizer turning `displayRows: List<ChatRow>` into
 * `LazyColumn`-virtualized [LazyChatItem]s.
 *
 * Key performance guarantees:
 * 1. Maintains one [IncrementalMarkdownStreamSplitter] per virtualized block key, so each 33 ms
 *    streaming delta scans O(delta) bytes and reuses every previously settled [LazyChatItem]
 *    verbatim by object identity (`===`).
 * 2. Caches per-row slice lists so unchanged rows before an active streaming tail allocate zero
 *    new slice objects.
 * 3. Pure Kotlin (no Compose runtime state), unit-tested directly on the JVM.
 */
internal class IncrementalChatVirtualizer {
    private class BlockChunkCache {
        val splitter = IncrementalMarkdownStreamSplitter()
        var lastSettledList: List<StreamingMarkdownChunk> = emptyList()
        var lastLevel: String? = null
        var lastStreaming: Boolean = false
        var lastSourceRowIndex: Int = -1
        var lastParentTs: Long = 0L
        var lastTopGap: TranscriptGap? = null
        var lastActivityMeta: ActivitySliceCardMeta? = null
        val cachedThinkingSlices = ArrayList<LazyChatItem.ThinkingChunk>()
        val cachedAssistantSlices = ArrayList<LazyChatItem.AssistantChunk>()
    }

    private val blockCaches = HashMap<String, BlockChunkCache>()

    private data class CachedRowEntry(
        val row: ChatRow,
        val sourceRowIndex: Int,
        val topGap: TranscriptGap?,
        val expansionSig: Int,
        val slices: List<LazyChatItem>,
    )

    private var prevEntries: List<CachedRowEntry> = emptyList()
    private var prevItems: List<LazyChatItem> = emptyList()
    private var prevKeys: List<String> = emptyList()
    private var prevHasMarkdownTransform: Boolean = false

    fun reset() {
        blockCaches.clear()
        prevEntries = emptyList()
        prevItems = emptyList()
        prevKeys = emptyList()
    }

    fun update(
        displayRows: List<ChatRow>,
        thinkingDefaultExpanded: Boolean,
        activityDefaultExpanded: Boolean,
        expandedThinkingOverrides: Map<String, Boolean>,
        expandedActivityOverrides: Map<String, Boolean>,
        hasMarkdownTransform: Boolean,
    ): VirtualizedChatSnapshot {
        if (displayRows.isEmpty()) {
            if (prevItems.isEmpty()) return VirtualizedChatSnapshot(emptyList(), emptyList())
            reset()
            return VirtualizedChatSnapshot(emptyList(), emptyList())
        }

        val transformChanged = hasMarkdownTransform != prevHasMarkdownTransform
        val nextEntries = ArrayList<CachedRowEntry>(displayRows.size)
        val activeBlockKeys = HashSet<String>(minOf(displayRows.size, 64))
        var totalSliceCount = 0
        var anyChanged = transformChanged || displayRows.size != prevEntries.size

        for (i in displayRows.indices) {
            val row = displayRows[i]
            val topGap: TranscriptGap? = if (i == 0) null else chatRowGap(displayRows, i)
            val expSig = computeExpansionSignature(
                row = row,
                thinkingDefaultExpanded = thinkingDefaultExpanded,
                activityDefaultExpanded = activityDefaultExpanded,
                expandedThinkingOverrides = expandedThinkingOverrides,
                expandedActivityOverrides = expandedActivityOverrides,
            )
            val prev = if (!transformChanged && i < prevEntries.size) prevEntries[i] else null
            if (
                prev != null &&
                prev.row === row &&
                prev.sourceRowIndex == i &&
                prev.topGap == topGap &&
                prev.expansionSig == expSig
            ) {
                nextEntries += prev
                totalSliceCount += prev.slices.size
                recordActiveBlockKeys(row, activeBlockKeys)
                continue
            }

            anyChanged = true
            val slices = buildSlicesForRow(
                row = row,
                sourceRowIndex = i,
                topGap = topGap,
                thinkingDefaultExpanded = thinkingDefaultExpanded,
                activityDefaultExpanded = activityDefaultExpanded,
                expandedThinkingOverrides = expandedThinkingOverrides,
                expandedActivityOverrides = expandedActivityOverrides,
                hasMarkdownTransform = hasMarkdownTransform,
                activeBlockKeys = activeBlockKeys,
            )
            nextEntries += CachedRowEntry(
                row = row,
                sourceRowIndex = i,
                topGap = topGap,
                expansionSig = expSig,
                slices = slices,
            )
            totalSliceCount += slices.size
        }

        if (!anyChanged) {
            return VirtualizedChatSnapshot(prevItems, prevKeys)
        }

        // Prune splitters for blocks no longer in the transcript (e.g. session switch / compaction).
        if (blockCaches.size > activeBlockKeys.size + 16) {
            val it = blockCaches.keys.iterator()
            while (it.hasNext()) {
                if (it.next() !in activeBlockKeys) it.remove()
            }
        }

        val flat = ArrayList<LazyChatItem>(totalSliceCount)
        for (entry in nextEntries) {
            flat.addAll(entry.slices)
        }

        val keys = if (
            flat.size == prevKeys.size &&
            areKeysIdentical(flat, prevKeys)
        ) {
            prevKeys
        } else {
            ArrayList<String>(flat.size).apply {
                for (item in flat) add(item.key)
            }
        }

        prevEntries = nextEntries
        prevItems = flat
        prevKeys = keys
        prevHasMarkdownTransform = hasMarkdownTransform
        return VirtualizedChatSnapshot(flat, keys)
    }

    private fun buildSlicesForRow(
        row: ChatRow,
        sourceRowIndex: Int,
        topGap: TranscriptGap?,
        thinkingDefaultExpanded: Boolean,
        activityDefaultExpanded: Boolean,
        expandedThinkingOverrides: Map<String, Boolean>,
        expandedActivityOverrides: Map<String, Boolean>,
        hasMarkdownTransform: Boolean,
        activeBlockKeys: MutableSet<String>,
    ): List<LazyChatItem> {
        when (row) {
            is ChatRow.Single -> {
                val item = row.item
                when (item) {
                    is ThinkingBlock -> {
                        val expanded = expandedThinkingOverrides[item.key] ?: thinkingDefaultExpanded
                        if (!expanded) {
                            return listOf(LazyChatItem.Row(row.key, sourceRowIndex, topGap, row))
                        }
                        activeBlockKeys += item.key
                        return buildThinkingSlices(
                            item = item,
                            sourceRowIndex = sourceRowIndex,
                            topGap = topGap,
                            inActivityGroup = null,
                        )
                    }

                    is AssistantText -> {
                        if (shouldVirtualizeAssistantText(item, hasMarkdownTransform)) {
                            activeBlockKeys += item.key
                            val slices = buildAssistantSlices(
                                item = item,
                                sourceRowIndex = sourceRowIndex,
                                topGap = topGap,
                            )
                            if (slices != null) return slices
                        }
                        return listOf(LazyChatItem.Row(row.key, sourceRowIndex, topGap, row))
                    }

                    else -> return listOf(LazyChatItem.Row(row.key, sourceRowIndex, topGap, row))
                }
            }

            is ChatRow.ActivityGroup -> {
                val expanded = expandedActivityOverrides[row.key] ?: activityDefaultExpanded
                if (!expanded) {
                    return listOf(LazyChatItem.Row(row.key, sourceRowIndex, topGap, row))
                }
                val out = ArrayList<LazyChatItem>(row.items.size + 4)
                out += LazyChatItem.ActivityHeader(
                    key = "${row.key}:hdr",
                    sourceRowIndex = sourceRowIndex,
                    topGap = topGap,
                    groupKey = row.key,
                    summary = row.summary,
                    hasSteps = row.items.isNotEmpty(),
                )
                val lastStepIdx = row.items.lastIndex
                for (idx in row.items.indices) {
                    val child = row.items[idx]
                    val meta = ActivitySliceCardMeta(
                        groupKey = row.key,
                        groupRunning = row.summary.isRunning,
                        activeStepKind = row.summary.activeStepKind,
                        hasAbove = idx > 0,
                        hasBelow = idx < lastStepIdx,
                        isLastInCard = idx == lastStepIdx,
                    )
                    if (child is ThinkingBlock) {
                        val thinkExpanded = expandedThinkingOverrides[child.key] ?: false
                        if (thinkExpanded) {
                            activeBlockKeys += child.key
                            out.addAll(
                                buildThinkingSlices(
                                    item = child,
                                    sourceRowIndex = sourceRowIndex,
                                    topGap = null,
                                    inActivityGroup = meta,
                                ),
                            )
                            continue
                        }
                    }
                    out += LazyChatItem.ActivityStep(
                        key = "${row.key}:step:${child.key}",
                        sourceRowIndex = sourceRowIndex,
                        topGap = null,
                        meta = meta,
                        child = child,
                    )
                }
                return out
            }
        }
    }

    private fun buildThinkingSlices(
        item: ThinkingBlock,
        sourceRowIndex: Int,
        topGap: TranscriptGap?,
        inActivityGroup: ActivitySliceCardMeta?,
    ): List<LazyChatItem> {
        val cache = blockCaches.getOrPut(item.key) { BlockChunkCache() }
        val split = cache.splitter.update(item.text)
        val settled = split.settled
        val tail = split.liveTail
        val hasBody = settled.isNotEmpty() || tail.isNotEmpty()

        val header = LazyChatItem.ThinkingHeader(
            key = if (inActivityGroup != null) "${inActivityGroup.groupKey}:thdr:${item.key}" else "${item.key}:hdr",
            sourceRowIndex = sourceRowIndex,
            topGap = topGap,
            itemKey = item.key,
            level = item.level,
            streaming = item.streaming,
            elapsedMs = item.elapsedMs,
            hasBodyChunks = hasBody,
            inActivityGroup = inActivityGroup,
        )

        val out = ArrayList<LazyChatItem>(settled.size + 2)
        out += header

        if (!hasBody) {
            out += LazyChatItem.ThinkingChunk(
                key = "${item.key}:empty",
                sourceRowIndex = sourceRowIndex,
                topGap = null,
                parentKey = item.key,
                level = item.level,
                streaming = item.streaming,
                chunkIndex = 0,
                text = "",
                isFirstChunk = true,
                isLastChunk = true,
                tightGapBefore = false,
                isLiveTail = false,
                inActivityGroup = inActivityGroup,
            )
            return out
        }

        val hasTail = tail.isNotEmpty()
        val canReuseSettled = cache.lastLevel == item.level &&
            cache.lastStreaming == item.streaming &&
            cache.lastSourceRowIndex == sourceRowIndex &&
            cache.lastActivityMeta == inActivityGroup &&
            cache.cachedThinkingSlices.size <= settled.size &&
            isSettledPrefixSame(cache.lastSettledList, settled, cache.cachedThinkingSlices.size)

        if (!canReuseSettled) {
            cache.cachedThinkingSlices.clear()
        }

        // Reuse all frozen settled chunks whose `isLastChunk` did not change (100% === identity during streaming!).
        val stableCount = if (hasTail) settled.size else (settled.size - 1).coerceAtLeast(0)
        if (cache.cachedThinkingSlices.size > stableCount) {
            while (cache.cachedThinkingSlices.size > stableCount) {
                cache.cachedThinkingSlices.removeAt(cache.cachedThinkingSlices.lastIndex)
            }
        }
        for (idx in cache.cachedThinkingSlices.size until stableCount) {
            val chunk = settled[idx]
            cache.cachedThinkingSlices += LazyChatItem.ThinkingChunk(
                key = "${item.key}:tc:$idx",
                sourceRowIndex = sourceRowIndex,
                topGap = null,
                parentKey = item.key,
                level = item.level,
                streaming = item.streaming,
                chunkIndex = idx,
                text = chunk.text,
                isFirstChunk = idx == 0,
                isLastChunk = false,
                tightGapBefore = idx > 0 && settled[idx - 1].tightGapAfter,
                isLiveTail = false,
                inActivityGroup = inActivityGroup,
            )
        }
        out.addAll(cache.cachedThinkingSlices)

        if (!hasTail && settled.isNotEmpty()) {
            val lastIdx = settled.lastIndex
            val chunk = settled[lastIdx]
            out += LazyChatItem.ThinkingChunk(
                key = "${item.key}:tc:$lastIdx",
                sourceRowIndex = sourceRowIndex,
                topGap = null,
                parentKey = item.key,
                level = item.level,
                streaming = item.streaming,
                chunkIndex = lastIdx,
                text = chunk.text,
                isFirstChunk = lastIdx == 0,
                isLastChunk = true,
                tightGapBefore = lastIdx > 0 && settled[lastIdx - 1].tightGapAfter,
                isLiveTail = false,
                inActivityGroup = inActivityGroup,
            )
        } else if (hasTail) {
            val tailIdx = settled.size
            out += LazyChatItem.ThinkingChunk(
                key = "${item.key}:tc:tail",
                sourceRowIndex = sourceRowIndex,
                topGap = null,
                parentKey = item.key,
                level = item.level,
                streaming = item.streaming,
                chunkIndex = tailIdx,
                text = tail,
                isFirstChunk = settled.isEmpty(),
                isLastChunk = true,
                tightGapBefore = settled.isNotEmpty() && settled.last().tightGapAfter,
                isLiveTail = item.streaming,
                inActivityGroup = inActivityGroup,
            )
        }

        cache.lastSettledList = settled
        cache.lastLevel = item.level
        cache.lastStreaming = item.streaming
        cache.lastSourceRowIndex = sourceRowIndex
        cache.lastActivityMeta = inActivityGroup
        return out
    }

    private fun shouldVirtualizeAssistantText(
        item: AssistantText,
        hasMarkdownTransform: Boolean,
    ): Boolean {
        if (item.text.isEmpty()) return false
        if (item.streaming) return item.text.length >= VIRTUALIZE_STREAMING_ASSISTANT_MIN_CHARS
        if (hasMarkdownTransform) return false
        if (item.text.length < VIRTUALIZE_SETTLED_ASSISTANT_MIN_CHARS) return false
        if (containsCrossDocLinksOrFootnotes(item.text)) return false
        return true
    }

    private fun buildAssistantSlices(
        item: AssistantText,
        sourceRowIndex: Int,
        topGap: TranscriptGap?,
    ): List<LazyChatItem>? {
        val cache = blockCaches.getOrPut(item.key) { BlockChunkCache() }
        val split = cache.splitter.update(item.text)
        val settled = split.settled
        val tail = split.liveTail
        // Only split into multiple LazyColumn rows once there is at least 1 settled chunk.
        if (settled.isEmpty()) return null

        val hasTail = tail.isNotEmpty()
        val canReuseSettled = cache.lastStreaming == item.streaming &&
            cache.lastSourceRowIndex == sourceRowIndex &&
            cache.lastParentTs == item.ts &&
            cache.lastTopGap == topGap &&
            cache.cachedAssistantSlices.size <= settled.size &&
            isSettledPrefixSame(cache.lastSettledList, settled, cache.cachedAssistantSlices.size)

        if (!canReuseSettled) {
            cache.cachedAssistantSlices.clear()
        }

        val stableCount = if (hasTail) settled.size else (settled.size - 1).coerceAtLeast(0)
        if (cache.cachedAssistantSlices.size > stableCount) {
            while (cache.cachedAssistantSlices.size > stableCount) {
                cache.cachedAssistantSlices.removeAt(cache.cachedAssistantSlices.lastIndex)
            }
        }
        for (idx in cache.cachedAssistantSlices.size until stableCount) {
            val chunk = settled[idx]
            cache.cachedAssistantSlices += LazyChatItem.AssistantChunk(
                key = "${item.key}:ac:$idx",
                sourceRowIndex = sourceRowIndex,
                topGap = if (idx == 0) topGap else null,
                parentKey = item.key,
                parentTs = item.ts,
                parentStreaming = item.streaming,
                chunkIndex = idx,
                text = chunk.text,
                isFirstChunk = idx == 0,
                isLastChunk = false,
                tightGapBefore = idx > 0 && settled[idx - 1].tightGapAfter,
                isLiveTail = false,
            )
        }

        val out = ArrayList<LazyChatItem>(settled.size + 1)
        out.addAll(cache.cachedAssistantSlices)

        if (!hasTail) {
            val lastIdx = settled.lastIndex
            val chunk = settled[lastIdx]
            out += LazyChatItem.AssistantChunk(
                key = "${item.key}:ac:$lastIdx",
                sourceRowIndex = sourceRowIndex,
                topGap = if (lastIdx == 0) topGap else null,
                parentKey = item.key,
                parentTs = item.ts,
                parentStreaming = item.streaming,
                chunkIndex = lastIdx,
                text = chunk.text,
                isFirstChunk = lastIdx == 0,
                isLastChunk = true,
                tightGapBefore = lastIdx > 0 && settled[lastIdx - 1].tightGapAfter,
                isLiveTail = false,
            )
        } else {
            val tailIdx = settled.size
            out += LazyChatItem.AssistantChunk(
                key = "${item.key}:ac:tail",
                sourceRowIndex = sourceRowIndex,
                topGap = null,
                parentKey = item.key,
                parentTs = item.ts,
                parentStreaming = item.streaming,
                chunkIndex = tailIdx,
                text = tail,
                isFirstChunk = false,
                isLastChunk = true,
                tightGapBefore = settled.last().tightGapAfter,
                isLiveTail = item.streaming,
            )
        }

        cache.lastSettledList = settled
        cache.lastStreaming = item.streaming
        cache.lastSourceRowIndex = sourceRowIndex
        cache.lastParentTs = item.ts
        cache.lastTopGap = topGap
        return out
    }

    private fun computeExpansionSignature(
        row: ChatRow,
        thinkingDefaultExpanded: Boolean,
        activityDefaultExpanded: Boolean,
        expandedThinkingOverrides: Map<String, Boolean>,
        expandedActivityOverrides: Map<String, Boolean>,
    ): Int = when (row) {
        is ChatRow.Single -> {
            val item = row.item
            if (item is ThinkingBlock) {
                if (expandedThinkingOverrides[item.key] ?: thinkingDefaultExpanded) 1 else 0
            } else {
                0
            }
        }

        is ChatRow.ActivityGroup -> {
            val groupExpanded = expandedActivityOverrides[row.key] ?: activityDefaultExpanded
            if (!groupExpanded) {
                0
            } else {
                var h = 1
                for (child in row.items) {
                    if (child is ThinkingBlock) {
                        val te = expandedThinkingOverrides[child.key] ?: false
                        h = 31 * h + (if (te) 1 else 0)
                    }
                }
                h
            }
        }
    }

    private fun recordActiveBlockKeys(row: ChatRow, active: MutableSet<String>) {
        when (row) {
            is ChatRow.Single -> {
                if (row.item is ThinkingBlock || row.item is AssistantText) active += row.item.key
            }

            is ChatRow.ActivityGroup -> {
                for (child in row.items) {
                    if (child is ThinkingBlock) active += child.key
                }
            }
        }
    }

    private fun isSettledPrefixSame(
        prev: List<StreamingMarkdownChunk>,
        curr: List<StreamingMarkdownChunk>,
        count: Int,
    ): Boolean {
        if (count == 0) return true
        if (prev === curr && prev.size >= count) return true
        if (prev.size < count || curr.size < count) return false
        for (i in 0 until count) {
            if (prev[i] !== curr[i] && prev[i] != curr[i]) return false
        }
        return true
    }

    private fun areKeysIdentical(items: List<LazyChatItem>, keys: List<String>): Boolean {
        for (i in items.indices) {
            if (items[i].key != keys[i]) return false
        }
        return true
    }

    companion object {
        internal const val VIRTUALIZE_STREAMING_ASSISTANT_MIN_CHARS = 320
        internal const val VIRTUALIZE_SETTLED_ASSISTANT_MIN_CHARS = 1800
    }
}
