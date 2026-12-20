package app.pi.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.pi.protocol.AssistantText
import app.pi.protocol.BranchSummary
import app.pi.protocol.PiImage
import app.pi.protocol.ThinkingBlock
import app.pi.protocol.ToolCall
import app.pi.protocol.ToolStatus
import app.pi.protocol.TranscriptItem
import app.pi.protocol.UserMessage
import app.pi.ui.UiPrefs
import app.pi.ui.blocks.ActivityGroupVirtualHeaderSlice
import app.pi.ui.blocks.ActivityGroupVirtualStepSlice
import app.pi.ui.blocks.AssistantVirtualChunkSlice
import app.pi.ui.blocks.BlockRenderer
import app.pi.ui.blocks.LocalTranscriptRowAnchor
import app.pi.ui.blocks.ThinkingVirtualChunkSlice
import app.pi.ui.blocks.ThinkingVirtualHeaderSlice
import app.pi.ui.blocks.TranscriptRowAnchor
import app.pi.ui.chat.TailFollow
import app.pi.ui.chat.activity.ActivityGroupBlock
import app.pi.ui.chat.activity.ChatRow
import app.pi.ui.chat.activity.LazyChatItem
import app.pi.ui.chat.activity.StableToolDiffMap
import app.pi.ui.render.LocalPiMarkdownImmediate
import app.pi.ui.render.LocalPiMarkdownParsed
import app.pi.ui.render.RowHeightCache
import app.pi.ui.render.gapFor
import app.pi.ui.render.hasPiMarkdownDocCached
import app.pi.ui.render.piMarkdownParseBudget
import app.pi.ui.render.rememberedRowHeight
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiTheme

/**
 * Virtualized transcript item renderer extracted from [ChatScreen] so the main
 * conversation screen stays concise while keeping Compose skipping invariants intact.
 */
