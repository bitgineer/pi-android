package app.pi.ui.blocks

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import app.pi.i18n.tr
import app.pi.protocol.PiImage
import app.pi.protocol.ToolCall
import app.pi.protocol.ToolStatus
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiIcons
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiPalette
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.StateTone
import app.pi.ui.theme.stateToneColor
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import app.pi.ui.components.rememberPiClipboard

/**
 * The chrome the per-tool blocks share with the generic tool card.
 *
 * `dist/core/tools/renderers/index.js:17-28` gives every built-in tool
 * its own renderer, but all eight share pi's *card*: one container whose colour is the
 * status (`toolPendingBg`/`toolSuccessBg`/`toolErrorBg`, `dist/modes/interactive/components/
 * tool-execution.js:200-204`), a title row, and a footer that says how long the call took
 * (`dist/core/tools/renderers/bash.js:68-69`). Only the title and the body differ per tool, so
 * only those live in the eight block files; everything below is the shared half, and
 * [ToolCallBlock] — the fallback card for a tool pi gives no renderer — is built from it too.
 *
 * Nothing here parses, formats or counts. The one thing all callers must get right is that
 * their *body* is computed outside composition and remembered: a tool row recomposes on
 * every 200 ms publication (`TOOL_UPDATE_THROTTLE_MS` in `protocol/.../Transcript.kt`), so nothing here may scan a result
 * (F31/F8 in `docs/rendering-review.md`).
 */

/**
 * The four states a tool card can be in — three from pi, one the app has to read.
 *
 * pi's wire carries three ([ToolStatus]). The fourth is what a call a **policy or
 * approval layer stopped before it ran** looks like: pi has no "rejected" axis at
 * all, and reports the blocker's own sentence as an *error* result with no execution
 * behind it (`packages/agent/src/agent-loop.ts:644-655`; this build ships no app-side
 * blocker any more, so it can only come from an extension the user installed).
 * `06 §4` gives that case its own word, glyph and colour because it is not a
 * failure — nothing ran — and `docs/extension-compatibility.md` §6.2 already asks the
 * app to render it as policy rather than error. This is the rendering half of that
 * gap; the other half (a transcript item that carries the distinction) would live in
 * the protocol layer.
 */
internal enum class ToolState { Running, Success, Failed, Rejected }

/** Status is a word, never only a colour. */
internal fun toolStateLabel(state: ToolState): String = when (state) {
    ToolState.Running -> tr("运行中", "Running")
    ToolState.Success -> tr("成功", "Done")
    ToolState.Failed -> tr("失败", "Failed")
    ToolState.Rejected -> tr("被拒", "Blocked")
}

/**
 * The **word** the header prints beside the glyph, or null when the glyph says it alone
 * (decision D4).
 *
 * `06 §4` gives each state a word as well as a symbol, and the pair used to be printed
 * unconditionally in the footer. Two of the four glyphs are ambiguous on their own — `…`
 * is also an ordinary prose ellipsis, and `⊘` is a policy stop that is deliberately not
 * the failure's `✗` — so those two keep their word beside the glyph. `✓` and `✗` are
 * self-evident, and the word is **not lost** for them: the glyph announces
 * [toolStateLabel] as its `contentDescription`, so a screen reader hears 「成功」 / 「失败」
 * where the row no longer paints them.
 */
internal fun toolStateWord(state: ToolState): String? = when (state) {
    ToolState.Running, ToolState.Rejected -> toolStateLabel(state)
    ToolState.Success, ToolState.Failed -> null
}

/** The state's tone — the third channel, resolved in one table (`06 §4`). */
internal fun toolStateTone(state: ToolState): StateTone = when (state) {
    ToolState.Running -> StateTone.Warning
    ToolState.Success -> StateTone.Success
    ToolState.Failed -> StateTone.Error
    // Decision D2: 被拒 is neither a failure nor a disabled state, so it takes the
    // neutral token rather than `error`. `StateTone.Rejected` resolves to
    // `bodyOnTool` (`theme/PiStateChip.kt`), the app's derived tool-body grey.
    ToolState.Rejected -> StateTone.Rejected
}

/**
 * A nested `codemode` call's status, in the card's own four states.
 *
 * pi's codemode renderer colours each call's status glyph by status
 * (`dist/extensions/codemode/renderer.js:26-40`: warning for `running`, success for `ok`,
 * error for `error`, muted for `cancelled`). This maps onto the four states the tool cards
 * already have, so the nested rows take the **same** tokens as every other state glyph in the
 * app and no colour is invented for them — a cancelled call takes the neutral 被拒 tone for
 * the same reason a blocked call does (nothing ran to completion).
 */
