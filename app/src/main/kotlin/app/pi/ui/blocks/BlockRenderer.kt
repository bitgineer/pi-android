package app.pi.ui.blocks

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.pi.protocol.AssistantText
import app.pi.protocol.BranchSummary
import app.pi.protocol.CompactionMarker
import app.pi.protocol.DateSeparator
import app.pi.protocol.ErrorText
import app.pi.protocol.HookMessage
import app.pi.protocol.ModelChange
import app.pi.protocol.Notice
import app.pi.protocol.SkillInvocation
import app.pi.protocol.ThinkingBlock
import app.pi.protocol.ToolCall
import app.pi.protocol.PiImage
import app.pi.protocol.ToolDiff
import app.pi.protocol.TranscriptItem
import app.pi.protocol.UserMessage

/**
 * The one place a [TranscriptItem] becomes pixels.
 *
 * Every kind from docs/pi-android-ui-spec.md §7.4 has a renderer; [Notice]
 * covers App chrome. Callers put the items in a `LazyColumn` keyed by `item.key`
 * and pass the changes the reducer reports.
 *
 * **[ToolCall] is two levels deep** (P2-1, `docs/capability-gap.md` §4.9). pi's
 * `tool-execution` component renders a tool call through a per-tool renderer pair
 * (`packages/coding-agent/src/core/tools/renderers/index.ts:34-44`), and this function
 * makes the same dispatch on `item.toolName`: the eight built-ins get their own block, a
 * result carrying images and every other tool keep [ToolCallBlock]. The fallback is not a
 * gap: pi's own `withBuiltInRenderers` (`:51-63`) hands a tool with no built-in renderer
 * the definition's own renderer or nothing at all.
 *
 * **No `else` (F25 in `docs/rendering-review.md`).** [TranscriptItem] is a sealed
 * interface with exactly the 14 kinds above, so the
 * `else -> NoticeBlock("暂不支持的内容块")` this used to carry was unreachable: an
 * unknown *item* cannot exist, and the case that can — a newer pi's *event* —
 * never reaches this function, it is dropped in the reducer (`PiEvent.Unknown`,
 * `protocol/.../Transcript.kt`). The honest place for the "upgrade the app" row is
 * therefore that reducer branch, not here; leaving the branch in place only made
 * a newer item subtype compile silently instead of failing the build. A future
 * kind must be added to this `when` (and the `else` kept absent) so the compiler
 * names every place that needs it.
 *
 * F19: this function used to declare five optional
 * callbacks and its only caller supplied none of them, so five affordances were
 * unreachable while the blocks kept rendering labels for them. One has a target in
 * the app and is supplied (`onBranchClick`); the others had no target at all — no
 * image viewer, no full-screen diff route, no retry action, and (since the model
 * row stopped rendering, below) no model row to tap — so their parameters and the
 * labels they gated were deleted (`onImageClick`, `onDiffOpenFull`, `onErrorRetry`,
 * `onModelClick`) rather than left claiming a feature. Adding one back means adding
 * the surface it opens.
 *
 * @param hideThinking when true the thinking blocks are hidden entirely
 *   (pi's `hideThinkingBlock`).
 * @param thinkingDefaultExpanded collapsed by default, per spec principle 4.
 * @param toolsDefaultExpanded maps to pi's `app.tools.expand`.
 * @param onBranchClick the branch-summary row's tap; the host opens the session
 *   tree (the app's nearest equivalent of pi's branch jump).
 * @param showBilledCost pi's `showCacheMissNotices` (`core/settings-manager.ts:120`,
 *   default `false`). On, the compaction and branch-summary blocks print the
 *   summarization's own usage exactly as pi does
 *   (`modes/interactive/interactive-mode.ts:3802-3812`); off, they print nothing
 *   extra — F18 in `docs/rendering-review.md`.
 */