internal fun LazyListScope.chatTranscriptItems(
    lazyItems: List<LazyChatItem>,
    listState: LazyListState,
    prefs: UiPrefs,
    searchHitsNow: SearchHits,
    currentMatchSourceRow: Int,
    latestFollowing: Boolean,
    tail: TailFollow,
    nowMs: Long?,
    pairedDiffByCallId: StableToolDiffMap,
    freshRowKeys: Set<String>,
    restoring: Boolean,
    thinkingDefaultExpanded: Boolean,
    toolsExpanded: Boolean,
    resolveAssistantTarget: (String) -> Pair<TranscriptItem, String>?,
    onBranchClick: (BranchSummary) -> Unit,
    onForkFromMessage: (String) -> Unit,
    onImageClick: (List<PiImage>, Int) -> Unit,
    singleImageClick: (PiImage) -> Unit,
    onToggleStandaloneThinking: (String) -> Unit,
    onToggleSpineThinking: (String) -> Unit,
    onToggleActivity: (String) -> Unit,
) {
    val typographyProfile = prefs.typographyProfile
    itemsIndexed(
        lazyItems,
        key = { _, item -> item.key },
        contentType = { _, item ->
            when (item) {
                is LazyChatItem.Row -> when (val row = item.row) {
                    is ChatRow.Single -> row.item::class
                    is ChatRow.ActivityGroup -> ChatRow.ActivityGroup::class
                }

                is LazyChatItem.ThinkingHeader -> if (item.inActivityGroup != null) "v_think_hdr_spine" else "v_think_hdr"
                is LazyChatItem.ThinkingChunk -> if (item.inActivityGroup != null) "v_think_chunk_spine" else "v_think_chunk"
                is LazyChatItem.AssistantChunk -> "v_asst_chunk"
                is LazyChatItem.ActivityHeader -> "v_act_hdr"
                is LazyChatItem.ActivityStep -> item.child::class
            }
        },
    ) { index, lazyItem ->
        val topPad = lazyItem.topGap?.let { typographyProfile.gapFor(it) } ?: 0.dp
        val isMatch = searchHitsNow.present.contains(lazyItem.sourceRowIndex)
        val isCurrentMatch = isMatch && currentMatchSourceRow == lazyItem.sourceRowIndex
        val highlightModifier = when {
            isCurrentMatch -> Modifier
                .border(1.5.dp, PiTheme.palette.borderAccent, PiShapes.card)
                .background(PiTheme.palette.searchMatchBg, PiShapes.card)

            isMatch -> Modifier.background(PiTheme.palette.searchMatchBg, PiShapes.card)
            else -> Modifier
        }
        val sliceModifier = (if (topPad > 0.dp) Modifier.padding(top = topPad) else Modifier)
            .then(highlightModifier)

        when (lazyItem) {
            is LazyChatItem.ThinkingChunk -> {
                ThinkingVirtualChunkSlice(
                    slice = lazyItem,
                    modifier = sliceModifier,
                )
            }

            is LazyChatItem.AssistantChunk -> {
                AssistantVirtualChunkSlice(
                    slice = lazyItem,
                    resolveAssistantTarget = resolveAssistantTarget,
                    onImageClick = singleImageClick,
                    modifier = sliceModifier,
                )
            }

            is LazyChatItem.ThinkingHeader -> {
                ThinkingVirtualHeaderSlice(
                    slice = lazyItem,
                    onToggle = if (lazyItem.inActivityGroup != null) {
                        onToggleSpineThinking
                    } else {
                        onToggleStandaloneThinking
                    },
                    modifier = sliceModifier,
                )
            }

            is LazyChatItem.ActivityHeader -> {
                ActivityGroupVirtualHeaderSlice(
                    slice = lazyItem,
                    onToggle = onToggleActivity,
                    modifier = sliceModifier,
                )
            }

            is LazyChatItem.ActivityStep -> {
                val rowAnchor = remember(listState, index, lazyItem.key) {
                    TranscriptRowAnchor(
                        listState = listState,
                        index = index,
                        isFollowing = { latestFollowing },
                        onLocalLayoutToggle = { tail.holdOnLocalLayoutToggle() },
                        onEvictHeight = { RowHeightCache.shared.evict(lazyItem.key) },
                    )
                }
                CompositionLocalProvider(LocalTranscriptRowAnchor provides rowAnchor) {
                    ActivityGroupVirtualStepSlice(
                        slice = lazyItem,
                        hideThinking = prefs.hideThinkingBlock,
                        showBilledCost = prefs.showCompactionCostNotices,
                        showTimestamps = prefs.showTimestamps,
                        onBranchClick = onBranchClick,
                        onForkFromMessage = onForkFromMessage,
                        onImageClick = onImageClick,
                        onToggleThinking = onToggleSpineThinking,
                        nowMs = if (lazyItem.child is ToolCall && lazyItem.child.status == ToolStatus.Pending) {
                            nowMs
                        } else {
                            null
                        },
                        pairedDiff = (lazyItem.child as? ToolCall)?.let { pairedDiffByCallId[it.toolCallId] },
                        modifier = sliceModifier,
                    )
                }
            }

            is LazyChatItem.Row -> {
                val row = lazyItem.row
                val singleItem = (row as? ChatRow.Single)?.item
                val streamingRow = (singleItem as? AssistantText)?.streaming == true ||
                    (singleItem as? ThinkingBlock)?.streaming == true ||
                    (row as? ChatRow.ActivityGroup)?.summary?.isRunning == true
                val itemText = when (singleItem) {
                    is AssistantText -> singleItem.text
                    is UserMessage -> singleItem.text
                    is ThinkingBlock -> singleItem.text
                    else -> null
                }
                val hasMarkdownContent = !streamingRow &&
                    (singleItem is AssistantText || singleItem is UserMessage) &&
                    !itemText.isNullOrBlank()
                val enteringFromAbove = androidx.compose.runtime.snapshots.Snapshot
                    .withoutReadObservation { index <= listState.firstVisibleItemIndex }
                val itemCharCount = itemText?.length ?: 0
                val docCached = !itemText.isNullOrEmpty() && hasPiMarkdownDocCached(itemText)
                val allowSyncFromAbove = enteringFromAbove &&
                    !docCached &&
                    itemCharCount <= 16_384 &&
                    piMarkdownParseBudget.allow(System.nanoTime())
                val immediateMarkdown = !streamingRow && (
                    allowSyncFromAbove || (
                        RowHeightCache.shared.of(row.key) == null &&
                            (row.key in freshRowKeys || restoring) &&
                            piMarkdownParseBudget.allow(System.nanoTime())
                        )
                    )
                val syncReadyOnFrame0 = !hasMarkdownContent ||
                    docCached ||
                    immediateMarkdown ||
                    itemCharCount <= app.pi.ui.render.PI_MARKDOWN_SYNC_SETTLED_LIMIT
                val markdownParsed = remember(row.key) { mutableStateOf(syncReadyOnFrame0) }
                val onMarkdownParsed: () -> Unit = remember(markdownParsed) { { markdownParsed.value = true } }
                val rowModifier = sliceModifier.rememberedRowHeight(
                    rowKey = row.key,
                    contentReady = markdownParsed.value,
                    hasMarkdown = hasMarkdownContent,
                )
                val rowAnchor = remember(listState, index, row.key) {
                    TranscriptRowAnchor(
                        listState = listState,
                        index = index,
                        isFollowing = { latestFollowing },
                        onLocalLayoutToggle = { tail.holdOnLocalLayoutToggle() },
                        onEvictHeight = { RowHeightCache.shared.evict(row.key) },
                    )
                }
                CompositionLocalProvider(
                    LocalTranscriptRowAnchor provides rowAnchor,
                    LocalPiMarkdownImmediate provides immediateMarkdown,
                    LocalPiMarkdownParsed provides if (markdownParsed.value) null else onMarkdownParsed,
                ) {
                    when (row) {
                        is ChatRow.Single -> BlockRenderer(
                            item = row.item,
                            modifier = rowModifier,
                            hideThinking = prefs.hideThinkingBlock,
                            thinkingDefaultExpanded = thinkingDefaultExpanded,
                            toolsDefaultExpanded = toolsExpanded,
                            showBilledCost = prefs.showCompactionCostNotices,
                            showTimestamps = prefs.showTimestamps,
                            onBranchClick = onBranchClick,
                            onForkFromMessage = onForkFromMessage,
                            onImageClick = onImageClick,
                            nowMs = if (row.item is ToolCall && row.item.status == ToolStatus.Pending) nowMs else null,
                            pairedDiff = (row.item as? ToolCall)?.let { pairedDiffByCallId[it.toolCallId] },
                            onToggleThinking = onToggleStandaloneThinking,
                        )

                        is ChatRow.ActivityGroup -> {
                            val toggleGroup = remember(row.key, onToggleActivity) {
                                { onToggleActivity(row.key) }
                            }
                            ActivityGroupBlock(
                                group = row,
                                pairedDiffByCallId = pairedDiffByCallId,
                                modifier = rowModifier,
                                hideThinking = prefs.hideThinkingBlock,
                                defaultExpanded = toolsExpanded,
                                showBilledCost = prefs.showCompactionCostNotices,
                                showTimestamps = prefs.showTimestamps,
                                onBranchClick = onBranchClick,
                                onForkFromMessage = onForkFromMessage,
                                onImageClick = onImageClick,
                                nowMs = if (row.summary.hasPendingTool) nowMs else null,
                                onToggleOverride = toggleGroup,
                            )
                        }
                    }
                }
            }
        }
    }
}