internal fun codemodeCallState(status: CodemodeCallStatus): ToolState = when (status) {
    CodemodeCallStatus.Running -> ToolState.Running
    CodemodeCallStatus.Ok -> ToolState.Success
    CodemodeCallStatus.Error -> ToolState.Failed
    CodemodeCallStatus.Cancelled -> ToolState.Rejected
    // A status a newer engine introduced: reported, not guessed at, and not painted as a
    // success. pi's own TUI prints `undefined` in this case; the neutral tone plus the
    // `?` glyph [codemodeCallIcon] answers says "unknown" without claiming either.
    CodemodeCallStatus.Unknown -> ToolState.Rejected
}

/**
 * The container colour of a tool card: pi's three status backgrounds, plus the
 * ground `06 §3` 构件 5 gives the fourth state (被拒 sits on the *pending* ground —
 * it did not fail, so it does not take the error surface).
 */
internal fun toolContainerColor(state: ToolState, palette: PiPalette): Color = when (state) {
    ToolState.Running -> palette.toolPendingBg
    ToolState.Success -> palette.toolSuccessBg
    ToolState.Failed -> palette.toolErrorBg
    ToolState.Rejected -> palette.toolPendingBg
}

/** The glyph, stripe and tick colour of a card: its state colour. */
internal fun toolAccentColor(state: ToolState, palette: PiPalette): Color =
    stateToneColor(toolStateTone(state), palette)

/**
 * The sentences that mean "this call never ran", in the words the layer that stopped
 * it used.
 *
 * pi's own fallback is `Tool execution was blocked` (`agent-loop.ts:644`), and the
 * app's permission gate writes the rest — its deny branch, its hard shell refusal,
 * its no-dialog branch and its headless branch. They are matched as a **prefix** of
 * the result text, which is exactly what pi puts there (`createErrorToolResult` sets
 * the whole text to the reason), so a tool that merely *mentions* one of these
 * sentences in its output cannot be mistaken for a blocked call.
 *
 * The list is deliberately conservative: an unrecognised error is a failure
 * (`06 §4`'s `✗ 失败`), never a guess at 被拒.
 */
private val BLOCKED_REASONS = listOf(
    "Tool execution was blocked",
)

/** Whether a result text is one of [BLOCKED_REASONS] — see that list for the rule. */
internal fun toolBlocked(output: String): Boolean {
    val text = output.trimStart()
    return BLOCKED_REASONS.any { text.startsWith(it) }
}

/**
 * Which of the four states a row is in.
 *
 * A blocked call reaches the app as `isError = true` (`docs/extension-compatibility.md`
 * §6.2), so the only signal separating [ToolState.Rejected] from [ToolState.Failed] is
 * the blocker's sentence — the same kind of read pi's text already needs elsewhere in
 * `ToolOutputParse.kt`, and the one this doc recommends.
 */
internal fun toolStateOf(item: ToolCall): ToolState = when {
    item.status == ToolStatus.Pending -> ToolState.Running
    item.status != ToolStatus.Error -> ToolState.Success
    toolBlocked(item.output) -> ToolState.Rejected
    else -> ToolState.Failed
}

/** The colour pi's token resolves to in this palette. */
private fun ToolCallToken.color(palette: PiPalette): Color = when (this) {
    ToolCallToken.ToolTitle -> palette.toolTitle
    ToolCallToken.Accent -> palette.accent
    ToolCallToken.ToolOutput -> palette.toolOutput
    ToolCallToken.Warning -> palette.warning
    ToolCallToken.Muted -> palette.muted
    ToolCallToken.Uncoloured -> palette.text
    ToolCallToken.Error -> palette.error
}

/**
 * A list of runs as one `AnnotatedString`: one span per run, in pi's own order.
 *
 * Split out of [ToolHeader] so a body row can carry pi's per-token colours too — the nested
 * `codemode` call rows are the case: pi paints a call's name `toolTitle`, its arguments
 * `muted`, its duration and cost `dim` and a failure's text `error`
 * (`dist/extensions/codemode/renderer.js:41-56`), and this app's header row had the only
 * implementation of "runs -> spans". [ToolHeader] now calls it with exactly the body it used
 * to build inline, so its output is unchanged.
 *
 * `Unspecified` when [runs] is empty, which leaves the caller's own colour in place.
 */