@Composable
fun BlockRenderer(
    item: TranscriptItem,
    modifier: Modifier = Modifier,
    hideThinking: Boolean = false,
    thinkingDefaultExpanded: Boolean = false,
    toolsDefaultExpanded: Boolean = false,
    showBilledCost: Boolean = false,
    onBranchClick: ((BranchSummary) -> Unit)? = null,
    /** §4.8: 编辑并从此分叉 — pi forks a session from a user message (`fork`, rpc-types.ts:62). */
    onForkFromMessage: ((String) -> Unit)? = null,
    /**
     * A tap on any image in the transcript — the user's attachment, a `read` of a
     * picture, a tool's screenshot, or an image written in a message's own markdown
     * (the assistant's body and the user's own bubble both render through
     * [app.pi.ui.render.PiMarkdownText]). It is the target F19
     * said was missing when it deleted the old
     * `onImageClick`; now that [PiImageViewer] exists, the callback has somewhere to
     * go and is supplied by `ChatScreen`. Null keeps every image inert.
     */
    onImageClick: ((List<PiImage>, Int) -> Unit)? = null,
    /**
     * `UiState.nowMs` — the ViewModel's 1 Hz coarse clock, or null when nothing in
     * the transcript is pending. Only [ShellBlock] reads it (a running `bash` is the
     * one card whose elapsed number is live; every other card's duration is pi's own
     * fixed figure), and it is handed down rather than read here so the renderer stays
     * a pure function of its parameters. See `UiState.nowMs` for why the value exists
     * and `UiState.hasPendingToolClock` for the predicate that publishes it.
     *
     * The default is null, so a caller that does not pass it keeps every block's
     * previous behaviour.
     */
    nowMs: Long? = null,
    /**
     * `app.appearance.showTimestamps`. The two rows that carry a clock — the user's own
     * bubble and a notice line — read this, and **the default is `false`, matching the
     * setting's own default**, so a caller that passes nothing draws neither.
     *
     * Before this parameter existed both clocks were unconditional and the setting reached
     * only the date separators, so turning it off emptied the separators and still left a time
     * on every message the user had written.
     */
    showTimestamps: Boolean = false,
    pairedDiff: ToolDiff? = null,
    onToggleThinking: ((String) -> Unit)? = null,
) {
    when (item) {
        is UserMessage -> UserMessageBlock(item, modifier, onForkFromMessage, onImageClick, showTimestamps)

        is AssistantText -> {
            val singleImageClick = androidx.compose.runtime.remember(onImageClick) {
                onImageClick?.let { open -> { img: PiImage -> open(listOf(img), 0) } }
            }
            AssistantTextBlock(
                item = item,
                modifier = modifier,
                onImageClick = singleImageClick,
            )
        }

        is ThinkingBlock -> if (!hideThinking) {
            val toggleCb = androidx.compose.runtime.remember(onToggleThinking, item.key) {
                onToggleThinking?.let { cb -> { cb(item.key) } }
            }
            ThinkingBlockBlock(
                item = item,
                modifier = modifier,
                defaultExpanded = thinkingDefaultExpanded,
                onToggleOverride = toggleCb,
            )
        }

        // P2-1: pi gives every built-in tool its own
        // renderer pair (`core/tools/renderers/index.ts:34-44` — read, bash, powershell,
        // edit, write, grep, find, ls), so each one gets its own block here rather than one
        // generic card. Every other tool goes to the generic card, which is exactly the set
        // pi itself has no built-in renderer for — its own fallback is
        // `withBuiltInRenderers` (`index.ts:51-63`).
        //
        // **A result that came back with images keeps the tool's own block.** This used to
        // be the one exception: `item.images.isNotEmpty()` dropped the row to the generic
        // card, on the grounds that the generic card was the only one painting images (F16
        // in `docs/rendering-review.md`) — so a `read` of a screenshot lost read's layout.
        // pi does not do that: it calls the tool's **own** result renderer
        // (`components/tool-execution.js:234`) and paints the result's image blocks beside
        // it (`:266-292`, appended at `:158`/`:166-173`), which is what every block now
        // does through [ToolImages]. `onImageClick` therefore reaches all of them, exactly
        // as it reached the generic card before.
        is ToolCall -> {
            val overriddenNativeTools = app.pi.ui.extension.LocalOverriddenNativeTools.current
            if (item.toolName in overriddenNativeTools) {
                ToolCallBlock(item, modifier, toolsDefaultExpanded, onImageClick, nowMs = nowMs)
            } else when (item.toolName) {
                "read" -> ReadBlock(item, modifier, toolsDefaultExpanded, onImageClick)
                "write" -> WriteBlock(item, modifier, toolsDefaultExpanded, onImageClick)
                "edit" -> EditBlock(item, modifier, toolsDefaultExpanded, pairedDiff = pairedDiff, onImageClick = onImageClick)
                "grep" -> GrepBlock(item, modifier, toolsDefaultExpanded, onImageClick)
                "find" -> FindBlock(item, modifier, toolsDefaultExpanded, onImageClick)
                "ls" -> LsBlock(item, modifier, toolsDefaultExpanded, onImageClick)
                // pi's two shells share one renderer factory (`index.ts:35-36`): the prompt
                // is the only difference between them, so they share one block here too.
                "bash", "powershell" -> ShellBlock(
                    item,
                    modifier,
                    toolsDefaultExpanded,
                    onImageClick = onImageClick,
                    nowMs = nowMs,
                )
                else -> ToolCallBlock(item, modifier, toolsDefaultExpanded, onImageClick, nowMs = nowMs)
            }
        }

        is ToolDiff -> DiffBlock(item, modifier, toolsDefaultExpanded)

        is CompactionMarker -> CompactionBlock(item, modifier, showBilledCost)

        is BranchSummary -> BranchSummaryBlock(item, modifier, onBranchClick, showBilledCost)

        is HookMessage -> HookMessageBlock(item, modifier, defaultExpanded = toolsDefaultExpanded)

        // 扩展自己的 `custom` 条目：有 `registerEntryRenderer` 才会进到这里（见 ChatScreen 的可见项过滤）。
        is app.pi.protocol.ExtensionEntry -> ExtensionEntryBlock(item, modifier, defaultExpanded = toolsDefaultExpanded)

        // **pi does not draw `model_change` in the transcript, so neither does this.**
        // The entry exists in the session file (`core/session-manager.ts:64`, written
        // at `:1099`) and the reducer keeps projecting it, but pi's own view of a
        // model switch is a *transient* one: its `showStatus("Model: <id>")` line
        // (`modes/interactive/interactive-mode.ts:4850`, `:4996`), which appends one
        // `theme.fg("dim", …)` line at the end of the chat container and **replaces
        // its text** on the next status update (`:3537-3553`) — it is not a row of the
        // transcript, and it is never persisted. The only surface that shows the entry
        // as a durable row is pi's session-tree selector
        // (`components/tree-selector.ts:600` labels it `[model: <id>]`, `:830`).
        //
        // The row is deliberately **not** replaced with a notice: pi's sentence is
        // English, momentary, and belongs to a status area this app does not have, so
        // inventing 「模型已切换」 here would be new copy claiming to be pi's. Where the
        // current model *is* shown is the AppBar's chip, which reads the same
        // `ModelChange.modelId` this row used to (`screens/ChatScreen.kt`); the item
        // stays in the list because it is that chip's fallback and one of the search
        // and export inputs.
        //
        // v2's 构件 10 (`06 §3`) draws this as a row; the user asked for it to go
        // (design decision D19), and pi agrees with the user.
        is ModelChange -> Unit

        is SkillInvocation -> SkillInvocationBlock(item, modifier, defaultExpanded = toolsDefaultExpanded)

        is ErrorText -> ErrorBlock(item, modifier)

        is DateSeparator -> DateSeparatorBlock(item, modifier)

        is Notice -> NoticeBlock(item, modifier, showTimestamps)
    }
}