internal fun List<ToolCallPart>.toAnnotatedString(palette: PiPalette): AnnotatedString =
    buildAnnotatedString {
        forEach { part ->
            withStyle(
                SpanStyle(
                    color = part.token.color(palette),
                    fontWeight = if (part.bold) FontWeight.Bold else null,
                ),
            ) { append(part.text) }
        }
    }

/**
 * pi's `renderToolPath` (`core/tools/render-utils.js:57-63`), as one run: the path in
 * `accent`, or [fallback] in `toolOutput` where pi has no path to print.
 *
 * pi's three branches are `rawPath === null` → `[invalid arg]` in `error`, an empty value →
 * `theme.fg("toolOutput", "...")`, and otherwise `theme.fg("accent", shortenPath(value))`.
 * This app's callers always have a string, and they name the empty case in words
 * （「文件」/「未命名文件」）rather than with pi's `...` — the **text** is theirs, the **token**
 * is pi's, which is why only the token is taken from the source here.
 */
/**
 * Phone-friendly tail-preserving path shortener for narrow tool headers.
 * Keeps short paths verbatim; for long paths, preserves the filename and its immediate parent
 * (`…/blocks/EditBlock.kt`) so the file being touched is never clipped off the right edge.
 * Full paths are still preserved in `ToolActionMenu` (long-press copy) and syntax highlighters.
 */
internal fun shortenToolPathForPhone(path: String, maxChars: Int = 34): String {
    if (path.length <= maxChars) return path
    val normalized = path.replace('\\', '/')
    val trimmed = normalized.trimEnd('/')
    val parts = trimmed.split('/').filter { it.isNotEmpty() }
    if (parts.size <= 1) return path
    val tail2 = "…/${parts[parts.size - 2]}/${parts.last()}"
    if (tail2.length <= maxChars) return tail2
    val tail1 = "…/${parts.last()}"
    return if (tail1.length < path.length) tail1 else path
}

internal fun toolPathPart(path: String, fallback: String): ToolCallPart =
    if (path.isEmpty()) {
        ToolCallPart(fallback, ToolCallToken.ToolOutput)
    } else {
        ToolCallPart(shortenToolPathForPhone(path), ToolCallToken.Accent)
    }

/**
 * The card's title row, transcribed from v2's `ToolCard` header
 * (`direction-b-v2.html:740-747`, and `06 §2` 工具卡):
 *
 * ```
 * padding:7px 10px, gap 7
 *   字形      mono 12 状态色            <- `06 §4`'s glyph, always drawn
 *   工具名    mono 12 toolTitle + Bold  <- pi: fg("toolTitle", bold(toolName))
 *   主体      mono 12 分段取色          <- pi: the renderer's own fg(token, …) runs
 *   状态词    mono 12 text              <- only `…` / `⊘`; see [toolStateWord]
 *   右读数    mono 12 muted tab         <- the call's own reading (a duration, or a count)
 *   chevron   14, bodyOnTool            <- right while collapsed, down while expanded
 * ```
 *
 * **Everything on this row is monospace**, because everything on it is machine
 * language (rule 7 / `06 §2`「机器语言层一律等宽」). It used to set the subject in
 * M3's `bodyLarge` (15 sp, sans) and the tool name in `dim`; both were two steps
 * off v2 on a row the eye lands on first.
 *
 * **The subject is not one colour, because pi's is not.** Every built-in renderer builds its
 * call line out of several `theme.fg(token, …)` runs — `read`'s path is `accent` and its
 * `:1-50` is `warning`, `grep`'s pattern is `accent` while ` in <path>` is `toolOutput`, a
 * shell's whole line is `toolTitle`. v2 paints the whole subject `c-text`, and the user's
 * 「全修的一致」 ruling puts pi's semantics first, so the subject arrives as the runs the
 * renderer actually emits ([ToolCallPart]) and this composable only resolves their tokens.
 * Text, order, spacing, size and the monospace face are unchanged: **colour is the only
 * channel this parameter carries**.
 *
 * **The state is on this row now.** `06 §4`'s triple encoding used to live in
 * [ToolFooter] — 「页脚永远同时有符号与状态词」 — which spent a whole extra row (plus the
 * row gap above it) on every card saying what the header has room for. The glyph has
 * therefore moved here: always drawn, in [toolAccentColor]'s state colour, with
 * [toolStateLabel] as its `contentDescription`. The **word** follows it for the two
 * states whose glyph does not say enough on its own — `…` is also a prose ellipsis, and
 * `⊘` is a policy stop rather than a failure (decision D4) — while `✓` / `✗` print no
 * word, because a second channel that always repeats the first is not a second channel.
 * Nothing is lost to a screen reader: every state's glyph carries the word, so `✓` / `✗`
 * are still announced where they are no longer painted ([toolStateWord]).
 *
 * **The reading keeps its place at the right end.** It is the block's own string
 * (`@param right`), `maxLines = 1` and without a `weight`, so while a running call's
 * number grows (`0.3s` → `1m 0s`) the **subject** gives way — it is the only cell that
 * ellipsizes — rather than the number being clipped. That is the shape this row already
 * had before the glyph moved in; the glyph asks for no width reservation of its own, so
 * the one cost of the new cell is that the subject shortens by a glyph and a
 * [TOOL_HEADER_GAP].
 *
 * Nothing shifts under pi's own two themes: `toolTitle`, `text` and `accent` are the same
 * value there (`theme.ts`'s dark/light `toolTitle = text`, and both ship `accent` as the one
 * non-neutral hue), so this — like the name's `toolTitle` — only becomes visible under an
 * imported theme that distinguishes them. That is exactly the drift the palette exists to
 * prevent, and exactly the case the ruling is about.
 *
 * @param subject the call line's runs, in pi's order. A block with no pi recipe for its
 *   arguments passes one [ToolCallToken.Uncoloured] run.
 * @param state the call's state, which paints the glyph and decides whether the word is
 *   printed. Passed in rather than re-derived here: every block computes it once per
 *   composition with [toolStateOf], and one derivation is what keeps the glyph, the word
 *   and the card's own colours from disagreeing.
 * @param right the right-hand reading. The default is the duration alone; a block that
 *   has a count to report passes its own [toolHeaderReading] (`耗时 · N 行`, plus pi's
 *   exit code when the call has one), because only the block knows the number its own
 *   parse produced.
 * @param expanded whether the card is open, which only turns the chevron.
 * @param expandable false for a card with no body: the chevron is then not drawn at
 *   all, because an indicator that never changes is a lie.
 */
@Composable
internal fun ToolHeader(
    item: ToolCall,
    title: String,
    subject: List<ToolCallPart>,
    state: ToolState,
    modifier: Modifier = Modifier,
    expanded: Boolean = false,
    expandable: Boolean = true,
    right: String? = toolHeaderReading(item, state),
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val palette = PiTheme.palette
    val subjectText = remember(subject, palette) { subject.toAnnotatedString(palette) }
    val titleColor = if (state == ToolState.Failed) palette.error else palette.toolTitle
    // State 留到 graphicsLayer 里读，避免运行中每帧重组整条工具卡标题。
    val runningPulse: androidx.compose.runtime.State<Float>? = if (state == ToolState.Running && android.animation.ValueAnimator.areAnimatorsEnabled()) {
        rememberInfiniteTransition(label = "tool-run").animateFloat(
            initialValue = 0.25f,
            targetValue = 0.95f,
            animationSpec = infiniteRepeatable(
                animation = tween(TOOL_RUN_PULSE_MS, easing = PiMotion.emphasized),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "tool-run-alpha",
        )
    } else {
        null
    }
    val chevronAngle = animateFloatAsState(if (expanded) 90f else 0f, PiMotion.tweenQuick(), label = "tool-chevron")

    Row(
        modifier = modifier
            .fillMaxWidth()
            .semantics { contentDescription = "${toolStateLabel(state)} $title" },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            modifier = if (state == ToolState.Running) {
                Modifier.graphicsLayer { alpha = runningPulse?.value ?: 0.85f }
            } else {
                Modifier
            },
            style = PiTheme.text.monoSmall.copy(fontWeight = FontWeight.Bold),
            color = titleColor,
            maxLines = 1,
        )
        Spacer(Modifier.width(TOOL_HEADER_GAP))
        Text(
            text = subjectText,
            modifier = Modifier.weight(1f),
            style = PiTheme.text.monoSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (trailing != null) {
            Spacer(Modifier.width(TOOL_HEADER_GAP))
            trailing()
        }
        if (right != null) {
            Spacer(Modifier.width(TOOL_HEADER_GAP))
            Text(
                text = right,
                style = PiTheme.text.monoSmall,
                color = if (state == ToolState.Failed) palette.error else palette.muted,
                maxLines = 1,
            )
        }
        if (expandable) {
            Spacer(Modifier.width(TOOL_HEADER_GAP))
            Icon(
                imageVector = PiIcons.ChevronRight,
                contentDescription = null,
                modifier = Modifier
                    .size(15.dp)
                    .graphicsLayer { rotationZ = chevronAngle.value },
                tint = palette.bodyOnTool,
            )
        }
    }
}

/** `06 §2` 工具卡 标题行 `gap:7`. One consumer, one spelling. */
private val TOOL_HEADER_GAP = 7.dp

/** 运行中工具卡圆点的呼吸周期：一次状态动画的时长，不是手势曲线，保留原值。 */
private const val TOOL_RUN_PULSE_MS = 800

/**
 * The reading a tool card prints at its header's right end: **how long the call took and
 * how much came back**, joined by ` · `.
 *
 * ```
 *   598ms                       a file tool, no usable count
 *   0.9s · 8 行                 a shell, with the output's line count
 *   42.1s · 退出码 3            a failed shell
 *   1.2s · 退出码 1 · 12 处 · 3 个文件
 *   没有执行                     a 被拒 call: nothing ran, so nothing was measured
 * ```
 *
 * **Every number here is one the block already computed.** [count] / [unit] / [extra] are
 * passed in by the caller from the parse it already `remember`s (`read`/`write`'s
 * `body.totalLines`, `grep`'s `body.matchCount` + `body.fileCount`, `find`/`ls`'s
 * `body.entryCount`, `edit`'s `lineCount(output)`, a shell's own `lines`), and [elapsedMs]
 * / [exitCode] come from the row's scalar fields — the shell passes its *parsed* exit code
 * (`ToolOutputParse.shellExitCode`, which also reads pi's `Command exited with code N`
 * sentence). Nothing in this function scans or parses a result: it formats numbers the
 * caller had, which is what keeps the F31/F8 rule at the top of this file (and the reason
 * the previous footer took `lines` as a parameter at all).
 *
 * The duration's **spelling belongs to the tool family**: pi measures the two shells with
 * its own formatter (`dist/core/tools/render-utils.js:81-91` — `Elapsed`/`Took`, switching to
 * `1m 30s` / `1h 5m 30s` past a minute, which is 0.86.1's change) and the file tools with
 * the app's `598ms` / `1s` / `1m30s` ([formatDuration]). Both spellings are pi's, and
 * `ToolOutputParse.formatDuration` is the shell one verbatim.
 *
 * **被拒 has no duration**: nothing ran (`06 §3` 构件 5), so the state's own sentence takes
 * the slot. This is the one place the state changes the reading, and it is why `state` is a
 * parameter rather than re-derived from [item] here.
 *
 * @param count how many things the tool returned, in [unit] (`16`, `12`); 0 prints nothing —
 *   `0 行` on every empty result would be a row of noise, and pi prints no such line either.
 * @param extra one further count the card reports beside the main one, already spelled
 *   (`"3 个文件"`); null when there is none.
 */
internal fun toolHeaderReading(
    item: ToolCall,
    state: ToolState,
    elapsedMs: Long? = item.elapsedMs,
    exitCode: Int? = item.exitCode,
    count: Int = 0,
    unit: String = tr("行", if (count == 1) "line" else "lines"),
    extra: String? = null,
    showElapsed: Boolean = true,
): String? {
    if (state == ToolState.Rejected) return TOOL_REJECTED_READING
    val parts = mutableListOf<String>()
    if (showElapsed) {
        elapsedMs?.let {
            parts += if (item.toolName == "bash" || item.toolName == "powershell") {
                ToolOutputParse.formatDuration(it)
            } else {
                formatDuration(it)
            }
        }
    }
    // 退出码只有**调用结束后且非 0**才显示：成功（0）已由卡片绿色状态点表达，避免每张卡片都重复打印「退出码 0」。
    // 而 `shellExitCode` 是从当前输出尾巴里正则刮出来的，运行中也不得提前显示。
    if (state != ToolState.Running) exitCode?.takeIf { it != 0 }?.let { parts += tr("退出码 $it", "exit $it") }
    if (count > 0) parts += "$count $unit"
    extra?.let { parts += it }
    return if (parts.isEmpty()) null else parts.joinToString(" · ")
}

/** What a 被拒 call's reading says (`06 §3` 构件 5), in place of a duration it never had. */
internal val TOOL_REJECTED_READING: String get() = tr("没有执行", "Not executed")

/**
 * The card's conditional footer row: **only** what the header's reading cannot carry —
 * `已截断` and `无输出` ([toolFooterText]).
 *
 * The row used to be unconditional and to repeat the state (`06 §4`'s 「页脚永远同时有符号
 * 与状态词」: glyph + word + duration tick). All of that moved to the header — the glyph and
 * the word as the row's first cells ([ToolHeader], with the word announced through the
 * glyph's `contentDescription` for the two states that no longer print it), and the duration
 * into the reading — so what is left is the one category of fact that has no home on a
 * one-line header: a condition that is only sometimes true. A card with neither condition
 * therefore draws **no footer row at all**, which is where this pass buys its height.
 *
 * That is also why [text] is nullable and why there is no meter here: the tick
 * (`DurationMeter`) was the *ordinal* reading of the number the reading now prints as text
 * (`04 §1.1`: 刻度是补充，不是替代 — the text is the reading, the tick merely repeated it),
 * and a row that usually does not exist cannot be where the tick lives. The component
 * itself stays (`theme/PiMeter.kt`): the workspaces screen's own progress bars still use it.
 *
 * [text]'s two sentences are conditional by construction, so `null` means "say nothing" and
 * the caller needs no second decision — which is what lets the four blocks that used to
 * assemble their own footers share this one row.
 *
 * There is **no expand label** on this row: v2's disclosure is the header chevron
 * (`direction-b-v2.html:746`), and the card body is itself the hit target
 * (`Modifier.toggleContent`), so a second label-sized affordance would be a fourth
 * place to tap for the same gesture.
 */
@Composable
internal fun ToolFooter(
    text: String?,
    modifier: Modifier = Modifier,
) {
    if (text == null) return
    val palette = PiTheme.palette
    Text(
        text = text,
        modifier = modifier.fillMaxWidth(),
        style = PiTheme.text.monoSmall,
        color = palette.text,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * The second-level disclosure: pi's `... (N more lines, … to expand)`
 * (`core/tools/renderers/read.ts:133-135`, `grep.ts:53-55`, `write.ts:121-123`).
 *
 * pi has two expansions on a tool card: the card itself (its `options.expanded`) and the
 * keybound one that stops cutting the body at the preview count. The app keeps both — the
 * card's content region toggles the first (`Modifier.toggleContent`), and this label is the
 * second, which is why it is a real tap target rather than a hint. It is bounded by the
 * app's own budget, and whatever is still left over is reported in words, not painted.
 */
@Composable
internal fun ExpandAllLabel(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        modifier = modifier
            .clickable(onClickLabel = tr("展开全部输出", "Show full output"), onClick = onClick)
            .padding(vertical = PiSpacing.tiny),
        style = MaterialTheme.typography.labelMedium,
        color = PiTheme.palette.accent,
    )
}

/**
 * pi's warning line under a result, in this app's language.
 *
 * pi prints `[Full output: <path>. Truncated: …]` in the warning colour
 * (`dist/core/tools/renderers/bash.js:53-67`, `dist/core/tools/renderers/grep.js:197-206`), after the body and
 * before the elapsed line. The path is the one part of a truncation report a user needs
 * elsewhere, so the line copies it on tap.
 */
@Composable
internal fun ToolNotice(
    text: String,
    copyOnTap: String?,
    modifier: Modifier = Modifier,
) {
    val palette = PiTheme.palette
    val clipboard = rememberPiClipboard()
    val target = copyOnTap
    val tap = if (target == null) {
        Modifier
    } else {
        Modifier.clickable(onClickLabel = tr("复制完整输出路径", "Copy full output path")) {
            clipboard.copy(target)
        }
    }
    Text(
        text = text,
        style = PiTheme.text.meta,
        color = palette.warning,
        modifier = modifier.then(tap),
    )
}

/**
 * The card itself: the shared left inset, pi's status container, the one content-region
 * gesture (`Modifier.toggleContent`, F28), and the block's own column of rows.
 *
 * [ToolRailFrame] wraps the card rather than the card wrapping the frame, because the
 * inset is the card's **outer** edge — outside the surface that carries the tap gesture,
 * exactly as v2 draws it (`marginLeft:-26; paddingLeft:26`). There is no rail line and no
 * node in that margin any more: the state glyph is the header row's first cell
 * ([ToolHeader]), and the rail was removed with it (`ToolRail.kt`'s KDoc).
 *
 * The rows inset by [ToolCardRowPadding] (10 horizontally, 7 vertically), which is v2's own
 * `padding:7px 10px` on this card's rows rather than the default card's 12 / the shared
 * [BlockCardRowPadding]'s 6.
 *
 * The container is **not bordered**: `06 §2` gives it a 1 px status-coloured outline at
 * 35 %, and the official renderer's card has no border at all — a `Box` with the status
 * background and nothing else (`modes/interactive/components/dist/modes/interactive/components/tool-execution.js:200-204`).
 * The fill is the state's first channel and the header glyph is its second, so the third
 * was a frame around an already-coloured card; on a phone that frame is the width of the
 * whole row's silhouette, which is the one thing the card does not need to spend.
 *
 * The corner radius is v2's original tool-card radius of **8** (`TOOL_CARD_SHAPE` below),
 * passed explicitly because [BlockCardShape] — the default the diff, error and custom cards
 * share — is 10.
 */
@Composable
internal fun ToolCard(
    item: ToolCall,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    expandable: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val palette = PiTheme.palette
    val state = toolStateOf(item)
    val stateAccent = toolAccentColor(state, palette)
    ToolRailFrame(modifier = modifier) {
        BlockCard(
            color = toolContainerColor(state, palette),
            // LazyColumn 内不挂 animateContentSize：运行中流式输出与收起锚点（anchor.onCollapse）
            // 都不再被 160ms 高度动画拉扯，展开/收起大工具输出零掉帧、零回跳。
            modifier = if (expandable) Modifier.toggleContent(expanded, onToggle) else Modifier,
            // 层级差就是状态：已结束的工具卡是 Flat 内容（不投影、不抢注意力），
            // 运行中的那一枚升为 Raised 悬浮 —— 浅色主题多一层柔影、深色主题多一道顶缘高光，
            // 整条转录里只有它浮起来，焦点不需要靠加粗去抢。
            // LazyColumn 内部卡片统一使用 Flat，避免投影被行边界裁剪；
            // 运行态通过更鲜明的语义描边 + 左侧脉动圆点一眼区分。
            depth = PiDepth.Flat,
            borderColor = if (state == ToolState.Running) stateAccent.copy(alpha = 0.36f) else null,
            padding = ToolCardRowPadding,
            shape = TOOL_CARD_SHAPE,
            content = content,
        )
    }
}

internal val TOOL_CARD_SHAPE = PiShapes.card

/**
 * The long-press actions of §4.8, shared by every tool card: the command, the output, and
 * pi's own record of where a truncated result's remainder went.
 *
 * [command] is the tool's own argument (see [toolCommandText]); a tool whose arguments are
 * none of pi's spellings gets no command entry rather than a wrong one.
 *
 * **Every entry copies the whole field, never the preview on screen.** The card shows
 * `headLines` / the renderer's preview count and a `已截断` footer when that is less than
 * what pi returned, so `复制输出` taking `output` — pi's full result — is the only thing
 * that makes the truncated card safe to work from. That was already true and stays true;
 * the distinction matters more now that the body is a selection scope, because a selection
 * can only ever grab the preview on screen.
 *
 * The body is a selection scope (`BlockCard` → [SelectableContent]), so a long press on the
 * output selects it and the menu is reached by long-pressing the card's **chrome** — the
 * inset outside the container, the padding outside a text node. There is no ⋮ button: it
 * would cost 32 dp of width on every tool card, which on a phone is width the command line
 * and the output do not have (see [BlockActionMenu]).
 */
@Composable
internal fun ToolActionMenu(
    command: String?,
    output: String,
    fullOutputPath: String?,
    content: @Composable () -> Unit,
) {
    val clipboard = rememberPiClipboard()
    BlockActionMenu(
        actions = buildList {
            if (command != null) {
                add(BlockAction(tr("复制命令", "Copy command")) { clipboard.copy(command) })
            }
            if (output.isNotEmpty()) {
                add(BlockAction(tr("复制输出", "Copy output")) { clipboard.copy(output) })
            }
            if (fullOutputPath != null) {
                add(BlockAction(tr("复制完整输出路径", "Copy full output path")) { clipboard.copy(fullOutputPath) })
            }
        },
        content = content,
    )
}

/**
 * The command-ish argument of a tool call, in pi's own field names, or null.
 *
 * pi's schemas use `command` for the shell tools, `path` for `read`/`write`/`ls`, `pattern`
 * for the searches, and `file_path` as `edit`'s alternative spelling
 * (`core/tools/renderers/edit.ts:59-64` keeps both).
 */
internal fun toolCommandText(args: JsonObject?): String? =
    listOf("command", "file_path", "path", "pattern").firstNotNullOfOrNull { key ->
        (args?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

/**
 * The card's footer text — the **one** exit point for that row, shared by every tool card:
 * `已截断` when our scan cut pi's result, `无输出` when a settled call returned nothing, and
 * `null` when neither is true (the common case, and the one that draws no footer row at all).
 *
 * Everything else the row used to carry is in the header now: the state's word and glyph
 * ([ToolHeader]), the duration, the exit code and the row's own count ([toolHeaderReading]).
 * This function therefore takes **no count**: the number would have nothing to print into,
 * and the count that *is* printed comes from the same remembered parse the caller hands the
 * reading (see that function's KDoc for the F31 rule this keeps).
 *
 * A blocked call says nothing here: pi measured nothing and returned no rows, so the two
 * conditions below could only describe a call that never ran. `06 §3` 构件 5 states that fact
 * in the reading instead ([TOOL_REJECTED_READING]) — and it is stated once, in one place,
 * rather than in a footer three blocks used to assemble for themselves.
 *
 * `无输出` waits for the call to settle (`state != ToolState.Running`): while a call is still
 * pending it has produced nothing *yet*, and pi's own bash renderer only prints its no-output
 * line for a finished result (`dist/core/tools/renderers/bash.js:53-67`). Before this was one
 * function, that guard existed only in `ShellBlock`'s private copy, so a pending `read` said
 * `无输出` about output it had not received.
 */
internal fun toolFooterText(item: ToolCall, state: ToolState): String? {
    if (state == ToolState.Rejected) return null
    val parts = mutableListOf<String>()
    if (item.outputTruncated) parts += tr("已截断", "Truncated")
    if (state != ToolState.Running && item.output.isEmpty()) parts += tr("无输出", "No output")
    return if (parts.isEmpty()) null else parts.joinToString(" · ")
}

/**
 * The images a tool returned, painted **after the card's body and before its footer**, and
 * **independently of whether the card is expanded**.
 *
 * F16: the images a tool returned were parsed into
 * `ToolCall.images` and then never painted, so the row showed only the `[image]` marker
 * `protocol/.../Events.kt`'s `contentText` substitutes. pi paints them — `components/
 * tool-execution.js:266-292` builds an image component for every `content[type=image]`
 * block, appends it after the renderer's own output (`:158`, `:166-173`), and gates the
 * whole thing on the terminal's image capability rather than on `expanded`; where the
 * terminal cannot show graphics pi prints fallback text instead (`packages/tui/src/
 * components/image.ts:97-104`: `[Image: <mime> <WxH>]`). A phone can always show them, so
 * this is pi's graphics branch, and the grid's labelled placeholder is the decode-failure
 * fallback that stands in for pi's text branch.
 *
 * **Every built-in tool block paints them**, not just the generic card: pi calls the tool's
 * *own* result renderer and adds the images beside it (`tool-execution.js:234`), so a `read`
 * of a screenshot keeps read's layout *and* shows the picture. This used to be the reason
 * `BlockRenderer` dropped to the generic card whenever `item.images` was non-empty — which
 * silently threw away the per-tool layout the app had just been given.
 *
 * pi wraps only the *text* of a result in the region that toggles the card
 * (`dist/modes/interactive/components/tool-execution.js:200-204`), so a tap on a screenshot must not collapse the card. This
 * used to be a no-op tap detector that swallowed the gesture and did nothing else — the
 * user's report was 「点一下它只会展开，图片没有反应」. The cell now owns the tap
 * (`ImageGridBlock`'s own `clickable`, the deepest node, so it is dispatched before the
 * card's `toggleContent`), and it opens the picture instead: image → viewer, every other
 * part of the card → expand/collapse, exactly as before.
 *
 * Nothing is drawn for an empty list, so a call site does not need its own guard.
 */
@Composable
internal fun ToolImages(
    images: List<PiImage>,
    onImageClick: ((List<PiImage>, Int) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    if (images.isEmpty()) return
    val screenWidthDp = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp
    val inSpine = LocalInActivitySpine.current
    val horizontalOverhead = if (inSpine) 44.dp else 28.dp
    val maxWidthDp = (screenWidthDp.dp - PiSpacing.pageHorizontal * 2 - horizontalOverhead)
        .coerceAtLeast(120.dp)
    ImageGridBlock(
        images = images,
        modifier = modifier.padding(top = PiSpacing.tiny),
        onImageClick = onImageClick,
        maxWidthDp = maxWidthDp,
    )
}

/**
 * pi's `[invalid content arg - expected string]` case
 * (`core/tools/renderers/write.ts:108-109`), said in this app's words: a settled `write`
 * whose arguments carried no content.
 */
internal val TOOL_INVALID_CONTENT: String get() = tr("参数里没有文件内容。", "Missing file content in arguments.")

/** A result whose text was cut by our own scan budget, so a block can say so. */
internal val TOOL_SCAN_CAPPED_HINT: String get() = tr("输出过长，只解析了前面一部分。", "Output too long; only the beginning was parsed.")
