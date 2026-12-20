package app.pi.protocol

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Lifecycle state of one tool invocation, driving the card's container colour. */
enum class ToolStatus { Pending, Success, Error }

/**
 * One rendered block in the conversation stream.
 *
 * [key] is stable for the life of a block — it is either pi's own entry id or a
 * synthesised id for a live block — which is what lets the UI keep scroll
 * position and animate the right row. See docs/pi-android-ui-spec.md §4.2.
 *
 * The sealed hierarchy covers the 13 block kinds the app renders, listed in
 * docs/pi-android-ui-spec.md §7.4: user-message, assistant-text,
 * thinking-block, tool-execution, tool-diff, compaction, branch-summary,
 * hook-message, model-change, skill-invocation, message-images
 * (carried by [UserMessage.images]), error-text and date-separator. §7.4's
 * fourteenth row, `system-prompt`, was deleted in F22 — no wire data could
 * produce it (pi has no `system_prompt` entry, and no RPC command returns the
 * prompt), so the item, its block and the `onSystemPrompt` hook went together
 * and the spec row should follow. [Notice] stays for the few single-line status
 * rows (auto-retry, extension errors) that are App chrome rather than pi
 * content.
 */
sealed interface TranscriptItem {
    val key: String
    val ts: Long
}

data class UserMessage(
    override val key: String,
    override val ts: Long,
    val text: String,
    val images: List<PiImage> = emptyList(),
) : TranscriptItem

data class AssistantText(
    override val key: String,
    override val ts: Long,
    val text: String,
    val streaming: Boolean = false,
) : TranscriptItem

data class ThinkingBlock(
    override val key: String,
    override val ts: Long,
    val text: String,
    val streaming: Boolean = true,
    /** pi's thinking level at the time, naming the left colour bar's token. */
    val level: String? = null,
    /** Filled in when the block closes; drives the collapsed "思考 12s" line. */
    val elapsedMs: Long? = null,
) : TranscriptItem

data class ToolCall(
    override val key: String,
    override val ts: Long,
    val toolCallId: String,
    val toolName: String,
    val args: JsonObject? = null,
    val status: ToolStatus = ToolStatus.Pending,
    val output: String = "",
    val isError: Boolean = false,
    val details: JsonElement? = null,
    /**
     * The **latest in-flight** `details` a running tool reported, or null.
     *
     * `tool_execution_update` carries `partialResult.details`, and a tool with progress to
     * report has no other channel: `codemode` publishes a snapshot of every nested tool call it
     * has made so far — name, arguments, status, duration, cost — as `details.calls`
     * (`dist/extensions/codemode/execute.js:394-397`). Reading it is what lets a codemode card
     * show its calls *while the script runs* instead of only after it ends
     * (`ui/blocks/ToolCallBlock.kt`).
     *
     * **Separate from [details] on purpose**, and not merged into it:
     *
     *  - [details] means "what the settled result carried" — it is what `truncationOf` and
     *    `fullOutputPathOf` read, and every tool sends a *different* shape in its partials
     *    (`bash` sends truncation bookkeeping on every update, `core/tools/bash.js:186-191`;
     *    an MCP tool sends `{server, tool}`, `extensions/mcp/tools.js:261`). Writing partials
     *    into [details] would make a **running** `bash` row show a truncation notice and the
     *    app's "已截断" footer mid-command.
     *  - The 200 ms publication throttle ([TOOL_UPDATE_THROTTLE_MS]) drops whole updates, so a
     *    stale value here is expected. That is safe because the payload is a **snapshot**, not
     *    a delta: the next publication carries the whole current state, and
     *    `tool_execution_end` always carries the final [details].
     *
     * Readers should prefer [details] whenever it is set — the settled result is authoritative
     * and complete; this field is only the live view.
     */
    val liveDetails: JsonElement? = null,
    val endedAt: Long? = null,
    /**
     * pi 1.1.0 记录下来的**这次工具执行的真实耗时**（毫秒），没有就是 null。
     *
     * 两个入口都带它：实时那条是 `tool_execution_end.durationMs`（[ToolExecutionEnd]，源于
     * pi-agent-core 的 `agent-loop.ts` 用单调钟量出的 `executePreparedToolCall` 耗时）；
     * 重放那条是持久化的 `toolResult` 消息里的同名键 —— `createToolResultMessage` 把它和
     * `content`/`details` 一起写进会话文件，所以**重开会话后读数不变**，而不是像墙钟那样
     * 每次重算。
     *
     * 缺席只有两种情形：pi < 1.1.0 写的旧会话，或这个工具根本没跑（pi 只在真正执行过的
     * 结果上记这个数）。那时回落墙钟，见 [elapsedMs]。
     */
    val durationMs: Long? = null,
    val exitCode: Int? = null,
    val outputTruncated: Boolean = false,
    /**
     * Images the tool returned, kept as payload instead of the `[image]` marker
     * [output] carries (F16). The parser and both entry points keep them
     * (`Events.kt:454`, `Transcript.kt:1137` live, `:1547` replay) so the
     * transcript is not where the bytes are lost — pi draws every `image` block
     * (`components/tool-execution.js:266-292`).
     *
     * The consumer is `ui/blocks`' `ToolImages` (`ToolBlockChrome.kt`), painted by
     * every tool card — the generic one and each built-in tool's own block, so a
     * `read` of a screenshot keeps read's layout and shows the picture beside it,
     * as pi does (`tool-execution.js:234` calls the tool's own renderer and adds
     * the images after it). The `[image]` text in [output] stays in the payload:
     * the row no longer *shows* it, but [output] is what 「复制输出」 copies.
     */
    val images: List<PiImage> = emptyList(),
) : TranscriptItem {
    /**
     * The duration the card's footer shows.
     *
     * **pi 1.1.0 的口径，照搬**（`core/tools/renderers/bash.ts:99-110`）：记录下来的
     * [durationMs] 优先 —— 它由单调钟量出、随结果落进会话文件，所以重开会话后不变；
     * 没有记录值时回落**墙钟**（`endedAt - ts`），也就是这条链在 1.1.0 之前的算法。
     *
     * 两者的差别不是舍入：墙钟把工具**之外**的时间也算进去（排队、前后两次模型往返、
     * 被中止前的等待）。上游 1.1.0 修的就是这一点，理由写在它自己的注释里
     * （"A final result's recorded duration wins: it is monotonic and survives reloads"）。
     *
     * 这里**不新起定时器、不读时钟**：两个数都来自 pi（事件或会话文件），一行计算都没多。
     */
    val elapsedMs: Long? get() = durationMs ?: endedAt?.let { (it - ts).coerceAtLeast(0) }

    /** One-line argument summary for the collapsed card. Never throws. */
    val argsSummary: String get() = summarizeToolArgs(args)

    /** Unified diff carried by this call's `details`, if any. */
    val diffText: String? get() = detailsDiffText(details)
}

/**
 * The `tool-diff` block: a unified diff lifted out of a [ToolCall]'s `details`
 * (`details.diff`, per docs/pi-android-ui-spec.md §7.4) and parsed once here so
 * the UI never has to sniff strings.
 */
data class ToolDiff(
    override val key: String,
    override val ts: Long,
    val path: String = "",
    val diffText: String = "",
    val added: Int = 0,
    val removed: Int = 0,
    val truncated: Boolean = false,
    val hunks: List<DiffHunk> = emptyList(),
    val toolCallId: String? = null,
    val toolName: String = "",
) : TranscriptItem {
    /** Total body lines, used by the renderer's "折叠为统计行" rule. */
    val lineCount: Int get() = hunks.sumOf { it.lines.size }
}

/**
 * The `compaction` block. Replaces the old generic [Notice] so the UI can show
 * the summary, the tokens freed and the in-flight state.
 */
data class CompactionMarker(
    override val key: String,
    override val ts: Long,
    val summary: String = "",
    val tokensFreed: Long? = null,
    val firstKeptEntryId: String? = null,
    val status: Status = Status.Done,
    val errorMessage: String? = null,
    val reason: String? = null,
    /**
     * Usage of the summarization call(s) that produced this compaction (F18),
     * from `compaction_end.result.usage` live and the persisted entry's `usage`
     * on replay. pi prints what it cost
     * (`interactive-mode.ts:3812` — `Compaction: 1.2k tokens billed (~$0.03)`),
     * and the transcript should not be where that figure disappears.
     *
     * **This row is deliberately not produced here**: pi gates the cost notice on
     * the user setting `showCacheMissNotices`
     * (`interactive-mode.ts:3804`, default **false** at
     * `core/settings-manager.ts:120`), and the reducer is constructed with a clock
     * and nothing else — it cannot read a setting, so appending a row here would
     * show something pi hides by default. The gate belongs to the app, which
     * already owns that switch (`ui/settings/PiSettingsRegistry.kt:331`); the
     * reducer's job is only to carry the figure. See [BranchSummary.usage].
     */
    val usage: TokenUsage? = null,
) : TranscriptItem {
    enum class Status { Running, Done, Aborted, Failed }
}

/**
 * The `branch-summary` block: a summary written when navigating the tree.
 */
data class BranchSummary(
    override val key: String,
    override val ts: Long,
    val summary: String = "",
    val branchId: String? = null,
    /**
     * Usage of the summarization call that wrote this summary (F18). pi bills it
     * exactly like a compaction: `interactive-mode.ts:3791-3792` builds the same
     * `compaction_cost` item for `branch_summary`, `:3708-3711` dispatches it and
     * `:3812` labels it "Branch summary". Carried here so a replayed session holds
     * the figure; why no row is appended by the reducer is stated on
     * [CompactionMarker.usage].
     */
    val usage: TokenUsage? = null,
) : TranscriptItem

/**
 * The `hook-message` block: a message an extension injected into the context
 * (`custom_message` entries). Visually distinct from user and assistant text —
 * it has a custom label and its own surface colour.
 */
data class HookMessage(
    override val key: String,
    override val ts: Long,
    val customType: String = "",
    val markdown: String = "",
    /** 消息的 `details`（任意 JSON）；扩展的消息渲染器按它画，没有就只能画 [markdown]。 */
    val details: JsonElement? = null,
) : TranscriptItem

/**
 * 扩展自己的 `custom` 会话条目（`pi.appendEntry(customType, data)`）。pi 只通过扩展用
 * `registerEntryRenderer(customType, …)` 注册的渲染器画它，没有渲染器就什么也不画；
 * 转录里照实保留，是否可见由宿主答「有没有渲染器」决定（见 `render.entry`）。
 */
data class ExtensionEntry(
    override val key: String,
    override val ts: Long,
    val customType: String,
    val data: JsonElement? = null,
) : TranscriptItem

/** The `model-change` block: a single muted line in the stream. */
data class ModelChange(
    override val key: String,
    override val ts: Long,
    val provider: String? = null,
    val modelId: String = "",
) : TranscriptItem

/** The `skill-invocation` block: a skill was expanded, with its body. */
data class SkillInvocation(
    override val key: String,
    override val ts: Long,
    val skillName: String = "",
    val body: String = "",
) : TranscriptItem

/** The `error-text` block: one human sentence plus optional raw detail. */
data class ErrorText(
    override val key: String,
    override val ts: Long,
    val message: String = "",
    val detail: String? = null,
    val kind: Kind = Kind.Error,
) : TranscriptItem {
    enum class Kind { Error, Aborted, Truncated }
}

/** The `date-separator` block: a day boundary in the stream. */
data class DateSeparator(
    override val key: String,
    override val ts: Long,
    val label: String = "",
) : TranscriptItem

/** A compaction marker, a retry notice, a model switch — anything single-line. */
data class Notice(
    override val key: String,
    override val ts: Long,
    val text: String,
    val tone: Tone = Tone.Info,
) : TranscriptItem {
    enum class Tone { Info, Warning, Error }
}

// ---------------------------------------------------------------- unified diff

/** Classification of one unified-diff line, so the renderer never sniffs text. */
enum class DiffLineKind { Added, Removed, Context, Header }

/**
 * One line of a diff. [text] has the `+`/`-`/space marker stripped; the renderer
 * rebuilds the 16dp symbol column from [kind] (colour-blind safety: the symbol
 * is always present, never only the colour). Line numbers are 1-based and null
 * on the side where the line does not exist.
 */
data class DiffLine(
    val kind: DiffLineKind,
    val text: String,
    val oldLine: Int? = null,
    val newLine: Int? = null,
)

/**
 * One `@@` hunk. A hunk with a blank [header] carries the file-level header
 * lines (`diff --git`, `index`, `---`, `+++`, `new file mode`, …) that preceded
 * the next hunk — that is how [DiffLineKind.Header] stays representable without
 * a second list.
 */
data class DiffHunk(
    val header: String,
    val oldStart: Int,
    val oldCount: Int,
    val newStart: Int,
    val newCount: Int,
    val lines: List<DiffLine>,
) {
    /** True when this pseudo-hunk holds only file-level header lines. */
    val isFileHeader: Boolean get() = header.isEmpty()

    val added: Int get() = lines.count { it.kind == DiffLineKind.Added }
    val removed: Int get() = lines.count { it.kind == DiffLineKind.Removed }
}

data class DiffStats(val added: Int, val removed: Int)

private val HUNK_HEADER = Regex("""^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@""")

/**
 * Parse a unified diff into hunks. Never throws; text that is not a diff comes
 * back as a single header hunk so the UI still has something honest to show.
 */
fun parseUnifiedDiff(text: String): List<DiffHunk> {
    if (text.isEmpty()) return emptyList()
    // A diff ends with a newline; that newline must not become a phantom blank
    // context line inside the last hunk.
    val body = if (text.endsWith("\n")) text.dropLast(1) else text
    val hunks = mutableListOf<DiffHunk>()
    var headerLines = mutableListOf<DiffLine>()
    var current: DiffHunkBuilder? = null

    fun flushHeader() {
        if (headerLines.isNotEmpty()) {
            hunks += DiffHunk("", 0, 0, 0, 0, headerLines)
            headerLines = mutableListOf()
        }
    }

    fun flushHunk() {
        current?.let { hunks += it.build() }
        current = null
    }

    for (raw in body.split('\n')) {
        val line = raw.removeSuffix("\r")

        if (line.startsWith("@@")) {
            val match = HUNK_HEADER.find(line)
            if (match != null) {
                flushHunk()
                flushHeader()
                current = DiffHunkBuilder(
                    header = line,
                    oldStart = match.groupValues[1].toIntOrNull() ?: 0,
                    oldCount = match.groupValues[2].toIntOrNull() ?: 1,
                    newStart = match.groupValues[3].toIntOrNull() ?: 0,
                    newCount = match.groupValues[4].toIntOrNull() ?: 1,
                )
                continue
            }
        }

        // A new file section: the previous hunk is over even if its counts were
        // short (multi-file diffs).
        if (line.startsWith("diff --git ") || line.startsWith("diff --")) {
            flushHunk()
            headerLines += DiffLine(DiffLineKind.Header, line)
            continue
        }

        val open = current
        if (open != null) open.add(line) else headerLines += DiffLine(DiffLineKind.Header, line)
    }

    flushHunk()
    flushHeader()
    return hunks
}

private class DiffHunkBuilder(
    private val header: String,
    private val oldStart: Int,
    private val oldCount: Int,
    private val newStart: Int,
    private val newCount: Int,
) {
    private val lines = mutableListOf<DiffLine>()
    private var oldNo = oldStart
    private var newNo = newStart

    fun add(raw: String) {
        val line = raw.removeSuffix("\r")
        when {
            line.startsWith("+") -> {
                lines += DiffLine(DiffLineKind.Added, line.drop(1), null, newNo)
                newNo++
            }

            line.startsWith("-") -> {
                lines += DiffLine(DiffLineKind.Removed, line.drop(1), oldNo, null)
                oldNo++
            }

            // "\ No newline at end of file" belongs to the hunk but advances no
            // line counter on either side.
            line.startsWith("\\") -> lines += DiffLine(DiffLineKind.Context, line)

            line.startsWith(" ") -> {
                lines += DiffLine(DiffLineKind.Context, line.drop(1), oldNo, newNo)
                oldNo++
                newNo++
            }

            line.isEmpty() -> {
                lines += DiffLine(DiffLineKind.Context, "", oldNo, newNo)
                oldNo++
                newNo++
            }

            else -> lines += DiffLine(DiffLineKind.Header, line)
        }
    }

    fun build(): DiffHunk = DiffHunk(header, oldStart, oldCount, newStart, newCount, lines)
}

/**
 * pi's **own** diff body, parsed into the same hunks every other diff goes through.
 *
 * ## Why a second parser exists
 *
 * pi's `edit` tool returns two different strings in its `details`
 * (`packages/coding-agent/src/core/tools/edit.ts:210`: `{ diff, patch,
 * firstChangedLine }`), and they are not two spellings of one thing:
 *
 *  - `patch` is a real unified diff (it is what `patch`/`git apply` would take);
 *  - `diff` is `generateDiffString`'s output (`core/tools/edit-diff.ts:376-480`),
 *    the **human** rendering pi's own TUI prints. Every line is
 *    `<marker><line number><space><text>` — `+123 text`, `-123 text`, ` 123 text` —
 *    and a long run of unchanged lines is elided with a ` ...` line. There is no
 *    `@@` anywhere in it.
 *
 * `detailsDiffText` prefers `diff` (it is the string pi shows, so it is the one to
 * be faithful to), which means the unified parser sees a body with no `@@`, finds
 * no hunk, and reports a diff with zero added and zero removed lines — the header
 * reads `+0 −0` beside a body full of `+`/`-` lines. This function is the other half:
 * it reads that format and produces hunks with real line kinds, so the counts, the
 * body colours and the intra-line pairing all come out of the same parse.
 *
 * ## The grammar, and what it deliberately does not do
 *
 * A line is classified by its **first character** — `+`, `-` or anything else
 * (`Context`) — and the digits that follow it are that line's number on the side it
 * exists on (`+` → new, `-` → old, context → both). That is the rule
 * `modes/interactive/components/diff.ts` prints by
 * (`^([+-\s])(\s*\d*)\s(.*)$`); it is implemented as a marker split rather than
 * as that regex so a line whose text is empty (`+42` with nothing after it, which a
 * blank line in the patch produces) still classifies by its marker instead of
 * falling through to `Context`.
 *
 * Two honest limits:
 *
 *  - an elision line (` ...`) is a **Context** line with no number; pi does not say
 *    how many lines it hid, and this parser does not invent a count for it;
 *  - the number column is left blank when the format omits it, rather than
 *    reconstructed from a running counter — a diff whose marker column disagrees
 *    with its numbers must not be silently "corrected".
 *
 * @return one headerless hunk, or null when the text carries no `+`/`-` line at all
 *   (i.e. it is not a diff, and the caller keeps its "print it as text" fallback).
 */
fun parsePiDiff(text: String): List<DiffHunk>? {
    if (text.isEmpty()) return null
    // A diff ends with a newline; that newline must not become a phantom blank
    // context line, exactly as in [parseUnifiedDiff].
    val body = if (text.endsWith("\n")) text.dropLast(1) else text
    val lines = mutableListOf<DiffLine>()
    var changed = 0
    for (raw in body.split('\n')) {
        val line = raw.removeSuffix("\r")
        val marker = line.firstOrNull() ?: ' '
        val kind = when (marker) {
            '+' -> DiffLineKind.Added
            '-' -> DiffLineKind.Removed
            else -> DiffLineKind.Context
        }
        if (kind != DiffLineKind.Context) changed++
        // The number column, then **exactly one** separator space, then the text.
        //
        // pi pads the number to the widest line number in the file (`padStart`), so
        // the digits may be preceded by spaces: `+  9 text` is line 9. Swallowing
        // "digits and spaces" rather than "the digits" would also eat the text's own
        // indentation — `+42     return x` is line 42 with the text `    return x`,
        // not `return x` — and indentation is most of what a code diff says.
        val rest = line.drop(1)
        val digitsStart = rest.indexOfFirst { it.isDigit() }
        val number: Int?
        val content: String
        if (digitsStart < 0) {
            // No number at all: pi's elision line (` ...`) and any marker-only line.
            // pi's own regex reads these as an empty number column plus the text.
            number = null
            content = rest.trimStart(' ')
        } else {
            var end = digitsStart
            while (end < rest.length && rest[end].isDigit()) end++
            number = rest.substring(digitsStart, end).toIntOrNull()
            content = rest.substring(end).removePrefix(" ")
        }
        lines += when (kind) {
            DiffLineKind.Added -> DiffLine(kind, content, null, number)
            DiffLineKind.Removed -> DiffLine(kind, content, number, null)
            else -> DiffLine(kind, content, number, number)
        }
    }
    if (changed == 0) return null
    // The blank header is not a file-level header hunk: `DiffHunk.isFileHeader` is
    // true for it, which is why the renderer decides that case by line kind rather
    // than by that flag alone. pi's readable format simply has no `@@` to carry.
    return listOf(DiffHunk(header = "", oldStart = 0, oldCount = 0, newStart = 0, newCount = 0, lines = lines))
}

/**
 * Parse whichever of pi's two diff shapes this text is.
 *
 * The choice is made by **content**, not by which `details` key it came from: an
 * extension may hand back a unified diff under `diff`, and pi hands its own format
 * back under the same key. A body containing an `@@` line is a unified diff —
 * pi's readable format cannot produce one, because every line of it starts with
 * `+`, `-` or a space — and anything else goes through [parsePiDiff] first, falling
 * back to the unified parser (whose "one header hunk" answer is what keeps a
 * body the UI cannot read visible rather than blank).
 */
fun parseDiff(text: String): List<DiffHunk> {
    val unified = text.lineSequence().any { it.startsWith("@@") }
    if (unified) return parseUnifiedDiff(text)
    return parsePiDiff(text) ?: parseUnifiedDiff(text)
}

/** Count added / removed lines across every hunk. */
fun diffStats(hunks: List<DiffHunk>): DiffStats {
    var added = 0
    var removed = 0
    for (hunk in hunks) {
        for (line in hunk.lines) {
            when (line.kind) {
                DiffLineKind.Added -> added++
                DiffLineKind.Removed -> removed++
                else -> Unit
            }
        }
    }
    return DiffStats(added, removed)
}

/**
 * Best-effort file path of a unified diff: the first `--- a/path` or
 * `+++ b/path` line wins. Git's `a/` and `b/` prefixes and any tab-separated
 * timestamp are stripped; `/dev/null` (new / deleted file) is not a path.
 */
fun diffPath(text: String): String? {
    for (raw in text.split('\n')) {
        val line = raw.removeSuffix("\r").trimEnd()
        val rawPath = when {
            line.startsWith("+++ ") -> line.removePrefix("+++ ")
            line.startsWith("--- ") -> line.removePrefix("--- ")
            else -> continue
        }
        val path = rawPath.substringBefore('\t').trim().trim('"')
        if (path.isNotEmpty() && path != "/dev/null") {
            return if (path.startsWith("b/") || path.startsWith("a/")) path.drop(2) else path
        }
    }
    return null
}

/** Build a [ToolDiff] row from raw diff text: parse once, expose everything. */
fun buildToolDiff(
    key: String,
    ts: Long,
    text: String,
    path: String? = null,
    toolCallId: String? = null,
    toolName: String = "",
    added: Int? = null,
    removed: Int? = null,
    truncated: Boolean = false,
): ToolDiff {
    val hunks = parseDiff(text)
    val stats = diffStats(hunks)
    return ToolDiff(
        key = key,
        ts = ts,
        path = path?.takeIf { it.isNotBlank() } ?: diffPath(text).orEmpty(),
        diffText = text,
        added = added ?: stats.added,
        removed = removed ?: stats.removed,
        truncated = truncated,
        hunks = hunks,
        toolCallId = toolCallId,
        toolName = toolName,
    )
}

// --------------------------------------------------------------- tool helpers

private val ARG_SUMMARY_KEYS = listOf(
    "command", "cmd", "path", "filePath", "file_path", "pattern", "query", "url", "name",
)

/** One collapsed-card argument summary. Never throws, may be empty. */
fun summarizeToolArgs(args: JsonObject?): String {
    if (args == null || args.isEmpty()) return ""
    for (key in ARG_SUMMARY_KEYS) {
        val value = args.str(key)
        if (!value.isNullOrBlank()) return value.replace('\n', ' ').trim()
    }
    val first = args.entries.firstOrNull { (it.value as? JsonPrimitive)?.isString == true }
    if (first != null) return (first.value as JsonPrimitive).content.replace('\n', ' ').trim()
    return ""
}

/** The diff text inside a tool's `details`, under any of pi's spellings. */
fun detailsDiffText(details: JsonElement?): String? = when (details) {
    is JsonObject -> {
        val text = details.str("diff") ?: details.str("patch") ?: details.str("unifiedDiff")
        text?.takeIf { it.isNotBlank() }
    }
    // Some extensions hand back a bare string result that happens to be a diff.
    is JsonPrimitive -> details.content.takeIf { details.isString && it.contains("@@") }
    else -> null
}

private fun detailsString(details: JsonElement?, vararg keys: String): String? {
    val obj = details as? JsonObject ?: return null
    for (key in keys) obj.str(key)?.takeIf { it.isNotBlank() }?.let { return it }
    return null
}

private fun detailsExitCode(details: JsonElement?): Int? {
    val obj = details as? JsonObject ?: return null
    return obj.int("exitCode") ?: obj.int("exit_code") ?: obj.int("code")
}

/**
 * [total] plus one more message's usage, field by field.
 *
 * A field that neither side reported stays `null` rather than becoming `0` — see
 * [TranscriptReducer.turnUsage] for why that distinction is load-bearing. `cost` is
 * summed too: pi computes each message's cost from its own price table, so the turn's
 * cost is the sum of the messages' costs and not a re-derivation.
 */
private fun addUsage(total: TokenUsage?, next: TokenUsage): TokenUsage = TokenUsage(
    input = sumReported(total?.input, next.input),
    output = sumReported(total?.output, next.output),
    cacheRead = sumReported(total?.cacheRead, next.cacheRead),
    cacheWrite = sumReported(total?.cacheWrite, next.cacheWrite),
    reasoning = sumReported(total?.reasoning, next.reasoning),
    imageOutput = sumReported(total?.imageOutput, next.imageOutput),
    totalTokens = sumReported(total?.totalTokens, next.totalTokens),
    cost = sumReported(total?.cost, next.cost),
)

private fun sumReported(total: Long?, next: Long?): Long? = when {
    total == null -> next
    next == null -> total
    else -> total + next
}

private fun sumReported(total: Double?, next: Double?): Double? = when {
    total == null -> next
    next == null -> total
    else -> total + next
}

/**
 * Whether pi truncated this tool's output, from the tool-result `details`.
 *
 * pi's tools report truncation as `details.truncation`, a `TruncationResult`
 * whose `truncated` boolean is the signal (`core/tools/truncate.ts:18-30`):
 * bash sets it only when it actually truncated
 * (`core/tools/bash.ts:268` — `truncation: snapshot.truncation.truncated ? … :
 * undefined`) and `read` sets `details = { truncation }` on both its truncation
 * branches (`core/tools/read.ts:156`, `:165`). A flat `details.truncated` is
 * accepted too, but no pi tool writes that today — it costs one lookup and keeps
 * a differently-shaped result from reading as "not truncated". JSON `null` —
 * which `docs/rpc.md`'s example shows — means "not truncated".
 */
private fun detailsTruncated(details: JsonElement?): Boolean {
    val obj = details as? JsonObject ?: return false
    obj.bool("truncated")?.let { return it }
    return when (val truncation = obj["truncation"]) {
        null, is kotlinx.serialization.json.JsonNull -> false
        // A boolean or a marker string: presence means it was truncated.
        is kotlinx.serialization.json.JsonPrimitive -> truncation.content.toBooleanStrictOrNull() ?: true
        is JsonObject -> truncation.bool("truncated") ?: true
        else -> false
    }
}

// ------------------------------------------------------------------- day labels

/** Epoch day of [ts] in the device's zone, used only for day-boundary detection. */
private fun epochDay(ts: Long): Long =
    Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()).toLocalDate().toEpochDay()

/**
 * A date-separator label in pi's own vocabulary: 今天 / 昨天 / a real date.
 * [now] is the reducer's clock, so tests stay deterministic.
 */
fun dayLabel(ts: Long, now: Long): String {
    val zone = ZoneId.systemDefault()
    val day = Instant.ofEpochMilli(ts).atZone(zone).toLocalDate()
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    return when {
        day == today -> ProtocolLocale.tr("今天", "Today")
        day == today.minusDays(1) -> ProtocolLocale.tr("昨天", "Yesterday")
        day.year == today.year -> ProtocolLocale.tr(
            "${day.monthValue} 月 ${day.dayOfMonth} 日",
            "${day.month.name.lowercase().replaceFirstChar { it.uppercase() }.take(3)} ${day.dayOfMonth}",
        )
        else -> ProtocolLocale.tr(
            "${day.year} 年 ${day.monthValue} 月 ${day.dayOfMonth} 日",
            "${day.month.name.lowercase().replaceFirstChar { it.uppercase() }.take(3)} ${day.dayOfMonth}, ${day.year}",
        )
    }
}

/** pi writes ISO-8601 timestamps; accept epoch numbers too. Never throws. */
internal fun parseTimestamp(raw: String): Long? {
    val text = raw.trim()
    text.toLongOrNull()?.let { return it }
    return try {
        OffsetDateTime.parse(text).toInstant().toEpochMilli()
    } catch (_: Throwable) {
        try {
            Instant.parse(text).toEpochMilli()
        } catch (_: Throwable) {
            null
        }
    }
}

internal fun JsonObject.timestamp(fallback: Long): Long {
    val primitive = this["timestamp"] as? JsonPrimitive ?: return fallback
    if (!primitive.isString) return primitive.content.toLongOrNull() ?: fallback
    return parseTimestamp(primitive.content) ?: fallback
}

// --------------------------------------------------------------------- changes

/**
 * The `stopReason`s that mean a turn did **not** finish normally, and that pi's
 * own TUI reports: `length` = truncated by the output-token limit,
 * `aborted` = stopped by the user, `error` = the provider failed.
 *
 * Values are checked against pi's own union, not against a document:
 * `packages/ai/src/types.ts:406` declares
 * `StopReason = "pending" | "stop" | "length" | "toolUse" | "error" | "aborted"
 * | "deferred"`. The four left out are `stop` and `toolUse` (a result still
 * follows), `pending` (a message still streaming) and `deferred` (pi keeps the
 * turn alive for a deferred handle, so nothing has failed).
 *
 * The row each one prints is
 * `packages/tui/src/components/assistant-message.ts:180-199` (`length` always,
 * `aborted`/`error` only when the message carries no tool call), and the cards
 * each one closes are `interactive-mode.ts:3295`/`:3735` (`aborted`/`error`
 * only, never `length`). Both conditions live in the reducer's `failTurn` and in
 * nothing else.
 *
 * File-level on purpose: a `private companion` member is reachable from the
 * class's own members, but a file-level `private val` is reachable from every
 * scope in this file, so a future lambda or nested declaration cannot lose it.
 */
private val TURN_FAILURE_REASONS = setOf("length", "aborted", "error")

/**
 * F8's publication window for `tool_execution_update`, in milliseconds.
 *
 * The number is the app's own UI spec — `docs/pi-android-ui-spec.md:369` §4.3,
 * the `tool_execution_update` row: "**节流 200ms** 追加输出（避免抖动）".
 *
 * pi coalesces for the same reason, one layer lower: every chunk really is
 * emitted on the wire — `packages/agent/src/agent-loop.ts:677-717` emits one
 * `tool_execution_update` per `partialResult` (`:688-704` is the callback), and
 * tools are executed strictly one call at a time (`:497-545`, one `await` per
 * call), so a chatty tool floods stdout exactly like it floods the app's log —
 * but the TUI never repaints per chunk: `TuiBase.requestRender` queues a single
 * frame and `scheduleRender` waits out `MIN_RENDER_INTERVAL_MS = 16`
 * (`packages/tui/src/tui.ts:477`, `:952-1005`, `:986-1005`). The app's 200 ms is
 * that same coalescing at a phone-appropriate interval.
 *
 * Only the *publication* is coalesced; the accumulated text is never lost — the row holds
 * it as of the last publication and the reducer's accumulator holds the rest
 * ([TranscriptReducer.pendingToolOutput]), which is what keeps the throttle from becoming
 * data loss.
 *
 * **Public rather than file-`private` on purpose.** The App's `bash` panel throttles the
 * same way for the same reason, and it used to carry its own copy of this number —
 * `PiSessionViewModel`'s `BASH_UPDATE_THROTTLE_MS`, documented there as "the same number
 * and the same rule as the transcript's tool-output throttle". A copy cannot be kept in
 * step by a comment, so that constant is gone and the panel imports **this** one
 * (`PiSessionViewModel`'s `import app.pi.protocol.TOOL_UPDATE_THROTTLE_MS`). `:protocol` is a
 * separate Gradle module, which is why this has to be public rather than `internal`.
 */
const val TOOL_UPDATE_THROTTLE_MS = 200L

/**
 * Minimum wall-clock gap between two published publications of the same streaming
 * assistant text or thinking block (~30 fps).
 *
 * Models emit hundreds of tiny token deltas per second. Without coalescing, every
 * token copies the full accumulated string, snapshots the transcript row list, wakes
 * Compose, and re-runs Markdown/syntax parsing at 100+ Hz. Accumulating into a
 * [StringBuilder] and materialising at most once per 33 ms preserves 0 ms first-token
 * latency (the first delta appends immediately) while cutting allocations and frame
 * thread work by 3-5x on fast models.
 *
 * Defaults to `0L` on [TranscriptReducer] so pure unit tests with fixed clocks see
 * synchronous per-delta updates; `PiEngineSession` opts in to this constant in
 * production and schedules a coalesced trailing flush timer so bursts that pause
 * mid-window still land within 33 ms.
 */
const val MESSAGE_DELTA_THROTTLE_MS = 33L

/**
 * How many characters of a tool call's accumulated output a chunk has to begin with to be
 * read as a cumulative snapshot rather than a delta.
 *
 * The merge decision in [TranscriptReducer.onToolUpdate] compares this prefix (the same
 * 64-character probe the rule has always used) on the `chunk.length >= accumulated.length`
 * branch, which is the branch where a snapshot is plausible at all: a shorter chunk cannot
 * be a snapshot of a longer text.
 */
private const val PREFIX_COMPARE_CHARS = 64

/**
 * What the last event did to the stream, so the UI can update one row instead
 * of recomposing the list. [Updated] is the hot path during streaming.
 *
 * One event reports one index. When an event both rewrites a row and appends one
 * (a tool end that also yields a [ToolDiff]) the append is reported, because the
 * appended index is the one the caller has to insert.
 *
 * [None] does **not** imply "no row changed": a `tool_execution_update` inside
 * F8's 200 ms window merges its chunk into the stored row and answers [None]
 * on purpose, so the row list is ahead of the publication until the next update
 * or the turn boundary (where [TranscriptReducer.finishStreaming] flushes it).
 * A consumer that renders from a snapshot must therefore not treat [None] as
 * "the previous snapshot is still current" without comparing the rows — see
 * `PiEngineSession.publish`, which is the one place that decides.
 */
sealed interface TranscriptChange {
    data object None : TranscriptChange
    data class Appended(val index: Int) : TranscriptChange
    data class Updated(val index: Int) : TranscriptChange
    data class RemovedFrom(val index: Int) : TranscriptChange
}

// -------------------------------------------------------------------- reducer

/**
 * Folds pi's event stream into an ordered list of [TranscriptItem]s.
 *
 * This is a pure state machine over events — no Android, no coroutines, no
 * clock of its own ([now] is injected) — which is why it lives in the `:protocol`
 * module and is covered by unit tests without a device.
 *
 * pi remains the single source of truth for a session; this projection exists
 * only to drive the screen. Re-attaching after a reconnect replays from
 * `get_entries { since }` via [seedFromHistory] rather than re-deriving state,
 * and live events fill in what the wire carries: `entry_appended` includes the
 * whole entry object (projected through [onEntry]), and the streaming events
 * that have no entry counterpart (`compaction_end.result`, the summarization
 * retries) are folded directly.
 */
class TranscriptReducer(
    private val messageDeltaThrottleMs: Long = 0L,
    private val now: () -> Long = { System.currentTimeMillis() },
) {

    private val items = mutableListOf<TranscriptItem>()
    private val toolIndexByCallId = mutableMapOf<String, Int>()
    private val diffIndexByCallId = mutableMapOf<String, Int>()
    private var runningCompactionIndex: Int? = null

    /**
     * User rows the app drew optimistically ([onUserPrompt]) that pi has not yet
     * confirmed with its own `message_end`.
     *
     * FIFO, matched by text first ([onUserMessageEnd]). It exists only so the
     * optimistic row and pi's authoritative event do not both become bubbles;
     * it is not a source of truth for anything the user sees.
     */
    private val pendingUserEchoes = ArrayDeque<PendingUserEcho>()

    /**
     * Wall-clock of the last **published** update, per tool call id (F8).
     *
     * Per call rather than one shared stamp: pi executes the calls of a single
     * message strictly one after another (`agent-loop.ts:497-545`), and a shared
     * stamp would swallow the first chunk of the next call. Cleared for a call id
     * when that call finalises ([finalizeTool]) and wholesale on [reset].
     */
    private val lastToolPublishAt = mutableMapOf<String, Long>()

    /**
     * The tool row whose newest chunk is in the transcript but was deliberately
     * not published yet (F8).
     *
     * It exists so the throttle cannot lose the tail of a burst: [finishStreaming]
     * — which every turn-ending event funnels through (`message_end`, `agent_end`,
     * `agent_settled`) — reports this row when nothing else was touched, so the
     * last chunk reaches the screen even if no further update arrives. A tool end
     * reports its own row unconditionally, so the normal path never needs it.
     */
    private var suppressedToolUpdate: Int? = null
    /** Key of the latest ephemeral `Info` status row from `ctx.ui.notify`, for Pi's consecutive-tail replace rule. */
    private var lastExtensionStatusKey: String? = null

    /**
     * The **unpublished** tail of a running tool call's output, per call id.
     *
     * ## Why the row is not the whole truth while a tool streams
     *
     * [onToolUpdate] merges every chunk, and the 200 ms throttle above publishes at most
     * one of five of them. Building the merged `String` per chunk copied the whole
     * accumulated output per chunk — O(n) per chunk, quadratic over a stream — for text
     * the UI was not going to be shown anyway. Measured on a desktop JVM: accumulating
     * 1 MiB from 200-byte chunks costs ~530 ms that way and ~12 ms when only the
     * published chunks materialise (1 in 50), i.e. **44×**. The assistant-text path is
     * deliberately *not* built this way: it publishes every delta, so the row must be
     * materialised per delta either way and the two shapes measure within 20% of each
     * other (94 KiB in 4-char deltas: 196 ms with `+`, 160 ms with a builder + `toString`).
     *
     * The invariant is therefore: **the row holds the output as of the last publication;
     * this map holds everything since.** Every path that reads a running card's output
     * flushes first, and there are exactly three — [finalizeTool], [finishStreaming]
     * (the turn boundary, which is the throttle's own tail flush) and [failTurn] (which
     * rewrites pending cards). A publication materialises its own row before returning
     * [TranscriptChange.Updated], so a consumer never receives a stale row.
     *
     * A card the engine stops talking about (a process that dies mid-turn) never flushes:
     * its unpublished tail is dropped, which is the same text the throttle had already
     * decided not to show, and the transcript's interrupted-turn projection rewrites that
     * row anyway.
     */
    private val pendingToolOutput = mutableMapOf<String, StringBuilder>()

    /** Write every accumulator into its row, then forget it. See [pendingToolOutput]. */
    private fun flushToolOutputs() {
        if (pendingToolOutput.isEmpty()) return
        for ((callId, acc) in pendingToolOutput) {
            val index = toolIndexByCallId[callId] ?: continue
            val row = items.getOrNull(index) as? ToolCall ?: continue
            val text = acc.toString()
            if (row.output != text) items[index] = row.copy(output = text)
        }
        pendingToolOutput.clear()
    }

    /**
     * Per-contentIndex builders for live streaming assistant text and thinking blocks.
     *
     * Kept alive across publishes within one assistant message so appending a delta
     * is O(1) amortised rather than copying the whole accumulated string per token.
     * When [messageDeltaThrottleMs] > 0, deltas arriving within the throttle window
     * append to the builder without allocating a new String or copying the row, and
     * record the row index in [suppressedMessageIndices] until the next window edge,
     * trailing flush ([flushPendingMessageDeltas]), block end, or turn boundary.
     */
    private val pendingTextBuilders = mutableMapOf<Int, StringBuilder>()
    private val pendingThinkingBuilders = mutableMapOf<Int, StringBuilder>()
    private val lastTextPublishAt = mutableMapOf<Int, Long>()
    private val lastThinkingPublishAt = mutableMapOf<Int, Long>()
    private val suppressedMessageIndices = linkedSetOf<Int>()

    /** Whether any streaming assistant text/thinking row has unpublished deltas waiting in its builder. */
    fun hasPendingMessageDeltas(): Boolean = suppressedMessageIndices.isNotEmpty()

    /**
     * Materialise any coalesced assistant text / thinking deltas into [items].
     *
     * Called by `PiEngineSession`'s trailing flush timer so a streaming burst that
     * pauses mid-window reaches the UI within [MESSAGE_DELTA_THROTTLE_MS].
     */
    fun flushPendingMessageDeltas(): TranscriptChange {
        val touched = flushMessageDeltas(clearBuilders = false)
        return if (touched >= 0) TranscriptChange.Updated(touched) else TranscriptChange.None
    }

    private fun flushMessageDeltas(clearBuilders: Boolean): Int {
        var touched = -1
        if (suppressedMessageIndices.isNotEmpty()) {
            val ts = now()
            for ((contentIndex, acc) in pendingTextBuilders) {
                val index = textIndexByContentIndex[contentIndex] ?: continue
                if (index !in suppressedMessageIndices) continue
                val row = items.getOrNull(index) as? AssistantText ?: continue
                val text = acc.toString()
                if (row.text != text) {
                    items[index] = row.copy(text = text)
                    touched = index
                }
                if (messageDeltaThrottleMs > 0L) lastTextPublishAt[contentIndex] = ts
            }
            for ((contentIndex, acc) in pendingThinkingBuilders) {
                val index = thinkingIndexByContentIndex[contentIndex] ?: continue
                if (index !in suppressedMessageIndices) continue
                val row = items.getOrNull(index) as? ThinkingBlock ?: continue
                val text = acc.toString()
                if (row.text != text) {
                    items[index] = row.copy(text = text)
                    touched = index
                }
                if (messageDeltaThrottleMs > 0L) lastThinkingPublishAt[contentIndex] = ts
            }
            suppressedMessageIndices.clear()
        }
        if (clearBuilders) {
            pendingTextBuilders.clear()
            pendingThinkingBuilders.clear()
            lastTextPublishAt.clear()
            lastThinkingPublishAt.clear()
        }
        return touched
    }

    /**
     * The [Notice] row a `summarization_retry_scheduled` opened, so the matching
     * `summarization_retry_attempt_start` / `summarization_retry_finished` can
     * update that same row instead of stacking a new one per attempt.
     */
    private var summarizationNoticeIndex: Int? = null

    /**
     * The most recent usage pi reported, from `message_update.usage` (cumulative
     * during a turn) or `message_end.message.usage` (the final figure) — F10.
     *
     * Kept on the reducer because all three usage payloads were parsed and then
     * dropped: the transcript is the only object the UI already observes, so this
     * is where the status row (spec §4.1's `↑24.1k ↓3.2k · ◐ 52%`) can read it
     * without polling `get_session_stats` after the fact.
     */
    var lastUsage: TokenUsage? = null
        private set

    /**
     * **This turn's** usage: every assistant reply since the turn started, summed.
     *
     * ## The definition, which is not "the last message"
     *
     * A turn is not one model reply. pi calls the model again after every tool
     * result, so a turn that reads three files and edits one contains five or six
     * assistant messages — and each of them reports its own usage. Reporting only the
     * newest one undercounts a turn by an order of magnitude, which is why this is a
     * sum and not a copy of [lastUsage].
     *
     * A turn starts at `agent_start` and ends at `agent_end` / `agent_settled`. The
     * accumulator is zeroed on `agent_start` and **not** on `message_end`
     * ([finishStreaming] explains why those two are different events), so it survives
     * the whole turn and stays readable after it, which is what a detail sheet needs.
     *
     * ## Each message contributes its **final** usage, exactly once
     *
     * `message_update.usage` is cumulative *within* one message — the app's own
     * reader says so where it stores it — so adding those would count one reply
     * several times. Only `message_end.usage`, the settled figure for that message,
     * is added. This is the one way to get this wrong, and it is one order of
     * magnitude wrong, not a rounding error.
     *
     * ## What is deliberately not in here
     *
     * The **summarization** calls — compaction and branch summaries — are not part of
     * a turn's work: they are what pi spends to make room, and pi bills them
     * separately (`CompactionMarker.usage`, the `tokens billed` line). They are in the
     * session totals and not here, on purpose.
     *
     * ## Null, and missing fields
     *
     * A turn in which no assistant message reported usage leaves this `null` — "no
     * figures", not "zero", because the reader must be able to hide the group rather
     * than print `0`. Within a sum, a field that **no** contributing message reported
     * stays `null` for the same reason (a provider that does not report cache writes
     * must not be shown as having written zero of them); a field some message
     * reported is the sum of the reported values.
     */
    var turnUsage: TokenUsage? = null
        private set

    /**
     * Row index of the streaming block for each `contentIndex` within the
     * current assistant message.
     *
     * pi addresses content blocks positionally. Verified against pi's own
     * `anthropic-messages` adapter (fed a provider stream of
     * text(0) → tool_use(1) → text(2)): it emits `text_start` at 0, then
     * `toolcall_start` at 1, then **a second `text_start` at 2**. Looking up
     * "the last streaming text row" would append block 2 into block 0's row,
     * which sits before the tool card, so the transcript would read
     * "First part. Second part." followed by the tool — not pi's order.
     */
    private val textIndexByContentIndex = mutableMapOf<Int, Int>()
    private val thinkingIndexByContentIndex = mutableMapOf<Int, Int>()
    /** Timestamp captured on `thinking_start` so pre-delta silent reasoning is included in elapsed time. */
    private val thinkingStartedAtByContentIndex = mutableMapOf<Int, Long>()
    /**
     * Thinking blocks closed implicitly when answer text or a tool call began before a late `thinking_end`
     * (notably official `@earendil-works/pi-ai` `openai-completions.js`, which flushes `finishBlock` at EOF).
     */
    private val settledThinkingIndexByContentIndex = mutableMapOf<Int, Int>()
    private var currentDay: Long? = null
    private var seq = 0

    /** Live, read-only view of the stream. */
    val transcript: List<TranscriptItem> get() = items

    /** True while assistant text or thinking is still growing. */
    var streaming: Boolean = false
        private set

    /** pi's thinking level, stamped onto each new [ThinkingBlock]. */
    var thinkingLevel: String? = null
        private set

    private fun nextKey(prefix: String) = "$prefix-${now()}-${seq++}"

    private fun keyFor(entryId: String?, prefix: String) = entryId ?: nextKey(prefix)

    /**
     * The [ErrorText.key] for a failed turn found in history.
     *
     * Derived from pi's entry id so a re-seed of the same entries produces the
     * same key (history keys are pi's ids, see [seedFromHistory]); the prefix
     * cannot collide with [onHistoryMessage]'s `id`, `id-1`, `id-2` block keys
     * because those are pi's id followed by a digit or nothing. It also must not
     * collide with the `-diff` suffix [appendToolDiff] uses, and does not.
     */
    private fun failureKey(entryId: String?) = entryId?.let { "$it-turn-failed" } ?: nextKey("turn-failed")

    /**
     * Record the prompt the user just sent. Done locally (not from an event) so
     * the bubble appears the instant they hit send.
     *
     * A `/skill:name` prompt arrives here as the raw text the user typed, which
     * is not a skill block — the expansion happens inside pi. The split is still
     * applied so a caller that echoes the expanded form (or a re-render of one)
     * gets the same card as history replay.
     */
    /**
     * Append an ephemeral runtime/extension notification (`ctx.ui.notify` / diagnostics)
     * into the in-memory chat stream, matching official Pi 1.7.0 `interactive-mode.js`:
     *  - Never persisted to `.jsonl`; cleared on session switch/reset.
     *  - Consecutive `Info` notifications at the tail of the stream replace the previous
     *    trailing `Info` status row in-place (`showStatus` anti-spam rule).
     *  - `Warning` and `Error` always append a fresh row.
     */
    fun appendExtensionNotice(text: String, tone: Notice.Tone): TranscriptChange {
        if (text.isBlank()) return TranscriptChange.None
        val ts = now()
        if (tone == Notice.Tone.Info) {
            val lastIdx = items.lastIndex
            val last = items.getOrNull(lastIdx)
            if (last is Notice && last.tone == Notice.Tone.Info && last.key == lastExtensionStatusKey) {
                items[lastIdx] = last.copy(ts = ts, text = text)
                return TranscriptChange.Updated(lastIdx)
            }
        }
        maybeDaySeparator(ts)
        val key = nextKey("notify")
        lastExtensionStatusKey = if (tone == Notice.Tone.Info) key else null
        return append(Notice(key = key, ts = ts, text = text, tone = tone))
    }

    fun onUserPrompt(text: String, images: List<PiImage> = emptyList()): TranscriptChange {
        val ts = now()
        val hadDayBefore = items.size
        maybeDaySeparator(ts)
        val dayAdded = items.size > hadDayBefore
        val before = items.size
        val change = projectUser(text, images, ts) { prefix -> nextKey(prefix) }
        val count = items.size - before
        if (count > 0) {
            pendingUserEchoes.addLast(
                PendingUserEcho(
                    text = text,
                    start = before,
                    count = count,
                    imageCount = images.size,
                    addedDaySeparator = dayAdded,
                ),
            )
        }
        return change
    }

    private fun onUserMessageEnd(
        text: String,
        images: List<PiImage>,
        fallback: TranscriptChange,
    ): TranscriptChange {
        val matching = pendingUserEchoes.indexOfFirst { echo ->
            echo.text == text && (text.isNotEmpty() || echo.imageCount == images.size)
        }
        if (matching >= 0) {
            pendingUserEchoes.removeAt(matching)
            return fallback
        }
        if (pendingUserEchoes.isNotEmpty()) {
            return replaceEchoWithProjection(pendingUserEchoes.removeFirst(), text, images)
        }
        if (text.isEmpty() && images.isEmpty()) return fallback
        val ts = now()
        maybeDaySeparator(ts)
        return projectUser(text, images, ts) { prefix -> nextKey(prefix) }
    }

    /**
     * Drop the optimistic rows recorded for [echo] and append pi's own projection
     * of the message it actually queued.
     *
     * Only the tail is exchanged. `toolIndexByCallId` and `diffIndexByCallId` key
     * rows by position, so removing a row in the middle would make a later
     * `tool_execution_update`/`end` mutate the row above the one it means. A
     * queued `steer` whose text pi expanded can sit mid-transcript, behind tool
     * rows — there the optimistic row is left exactly as it is, which shows the
     * text the user typed instead of pi's expansion but never duplicates it and
     * never corrupts an index.
     */
    private fun replaceEchoWithProjection(
        echo: PendingUserEcho,
        text: String,
        images: List<PiImage>,
    ): TranscriptChange {
        if (echo.start + echo.count != items.size) return TranscriptChange.None
        repeat(echo.count) { items.removeAt(echo.start) }
        val ts = now()
        maybeDaySeparator(ts)
        return projectUser(text, images, ts) { prefix -> nextKey(prefix) }
    }

    /** Fold one engine event. Never throws. */
    fun onEvent(event: PiEvent): TranscriptChange = when (event) {
        // A new assistant message restarts content-block numbering, so the
        // per-index row map must not carry over.
        is PiEvent.MessageStart -> {
            if (event.role == "assistant") {
                val flushed = flushMessageDeltas(clearBuilders = true)
                textIndexByContentIndex.clear()
                thinkingIndexByContentIndex.clear()
                if (flushed >= 0) TranscriptChange.Updated(flushed) else TranscriptChange.None
            } else {
                TranscriptChange.None
            }
        }

        is PiEvent.MessageUpdate -> onMessageUpdate(event)
        is PiEvent.MessageEnd -> {
            // The message is over; the **turn** is not (see [finishStreaming]).
            val finished = finishStreaming(endsTurn = false)
            event.usage?.let { usage ->
                lastUsage = usage
                // The turn's own accounting takes only the assistant's **settled**
                // figure for this message — never `message_update`, which is
                // cumulative within a message (see [turnUsage]).
                if (event.role == "assistant") turnUsage = addUsage(turnUsage, usage)
            }
            // A truncated or aborted answer used to look exactly like a finished
            // one, and an aborted turn left its tool card spinning "运行中"
            // forever. pi reports both here
            // (`packages/tui/src/components/assistant-message.ts:180-199` for the
            // row and its `hasToolCalls` gate,
            // `interactive-mode.ts:3294-3304` for the closed tool cards); see
            // [failTurn], which the persisted-entry path in [onHistoryAssistant]
            // also uses so replay matches this.
            if (event.role == "assistant" && event.stopReason in TURN_FAILURE_REASONS) {
                failTurn(event.stopReason, event.errorMessage, event.hasToolCalls)
            } else if (event.role == "custom" && event.display != false && !event.text.isNullOrEmpty()) {
                // A live `role: "custom"` message is an extension's injected context.
                // History replay already renders it (`custom_message` entries reach
                // [onHookEntry]); the live chain used to drop it, so injected context
                // only appeared after a reload. `display: false` means pi keeps it in
                // context but hides it, exactly as [onHookEntry] treats it.
                onHookMessage(event.customType ?: "extension", event.text, details = event.details)
            } else if (event.role == "user") {
                // History replay reaches the same rows through `onEntry` -> the
                // persisted `message` entry; this is the live half, so an
                // extension's `sendUserMessage`, a delivered `steer`/`follow_up`,
                // and the app's own prompt all appear without a session reload.
                onUserMessageEnd(event.text.orEmpty(), event.images, finished)
            } else {
                finished
            }
        }
        PiEvent.AgentStart -> {
            streaming = true
            // A new turn: its usage starts from nothing. Zeroed here rather than at
            // `message_end` for the same reason `streaming` is (see [turnUsage]).
            turnUsage = null
            TranscriptChange.None
        }
        is PiEvent.AgentEnd -> endTurn()
        PiEvent.AgentSettled -> {
            // pi drains steering and follow-ups before it settles
            // (`agent-session.ts` `_handlePostAgentRun` -> `hasQueuedMessages`,
            // and `_emitAgentSettled` runs after that loop), so every echoed
            // message has been confirmed by now. Dropping leftovers keeps a
            // prompt pi rejected from blocking a later confirmation.
            pendingUserEchoes.clear()
            endTurn()
        }

        is PiEvent.ToolExecutionStart -> onToolStart(event)
        is PiEvent.ToolExecutionUpdate -> onToolUpdate(event)
        is PiEvent.ToolExecutionEnd -> onToolEnd(event)

        is PiEvent.ThinkingLevelChanged -> {
            event.level?.takeIf { it.isNotBlank() }?.let { thinkingLevel = it }
            TranscriptChange.None
        }

        is PiEvent.CompactionStart -> onCompactionStart(event)
        is PiEvent.CompactionEnd -> onCompactionEnd(event)

        // A turn ended; if the clock crossed midnight while running, the stream
        // needs a day boundary.
        is PiEvent.TurnEnd -> if (maybeDaySeparator(now())) {
            TranscriptChange.Appended(items.lastIndex)
        } else {
            TranscriptChange.None
        }

        is PiEvent.AutoRetryStart -> append(
            Notice(
                key = nextKey("retry"),
                ts = now(),
                text = ProtocolLocale.tr("正在重试", "Retrying") +
                    (event.attempt?.let { " $it" } ?: "") +
                    (event.maxAttempts?.let { "/$it" } ?: "") +
                    (event.delayMs?.let { ProtocolLocale.tr("，${it / 1000}s 后", " in ${it / 1000}s") } ?: "") +
                    (event.errorMessage?.let { ProtocolLocale.tr("：$it", ": $it") } ?: ""),
                tone = Notice.Tone.Warning,
            ),
        )

        is PiEvent.AutoRetryEnd -> if (event.success == false) {
            append(
                ErrorText(
                    key = nextKey("retry-failed"),
                    ts = now(),
                    message = ProtocolLocale.tr("重试失败，已停止", "Retry failed, stopped"),
                    detail = null,
                ),
            )
        } else {
            TranscriptChange.None
        }

        is PiEvent.ExtensionError -> append(
            ErrorText(
                key = nextKey("ext-error"),
                ts = now(),
                // `extensionPath` is the only attribution pi sends — without it
                // every broken extension reads the same as an idle one. See
                // [extensionErrorHeadline]; the hook name (`event`) stays
                // unshown, exactly as in pi's own UI.
                message = extensionErrorHeadline(event.extensionPath),
                detail = event.message,
            ),
        )

        // The whole entry object is on the wire (`agent-session.ts` emits
        // `{ type: "entry_appended"; entry: SessionEntry }` and `json-event.ts`
        // passes it through untouched), so it is projected directly. pi emits
        // this only from the extension `appendEntry` path; a refetch would be
        // the alternative and would leave a gap until it completed.
        is PiEvent.EntryAppended -> event.entry?.let(::onEntry) ?: TranscriptChange.None

        // Summarization retries are pi's own three-event retry loop for
        // compaction / branch-summary LLM calls. They have no session entry, so
        // they must be folded here or the retry loop is invisible and a stalling
        // context looks like a hang.
        is PiEvent.SummarizationRetryScheduled -> {
            val text = ProtocolLocale.tr("摘要重试", "Retrying summary") +
                (event.attempt?.let { " $it" } ?: "") +
                (event.maxAttempts?.let { "/$it" } ?: "") +
                (event.delayMs?.let { ProtocolLocale.tr("，${it / 1000}s 后", " in ${it / 1000}s") } ?: "") +
                (event.errorMessage?.let { ProtocolLocale.tr("：$it", ": $it") } ?: "")
            val open = summarizationNoticeIndex?.takeIf { items.getOrNull(it) is Notice }
            if (open == null) {
                val change = append(
                    Notice(
                        key = nextKey("summary-retry"),
                        ts = now(),
                        text = text,
                        tone = Notice.Tone.Warning,
                    ),
                )
                if (change is TranscriptChange.Appended) summarizationNoticeIndex = change.index
                change
            } else {
                // One row for the whole retry loop: a second attempt replaces
                // the first attempt's countdown instead of stacking a warning.
                items[open] = (items[open] as Notice).copy(text = text)
                TranscriptChange.Updated(open)
            }
        }

        is PiEvent.SummarizationRetryAttemptStart -> {
            val label = when (event.source) {
                "compaction" -> ProtocolLocale.tr("压缩摘要", "compaction summary")
                "branchSummary" -> ProtocolLocale.tr("分支摘要", "branch summary")
                else -> ProtocolLocale.tr("摘要", "summary")
            }
            val open = summarizationNoticeIndex?.takeIf { items.getOrNull(it) is Notice }
            if (open == null) {
                // Attached mid-retry: the scheduled event that opened the loop
                // was missed, so open the row now rather than dropping the state.
                val change = append(
                    Notice(
                        key = nextKey("summary-retry"),
                        ts = now(),
                        text = ProtocolLocale.tr("正在重试生成$label", "Retrying $label"),
                        tone = Notice.Tone.Warning,
                    ),
                )
                if (change is TranscriptChange.Appended) summarizationNoticeIndex = change.index
                change
            } else {
                val current = items[open] as Notice
                if (current.text.contains(label)) {
                    TranscriptChange.None
                } else {
                    items[open] = current.copy(text = ProtocolLocale.tr("${current.text}（$label）", "${current.text} ($label)"))
                    TranscriptChange.Updated(open)
                }
            }
        }

        is PiEvent.SummarizationRetryFinished -> {
            val index = summarizationNoticeIndex?.takeIf { items.getOrNull(it) is Notice }
            summarizationNoticeIndex = null
            if (index == null) {
                TranscriptChange.None
            } else {
                // pi sends no success flag here; the outcome arrives as
                // `compaction_end.errorMessage` (or the branch-summary failure),
                // so the row only stops looking like a pending retry.
                val current = items[index] as Notice
                items[index] = current.copy(
                    text = ProtocolLocale.tr("${current.text}，重试结束", "${current.text}, retry finished"),
                    tone = Notice.Tone.Info,
                )
                TranscriptChange.Updated(index)
            }
        }

        // A send pi refused before accepting it (`docs/rpc.md`: `success:false`
        // means rejected before acceptance — no model, no credentials, a command
        // that cannot be queued). No `message_end` will ever arrive for it, so the
        // optimistic row's echo must not stay in the queue: it would otherwise be
        // consumed by the next unrelated user message and hide it.
        is PiEvent.Response -> {
            if (!event.success && event.command in ECHOED_COMMANDS) {
                retractRejectedEchoes()
            } else {
                TranscriptChange.None
            }
        }

        // Anything newer than this build. A handful of entry-shaped types are
        // still projectable, so try those instead of dropping them; a name known
        // to be unwireable stays inert; everything else is surfaced once.
        is PiEvent.Unknown -> when {
            event.type in ENTRY_EVENT_TYPES -> {
                if (event.raw.isEmpty()) TranscriptChange.None else onEntry(event.raw)
            }

            // A name this build can name and that pi cannot put on this channel
            // (see [NON_WIRE_EVENT_TYPES]): reporting it as "an event newer than
            // this build" would tell the user something false.
            event.type in NON_WIRE_EVENT_TYPES -> TranscriptChange.None

            else -> {
                // F25: a genuinely unknown event kind is
                // made visible, exactly like an unknown assistant delta below — the
                // two must not disagree about whether an engine upgrade degrades the
                // UI or silently blanks it. The renderer's own
                // `else -> NoticeBlock("暂不支持的内容块")` was deleted: TranscriptItem is
                // sealed, so that branch was unreachable and this is the only place an
                // unknown kind can appear.
                //
                // The row says what the user needs (this build is older than the
                // engine) and nothing else: the wire name `event.type` is internal, so
                // it is deliberately not printed. The sentence is shared verbatim with
                // `AssistantDelta.Unknown`, so the dedupe below is across both sites —
                // at most one such row per transcript, however many unknown kinds
                // arrive (that is the anti-noise behaviour we want, and it is why this
                // key's prefix only decides where the row sits in the stream).
                val text = ProtocolLocale.tr(
                    "收到一条当前版本不认识的消息；升级 App 后可能可见。",
                    "Received a message type unrecognized by this app version; updating the app may display it.",
                )
                if (items.any { it is Notice && it.text == text }) {
                    TranscriptChange.None
                } else {
                    append(Notice(key = nextKey("event"), ts = now(), text = text))
                }
            }
        }

        else -> TranscriptChange.None
    }

    // ------------------------------------------------------------- live blocks

    /**
     * Close every still-streaming [ThinkingBlock] in the current assistant message and stamp its
     * elapsed duration at [ts]. Called when answer text (`text_start` / `text_delta`) or a tool call
     * (`toolcall_start`) begins before a provider emits `thinking_end` (e.g. `openai-completions.js`
     * flushes `thinking_end` only after the whole SSE stream finishes).
     */
    private fun settleOpenThinkingBlocks(ts: Long = now()): Int {
        if (thinkingIndexByContentIndex.isEmpty()) return -1
        var touched = -1
        val openEntries = thinkingIndexByContentIndex.entries.toList()
        for ((contentIndex, rowIndex) in openEntries) {
            thinkingIndexByContentIndex.remove(contentIndex)
            val acc = pendingThinkingBuilders.remove(contentIndex)
            lastThinkingPublishAt.remove(contentIndex)
            thinkingStartedAtByContentIndex.remove(contentIndex)
            suppressedMessageIndices.remove(rowIndex)
            val current = items.getOrNull(rowIndex) as? ThinkingBlock ?: continue
            val accumulated = acc?.toString() ?: current.text
            items[rowIndex] = current.copy(
                text = accumulated,
                streaming = false,
                elapsedMs = current.elapsedMs ?: (ts - current.ts).coerceAtLeast(0),
            )
            settledThinkingIndexByContentIndex[contentIndex] = rowIndex
            touched = rowIndex
        }
        return touched
    }

    private fun onMessageUpdate(event: PiEvent.MessageUpdate): TranscriptChange {
        // Latest accounting for the status row (F10); `message_update.usage` is
        // cumulative, so the newest value simply replaces the previous one.
        event.usage?.let { lastUsage = it }
        val delta = event.delta ?: return TranscriptChange.None
        streaming = true
        return when (delta) {
            is AssistantDelta.ThinkingStart -> {
                thinkingStartedAtByContentIndex.putIfAbsent(delta.contentIndex, now())
                TranscriptChange.None
            }

            is AssistantDelta.TextStart -> {
                val settled = settleOpenThinkingBlocks()
                if (settled >= 0) TranscriptChange.Updated(settled) else TranscriptChange.None
            }

            is AssistantDelta.TextDelta -> {
                val ts = now()
                val settled = settleOpenThinkingBlocks(ts)
                // One row per pi content block, keyed by `contentIndex`, so an
                // interleaved block lands after the tool card rather than inside
                // the first text row.
                val index = textIndexByContentIndex[delta.contentIndex]
                if (index != null && items.getOrNull(index) is AssistantText) {
                    val current = items[index] as AssistantText
                    val acc = pendingTextBuilders.getOrPut(delta.contentIndex) { StringBuilder(current.text) }
                    acc.append(delta.delta)
                    if (messageDeltaThrottleMs > 0L && settled < 0) {
                        val last = lastTextPublishAt[delta.contentIndex]
                        if (last != null && ts - last < messageDeltaThrottleMs) {
                            suppressedMessageIndices += index
                            return TranscriptChange.None
                        }
                        lastTextPublishAt[delta.contentIndex] = ts
                        suppressedMessageIndices.remove(index)
                    } else if (messageDeltaThrottleMs > 0L) {
                        lastTextPublishAt[delta.contentIndex] = ts
                        suppressedMessageIndices.remove(index)
                    }
                    items[index] = current.copy(text = acc.toString())
                    TranscriptChange.Updated(index)
                } else {
                    textIndexByContentIndex[delta.contentIndex] = items.size
                    pendingTextBuilders[delta.contentIndex] = StringBuilder(delta.delta)
                    if (messageDeltaThrottleMs > 0L) {
                        lastTextPublishAt[delta.contentIndex] = ts
                    }
                    append(
                        AssistantText(
                            key = nextKey("assistant"),
                            ts = ts,
                            text = delta.delta,
                            streaming = true,
                        ),
                    )
                }
            }

            is AssistantDelta.ThinkingDelta -> {
                if (delta.delta.isEmpty()) return TranscriptChange.None
                var index = thinkingIndexByContentIndex[delta.contentIndex]
                if (index == null) {
                    val reopened = settledThinkingIndexByContentIndex.remove(delta.contentIndex)
                    if (reopened != null && items.getOrNull(reopened) is ThinkingBlock) {
                        thinkingIndexByContentIndex[delta.contentIndex] = reopened
                        val prev = items[reopened] as ThinkingBlock
                        items[reopened] = prev.copy(streaming = true, elapsedMs = null)
                        index = reopened
                    }
                }
                if (index != null && items.getOrNull(index) is ThinkingBlock) {
                    val current = items[index] as ThinkingBlock
                    val acc = pendingThinkingBuilders.getOrPut(delta.contentIndex) { StringBuilder(current.text) }
                    acc.append(delta.delta)
                    if (messageDeltaThrottleMs > 0L) {
                        val ts = now()
                        val last = lastThinkingPublishAt[delta.contentIndex]
                        if (last != null && ts - last < messageDeltaThrottleMs) {
                            suppressedMessageIndices += index
                            return TranscriptChange.None
                        }
                        lastThinkingPublishAt[delta.contentIndex] = ts
                        suppressedMessageIndices.remove(index)
                    }
                    items[index] = current.copy(text = acc.toString())
                    TranscriptChange.Updated(index)
                } else {
                    val ts = now()
                    val startedAt = thinkingStartedAtByContentIndex.remove(delta.contentIndex) ?: ts
                    thinkingIndexByContentIndex[delta.contentIndex] = items.size
                    pendingThinkingBuilders[delta.contentIndex] = StringBuilder(delta.delta)
                    if (messageDeltaThrottleMs > 0L) {
                        lastThinkingPublishAt[delta.contentIndex] = ts
                    }
                    append(
                        ThinkingBlock(
                            key = nextKey("thinking"),
                            ts = startedAt,
                            text = delta.delta,
                            streaming = true,
                            level = thinkingLevel,
                        ),
                    )
                }
            }

            // `text_end.content` is pi's authoritative text for the block
            // (`packages/ai/src/types.ts`). Replacing rather than ignoring it means
            // a dropped or reordered delta cannot leave the row wrong.
            is AssistantDelta.TextEnd -> {
                val content = delta.content
                val index = textIndexByContentIndex.remove(delta.contentIndex)
                val acc = pendingTextBuilders.remove(delta.contentIndex)
                lastTextPublishAt.remove(delta.contentIndex)
                val current = if (index == null) null else items.getOrNull(index) as? AssistantText
                val wasSuppressed = index != null && suppressedMessageIndices.remove(index)
                if (index == null || current == null) {
                    TranscriptChange.None
                } else {
                    val finalText = content?.takeIf { it.isNotEmpty() } ?: acc?.toString() ?: current.text
                    if (current.text == finalText && !wasSuppressed) {
                        TranscriptChange.None
                    } else {
                        items[index] = current.copy(text = finalText)
                        TranscriptChange.Updated(index)
                    }
                }
            }

            // F24: the same authoritative-overwrite contract as [TextEnd], plus
            // the one case [TextEnd] cannot have. pi documents that "Redacted
            // thinking may be complete at start and emit no deltas"
            // (`packages/ai/src/types.ts:542-543`), and the cumulative `message`
            // its TUI renders is stripped from the wire
            // (`modes/json-event.ts:40-45`, `:56-60`) — so for such a block this
            // event is the only thing that can put the text on screen. Ignoring it
            // does not merely risk a corrupt row, it loses the block entirely.
            is AssistantDelta.ThinkingEnd -> {
                val content = delta.content
                val activeIndex = thinkingIndexByContentIndex.remove(delta.contentIndex)
                val settledIndex = if (activeIndex == null) {
                    settledThinkingIndexByContentIndex.remove(delta.contentIndex)
                } else {
                    null
                }
                val index = activeIndex ?: settledIndex
                val acc = pendingThinkingBuilders.remove(delta.contentIndex)
                lastThinkingPublishAt.remove(delta.contentIndex)
                val startedAt = thinkingStartedAtByContentIndex.remove(delta.contentIndex)
                val current = if (index == null) null else items.getOrNull(index) as? ThinkingBlock
                if (index != null) suppressedMessageIndices.remove(index)
                if (index != null && current != null) {
                    // Guard against empty string `""` in `thinking_end.content` from some providers:
                    // never wipe accumulated streaming deltas with an empty string.
                    // If the block was already settled implicitly when answer text started (e.g.
                    // `openai-completions.js`), preserve its true thinking duration rather than
                    // overwriting with the end-of-message timestamp.
                    val accumulated = acc?.toString() ?: current.text
                    val finalText = content?.takeIf { it.isNotEmpty() } ?: accumulated
                    val finalElapsed = current.elapsedMs ?: (now() - current.ts).coerceAtLeast(0)
                    if (!current.streaming && current.text == finalText && current.elapsedMs == finalElapsed) {
                        TranscriptChange.None
                    } else {
                        items[index] = current.copy(
                            text = finalText,
                            streaming = false,
                            elapsedMs = finalElapsed,
                        )
                        TranscriptChange.Updated(index)
                    }
                } else if (content.isNullOrEmpty()) {
                    TranscriptChange.None
                } else {
                    // Delta-less reasoning (e.g. redacted thinking or summary-only reasoning):
                    // measure from `thinking_start` when real time elapsed; omit 0ms instant blocks.
                    val endTs = now()
                    val elapsed = startedAt?.let { (endTs - it).coerceAtLeast(0L) }?.takeIf { it > 0L }
                    append(
                        ThinkingBlock(
                            key = nextKey("thinking"),
                            ts = startedAt ?: endTs,
                            text = content,
                            streaming = false,
                            level = thinkingLevel,
                            elapsedMs = elapsed,
                        ),
                    )
                }
            }

            // A tool call announces itself before its arguments finish streaming,
            // so the card can show the tool name immediately.
            is AssistantDelta.ToolCallStart -> {
                val ts = now()
                val settled = settleOpenThinkingBlocks(ts)
                val flushed = flushMessageDeltas(clearBuilders = false)
                val callId = delta.id ?: nextKey("toolcall")
                if (toolIndexByCallId.containsKey(callId)) {
                    when {
                        settled >= 0 -> TranscriptChange.Updated(settled)
                        flushed >= 0 -> TranscriptChange.Updated(flushed)
                        else -> TranscriptChange.None
                    }
                } else {
                    toolIndexByCallId[callId] = items.size
                    append(
                        ToolCall(
                            key = callId,
                            ts = ts,
                            toolCallId = callId,
                            toolName = delta.toolName.orEmpty(),
                            status = ToolStatus.Pending,
                        ),
                    )
                }
            }

            // `toolcall_end` carries the assembled `toolCall`, so the placeholder
            // card opened by `toolcall_start` can gain its name and arguments
            // before the tool actually runs.
            is AssistantDelta.ToolCallEnd -> {
                val flushed = flushMessageDeltas(clearBuilders = false)
                val index = delta.id?.let { toolIndexByCallId[it] }
                    ?: items.indexOfLast { it is ToolCall && it.status == ToolStatus.Pending }
                val current = items.getOrNull(index) as? ToolCall
                if (current == null) {
                    if (flushed >= 0) TranscriptChange.Updated(flushed) else TranscriptChange.None
                } else {
                    toolIndexByCallId[current.toolCallId] = index
                    items[index] = current.copy(
                        toolName = delta.name?.takeIf { it.isNotEmpty() } ?: current.toolName,
                        args = delta.arguments ?: current.args,
                    )
                    TranscriptChange.Updated(index)
                }
            }

            is AssistantDelta.Error -> {
                flushMessageDeltas(clearBuilders = false)
                append(
                    ErrorText(
                        key = nextKey("provider-error"),
                        ts = now(),
                        message = ProtocolLocale.tr("模型调用失败", "Model request failed"),
                        detail = delta.reason,
                    ),
                )
            }

            // A delta kind a newer pi introduced. Made visible on purpose: the
            // class's own contract is that an engine upgrade degrades the UI
            // rather than blanking it, and a silently swallowed kind is
            // indistinguishable from a stall.
            //
            // The row says what the user needs (this build is older than the
            // engine) and nothing else: the wire name `delta.kind` is internal, so
            // it is deliberately not printed. The sentence is shared verbatim with
            // `PiEvent.Unknown` in `onEvent` — which also means the dedupe below is
            // across both sites, i.e. at most one such row per transcript however
            // many unknown kinds arrive, which is the anti-noise behaviour we want.
            is AssistantDelta.Unknown -> {
                val text = ProtocolLocale.tr(
                    "收到一条当前版本不认识的消息；升级 App 后可能可见。",
                    "Received a message type unrecognized by this app version; updating the app may display it.",
                )
                if (items.any { it is Notice && it.text == text }) {
                    TranscriptChange.None
                } else {
                    append(Notice(key = nextKey("delta"), ts = now(), text = text))
                }
            }

            else -> TranscriptChange.None
        }
    }

    /**
     * 这个 id 是否是 pi 给**嵌套工具调用**分配的 id —— 也就是扩展用 `ctx.executeTool()`
     * 发起的调用（codemode 脚本与 MCP 都走这条路），不是模型自己发的调用。
     *
     * pi 把这类 id 定成 `<父调用 id>/<n>`，见 `core/nested-tool-calls.ts:186-190` 的
     * `id: ${callerId}/${scope.nextId++}`；同时它向宿主承诺这些 id **不进 transcript**
     * （`docs/extensions.md:148`「These ids do not appear as tool calls or tool results in
     * the transcript.」）。RPC 模式仍然原样转发它们的三个生命周期事件
     * （`modes/json-event.ts:60-63` 对非 `message_update` 的事件一律透传），所以把它们挡在
     * transcript 之外是宿主这一侧要兑现的承诺。不挡的症状：codemode 脚本里每一次
     * `read`/`bash` 都会多出一张**顶层**卡片，而嵌套调用不落盘（`nestedCalls` 只留名字、
     * 状态与时长，从不留结果），重开会话后这些卡片又凭空消失。
     *
     * 判据有两层，**权威字段优先**：
     *
     *  1. `parentToolCallId` —— pi 在嵌套事件的三个形状上都把它标成**必填**
     *     （`core/nested-tool-calls.ts:112-128`），而 `modes/json-event.ts:49-51` 对非
     *     `message_update` 的事件一律**原样透传**，所以它确实到达解析层
     *     （`protocol/.../Events.kt` 的三个 `ToolExecution*` 类）。这一层不需要任何形状假设。
     *  2. id 形状 `<父调用 id>/<n>`（`nested-tool-calls.ts:186-190` 的
     *     `id: ${callerId}/${scope.nextId++}`）—— 只在字段缺席时才用。匹配故意收得很紧：
     *     前缀必须是本 reducer 已经见过的工具调用（[toolIndexByCallId]，只在 [reset] 里清空、
     *     从不逐条删除），因此一个恰好含 `/` 的 provider id 不会被误判成嵌套调用（provider
     *     id 的形状见 `ai/src/api/transform-messages.ts:60-64` 与
     *     `ai/src/api/google-generative-ai.ts:197-201`）。深度大于 1 的 id（`a/1/2`）沿前缀
     *     逐级上溯，直到撞上那个真正建过卡片的祖先。
     *
     * 三层代码都要挡，不能只挡 [onToolStart]：`_update` 只会写 start 已经建出的那张卡片，
     * 而 `_end` 会走到 [finalizeTool]，它面对**查不到 id 的调用**是直接 `append` 一张新卡片
     * （这条路径本来是留给「reducer 漏掉了 start」的孤儿调用的）。所以只挡 start 只是把
     * 顶层卡片推后一个事件出现。
     */
    private fun isNestedToolCall(callId: String, parentToolCallId: String?): Boolean {
        // The authoritative signal: pi sets it on every nested lifecycle event and never on
        // a model-issued one (see `Events.kt`'s `ToolExecutionStart.parentToolCallId`).
        if (parentToolCallId != null) return true
        // Fallback for an event that arrived without it. The shape below is what
        // `nested-tool-calls.ts:186-190` builds, and the match is deliberately tight: the
        // prefix must be a call this reducer has already seen ([toolIndexByCallId], cleared
        // only by [reset]), so a provider id that happens to contain `/` is not mistaken for
        // a nested one. Depth above 1 (`a/1/2`) walks up to the ancestor that drew a card.
        val slash = callId.lastIndexOf('/')
        if (slash <= 0 || slash == callId.length - 1) return false
        if (!callId.substring(slash + 1).all { it in '0'..'9' }) return false
        val parent = callId.substring(0, slash)
        return toolIndexByCallId.containsKey(parent) || isNestedToolCall(parent, null)
    }

    private fun onToolStart(event: PiEvent.ToolExecutionStart): TranscriptChange {
        streaming = true
        // 嵌套调用不是 transcript 内容；三个入口都要挡的理由见 [isNestedToolCall]。
        if (isNestedToolCall(event.toolCallId, event.parentToolCallId)) return TranscriptChange.None
        flushMessageDeltas(clearBuilders = false)
        val existing = toolIndexByCallId[event.toolCallId]
        if (existing != null) {
            val current = items.getOrNull(existing)
            if (current is ToolCall) {
                items[existing] = current.copy(
                    toolName = event.toolName.ifEmpty { current.toolName },
                    args = event.args ?: current.args,
                    status = ToolStatus.Pending,
                    // **A call started again under an id this transcript already used**: the
                    // live snapshot belongs to the *previous* run, so it goes with the restart
                    // rather than being shown against the new one until its first update lands.
                    //
                    // Only reachable if the engine reuses a `toolCallId` (or emits a second
                    // `tool_execution_start` for one) — its ids are unique per call, and
                    // `AssistantDelta.ToolCallStart` guards on `toolIndexByCallId`, so this is
                    // defence in depth rather than a path seen in practice.
                    //
                    // The *other* settled fields on this branch — `output`, `details`, the
                    // recorded duration, the exit code — keep the same behaviour they already
                    // had (they are not reset here), so a reused id shows the previous run's
                    // result until the new one overwrites it. That is pre-existing and is left
                    // alone: changing it is a restart-semantics decision, not this field's.
                    liveDetails = null,
                )
                return TranscriptChange.Updated(existing)
            }
        }
        toolIndexByCallId[event.toolCallId] = items.size
        return append(
            ToolCall(
                key = event.toolCallId,
                ts = now(),
                toolCallId = event.toolCallId,
                toolName = event.toolName,
                args = event.args,
                status = ToolStatus.Pending,
            ),
        )
    }

    private fun onToolUpdate(event: PiEvent.ToolExecutionUpdate): TranscriptChange {
        // 见 [isNestedToolCall]：`_update` 自己不会建行（查不到 id 就返回 None），这一挡是
        // 把三个入口凑齐、免得将来有别的路径替嵌套 id 建了行。
        if (isNestedToolCall(event.toolCallId, event.parentToolCallId)) return TranscriptChange.None
        val index = toolIndexByCallId[event.toolCallId] ?: return TranscriptChange.None
        val current = items.getOrNull(index) as? ToolCall ?: return TranscriptChange.None
        // **An update with no text is still an update.**
        //
        // pi's `codemode` publishes its progress as `{ content: [], details: { calls: […] } }`
        // — **no text at all** (`dist/extensions/codemode/execute.js:395`) — and `contentText`
        // answers `null` for an empty block list (`Events.kt:767-785`). The old `partialText ?:
        // return` therefore threw away every codemode progress event before the snapshot could
        // be recorded, which is exactly the payload [ToolCall.liveDetails] exists for: the
        // nested-call rows would only ever appear once the script had finished.
        //
        // An update that carries *neither* text nor details is still dropped (bash's first,
        // empty update, `core/tools/bash.js:216`).
        val chunk = event.partialText
        val partialDetails = event.partialDetails
        if (chunk == null && partialDetails == null) return TranscriptChange.None
        // Engine updates are cumulative snapshots for some tools and deltas for
        // others; take the longer of "append" and "replace" so neither regresses.
        //
        // Decided against the **accumulator**, not against the row: the row is only as new
        // as the last publication ([pendingToolOutput]), and a cumulative snapshot
        // compared against a stale row would be appended to it instead of replacing it.
        // The two agree whenever the row is current, so the decision is the same one the
        // code always meant to make.
        //
        // The accumulator is created **only** for an update that carried text: a details-only
        // publication must leave `output` exactly as it was, and a fresh accumulator would
        // otherwise materialise as an empty string over the output already on screen.
        val acc = if (chunk != null) {
            pendingToolOutput.getOrPut(event.toolCallId) { StringBuilder(current.output) }
        } else {
            null
        }
        if (acc != null && chunk != null) {
            when {
                chunk.isEmpty() -> Unit
                acc.isEmpty() -> acc.append(chunk)
                chunk.length >= acc.length &&
                    chunk.startsWith(acc.substring(0, minOf(PREFIX_COMPARE_CHARS, acc.length))) -> {
                    acc.setLength(0)
                    acc.append(chunk)
                }
                else -> acc.append(chunk)
            }
        }
        // F8: the row above is the truth; only the repaint is coalesced. Before
        // this, every chunk published a whole transcript, so a `bash`/`grep`
        // emitting hundreds of chunks a second drove hundreds of publications a
        // second — the visible symptom is a jittering output area exactly during
        // the long operations the user is watching (docs/rendering-review.md F8;
        // spec §4.3 `tool_execution_update` → "节流 200ms").
        val now = now()
        val last = lastToolPublishAt[event.toolCallId]
        if (last != null && now - last < TOOL_UPDATE_THROTTLE_MS) {
            suppressedToolUpdate = index
            return TranscriptChange.None
        }
        lastToolPublishAt[event.toolCallId] = now
        suppressedToolUpdate = null
        lastExtensionStatusKey = null
        // This publication materialises the row — the only point at which the accumulated
        // text becomes a `String` — and the accumulator is dropped with it, so the next
        // chunk starts from what was just published.
        //
        // `liveDetails` rides along so a tool whose progress lives in `details` (codemode's
        // nested calls) can be drawn while it runs. It never touches `details`, which stays
        // "what the settled result carried" — see [ToolCall.liveDetails]. And a details-only
        // publication writes **no** output: `output` keeps whatever the row already had.
        items[index] = current.copy(
            output = acc?.toString() ?: current.output,
            liveDetails = partialDetails ?: current.liveDetails,
        )
        pendingToolOutput.remove(event.toolCallId)
        return TranscriptChange.Updated(index)
    }

    private fun onToolEnd(event: PiEvent.ToolExecutionEnd): TranscriptChange {
        // 见 [isNestedToolCall]：`_end` 是三个入口里唯一会**新建**卡片的那一个 ——
        // [finalizeTool] 对查不到 id 的调用是 append，所以只挡 start 挡不住它。
        if (isNestedToolCall(event.toolCallId, event.parentToolCallId)) return TranscriptChange.None
        flushMessageDeltas(clearBuilders = false)
        return finalizeTool(
            callId = event.toolCallId,
            toolName = event.toolName,
            output = event.resultText,
            isError = event.isError,
            details = event.details,
            ts = now(),
            images = event.resultImages,
            // pi 1.1.0 的记录值（[ToolCall.durationMs]）；旧引擎缺席时是 null，读数回落墙钟。
            durationMs = event.durationMs,
        )
    }

    /**
     * Close a tool call and, when its `details` carry a diff, append the
     * `tool-diff` block that follows the card. Shared by the live event path and
     * the history projection so both produce identical rows.
     */
    private fun finalizeTool(
        callId: String,
        toolName: String?,
        output: String?,
        isError: Boolean,
        details: JsonElement?,
        ts: Long,
        images: List<PiImage> = emptyList(),
        /**
         * pi 1.1.0 的记录值。**只在它真的来了的时候覆盖**（`?: current.durationMs`）：
         * 会话重建（`get_entries` 重放）会先建出没有这个数的行，随后的实时事件才带上它，
         * 不能因为一次缺席把它擦掉。
         */
        durationMs: Long? = null,
    ): TranscriptChange {
        // The throttle may be holding output this card has not published yet, and
        // everything below reads (and can rewrite) its `output`: flush first, or a tool
        // end would finalise a card missing its last chunks.
        flushToolOutputs()
        val index = toolIndexByCallId[callId]
        val change: TranscriptChange
        if (index != null && items.getOrNull(index) is ToolCall) {
            val current = items[index] as ToolCall
            items[index] = current.copy(
                toolName = toolName?.takeIf { it.isNotEmpty() } ?: current.toolName,
                status = if (isError) ToolStatus.Error else ToolStatus.Success,
                output = output ?: current.output,
                isError = isError,
                details = details ?: current.details,
                endedAt = ts,
                durationMs = durationMs ?: current.durationMs,
                exitCode = detailsExitCode(details) ?: current.exitCode,
                // F23: pi marks a truncated tool result in `details.truncation`
                // (or `details.truncated`); nothing ever set this flag, so the
                // UI's "已截断" label was unreachable.
                outputTruncated = current.outputTruncated || detailsTruncated(details),
                images = images.ifEmpty { current.images },
                // **The live snapshot is released the moment the settled result has its own
                // `details`.** From here on the card reads `details` (it prefers it), so keeping
                // the snapshot would hold the last in-flight payload — for codemode, the whole
                // nested-call list the engine sent — resident for the life of the transcript
                // for nothing. A result that carries **no** details keeps it: then it is still
                // the only view of the tool's calls there is.
                liveDetails = if (details != null) null else current.liveDetails,
            )
            change = TranscriptChange.Updated(index)
        } else {
            toolIndexByCallId[callId] = items.size
            items += ToolCall(
                key = callId,
                ts = ts,
                toolCallId = callId,
                toolName = toolName.orEmpty(),
                status = if (isError) ToolStatus.Error else ToolStatus.Success,
                output = output.orEmpty(),
                isError = isError,
                details = details,
                endedAt = ts,
                durationMs = durationMs,
                exitCode = detailsExitCode(details),
                outputTruncated = detailsTruncated(details),
                images = images,
            )
            change = TranscriptChange.Appended(items.lastIndex)
        }
        // F8: a card that finalises always publishes its final state — the
        // throttle is on the stream, never on the end of it — and its stamp is
        // dropped so the id cannot outlive the card in this map.
        lastToolPublishAt.remove(callId)
        if (index != null && suppressedToolUpdate == index) suppressedToolUpdate = null
        return appendToolDiff(callId, toolName, details, ts) ?: change
    }

    /**
     * The path argument of the call with this id, out of the call's own `args`
     * (`path` for `read`/`write`/`ls`, `file_path` for `edit` — pi's two spellings,
     * the same pair `ui/blocks/ToolBlockChrome.kt`'s `toolCommandText` reads).
     *
     * Returns null when the card was never opened (a diff whose call the app did not
     * see) or when the call carried no path at all.
     */
    private fun callArgsPath(callId: String): String? {
        val index = toolIndexByCallId[callId] ?: return null
        val args = (items.getOrNull(index) as? ToolCall)?.args ?: return null
        for (key in listOf("path", "file_path", "filePath")) {
            args.str(key)?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    private fun appendToolDiff(
        callId: String,
        toolName: String?,
        details: JsonElement?,
        ts: Long,
    ): TranscriptChange? {
        val text = detailsDiffText(details) ?: return null
        // The path, in the order the three sources can actually answer:
        //  1. `details.path` — what a file-oriented tool usually carries (pi's `edit`
        //     does **not**: `core/tools/edit.ts:210` is `{ diff, patch,
        //     firstChangedLine }`, which is why the card used to be titled
        //     「未命名文件」);
        //  2. `--- a/…` / `+++ b/…` — [diffPath], which answers for the `patch`
        //     shape and is what `buildToolDiff` would have consulted anyway;
        //  3. the **call's own arguments** (`path` / `file_path`), the same field
        //     `summarizeToolArgs` prints on the card above, looked up by call id
        //     because the diff row is built beside the call rather than from it.
        // 「未命名文件」 is left for the case where all three are genuinely absent.
        val path = detailsString(details, "path", "file", "filePath", "relativePath")
            ?: diffPath(text)
            ?: callArgsPath(callId)
            ?: ""
        val added = details?.let { (it as? JsonObject)?.int("added") }
        val removed = details?.let { (it as? JsonObject)?.int("removed") }
        val truncated = (details as? JsonObject)?.bool("truncated") ?: false
        val diff = buildToolDiff(
            key = "$callId-diff",
            ts = ts,
            text = text,
            path = path,
            toolCallId = callId,
            toolName = toolName.orEmpty(),
            added = added,
            removed = removed,
            truncated = truncated,
        )
        val existing = diffIndexByCallId[callId]
        if (existing != null) {
            val current = items.getOrNull(existing)
            if (current is ToolDiff) {
                items[existing] = diff.copy(
                    key = current.key,
                    ts = current.ts,
                    path = diff.path.ifEmpty { current.path },
                )
                return TranscriptChange.Updated(existing)
            }
        }
        diffIndexByCallId[callId] = items.size
        items += diff
        return TranscriptChange.Appended(items.lastIndex)
    }

    // -------------------------------------------------------------- compaction

    /**
     * Report a turn pi ended abnormally, and close every tool card that can no
     * longer finish (F3 + F2).
     *
     * Both of the app's entry points — the live `message_end` event and the
     * persisted `message` entry that [seedFromHistory] projects — funnel through
     * here, so a reopened session shows exactly what the live stream showed. The
     * two decisions are pi's own, each taken from one condition rather than a
     * local invention:
     *
     *  - **Which cards close.** `aborted` and `error` only.
     *    `packages/coding-agent/src/modes/interactive/interactive-mode.ts:3294`
     *    (live) and `:3735` (replay) both read
     *    `message.stopReason === "aborted" || message.stopReason === "error"`
     *    before `updateResult({content:[{type:"text",text:errorMessage}],
     *    isError:true})` — `:3298-3303` / `:3745-3746`. A `length` stop runs
     *    through the *else* branch (`:3305-3315`) and closes nothing, because the
     *    turn may still be resumed; its signal is the separate truncation row
     *    below.
     *  - **Whether the row is appended.**
     *    `packages/tui/src/components/assistant-message.ts:180-199`: `length`
     *    always prints; `aborted`/`error` print only while
     *    `!hasToolCalls` (`:180` = `content.some(c => c.type === "toolCall")`),
     *    because with a tool call pi lets the closed card carry the error
     *    instead of printing it twice.
     *
     * The wording is the app's own: pi's English strings are "Response was
     * truncated before completion." (`:185`), the abort message (`:189-193`) and
     * "Error: …" (`:196-198`), and the whole app speaks Chinese. One pi literal is
     * honoured rather than translated — the `errorMessage === "Request was
     * aborted"` case at `:190`, which pi replaces with its fixed "Operation
     * aborted" — so the app's generic sentence covers it instead of echoing a
     * provider string that pi itself refuses to echo. For `error`, `errorMessage`
     * (or pi's own `"Unknown error"` fallback at `:196`) becomes the row's whole
     * sentence, and a closed card's [ToolCall.output] gets that same text,
     * exactly like pi's `updateResult`.
     *
     * The reason set is `StopReason`'s non-normal members
     * (`packages/ai/src/types.ts:406`: `pending | stop | length | toolUse |
     * error | aborted | deferred`) minus the four that are not failures.
     *
     * [key] is passed in rather than synthesised so the history path can derive
     * it from pi's entry id, which keeps a re-seed from stacking a second row
     * (the live path uses `null` and gets a fresh synthetic key per turn).
     */
    private fun failTurn(
        reason: String?,
        errorMessage: String?,
        hasToolCalls: Boolean,
        key: String? = null,
    ): TranscriptChange {
        val ts = now()
        val truncated = reason == "length"
        // pi: `length` prints unconditionally; aborted/error print only when the
        // message carried no tool call (assistant-message.ts:182-199).
        val shouldAppend = truncated || !hasToolCalls
        // The sentence is pi's own content in every branch, so it never needs a
        // second "detail" line repeating it (`errorMessage` is exactly what pi
        // prints). Only one pi literal is replaced rather than carried through:
        // `assistant-message.ts:190` discards `errorMessage === "Request was
        // aborted"` in favour of a fixed line, and the app's generic Chinese
        // sentence is the equivalent of that fixed line.
        val message = when {
            truncated -> ProtocolLocale.tr("回复被令牌上限截断", "Response truncated at token limit")
            reason == "aborted" -> errorMessage
                ?.takeIf { it.isNotBlank() && it != "Request was aborted" }
                ?: ProtocolLocale.tr("回合已中止", "Turn aborted")
            else -> errorMessage?.takeIf { it.isNotBlank() } ?: "Unknown error"
        }

        val kind = when {
            truncated -> ErrorText.Kind.Truncated
            reason == "aborted" -> ErrorText.Kind.Aborted
            else -> ErrorText.Kind.Error
        }
        var change: TranscriptChange = if (shouldAppend) {
            append(ErrorText(key = key ?: nextKey("turn-failed"), ts = ts, message = message, kind = kind))
        } else {
            TranscriptChange.None
        }

        // pi closes the cards on `aborted`/`error` only — never on `length`.
        if (reason == "aborted" || reason == "error") {
            // The loop below keeps a card's own output when it has one (`ifEmpty`), so the
            // unpublished tail has to be in the row before it runs.
            flushToolOutputs()
            for (i in items.indices) {
                val call = items.getOrNull(i) as? ToolCall ?: continue
                if (call.status != ToolStatus.Pending) continue
                items[i] = call.copy(
                    status = ToolStatus.Error,
                    isError = true,
                    endedAt = ts,
                    output = call.output.ifEmpty { message },
                )
                // F8: closing the card publishes it, so a chunk the throttle was
                // still holding is delivered with it.
                lastToolPublishAt.remove(call.toolCallId)
                if (suppressedToolUpdate == i) suppressedToolUpdate = null
                change = TranscriptChange.Updated(i)
            }
        }
        return change
    }

    private fun onCompactionStart(event: PiEvent.CompactionStart): TranscriptChange {
        val ts = now()
        maybeDaySeparator(ts)
        items += CompactionMarker(
            key = nextKey("compaction"),
            ts = ts,
            status = CompactionMarker.Status.Running,
            reason = event.reason,
        )
        runningCompactionIndex = items.lastIndex
        return TranscriptChange.Appended(items.lastIndex)
    }

    private fun onCompactionEnd(event: PiEvent.CompactionEnd): TranscriptChange {
        val index = runningCompactionIndex?.takeIf { items.getOrNull(it) is CompactionMarker }
            ?: items.indexOfLast { it is CompactionMarker && it.status == CompactionMarker.Status.Running }
        val status = when {
            event.errorMessage != null -> CompactionMarker.Status.Failed
            event.aborted -> CompactionMarker.Status.Aborted
            event.willRetry -> CompactionMarker.Status.Running
            else -> CompactionMarker.Status.Done
        }
        // `compaction_end.result` is the only live source of the summary: the
        // `compaction` session entry that also carries it is appended by the
        // session manager and never announced as `entry_appended`. Without this
        // the finished block is an unlabelled row until the session is reopened.
        val result = event.result
        val summary = result?.summary.orEmpty()
        // `tokensFreed` mirrors `tokensBefore`, which is what `onCompactionEntry`
        // stores from the persisted entry, so live and replayed rows agree.
        val tokens = result?.tokensBefore
        val firstKept = result?.firstKeptEntryId
        // F18: what the summarization call cost. pi prints it as a notice after a
        // compacted session; the marker carries it here so the number survives.
        val usage = result?.usage
        if (index < 0) {
            // Reconnected mid-compaction: synthesise the finished marker.
            return append(
                CompactionMarker(
                    key = nextKey("compaction-done"),
                    ts = now(),
                    summary = summary,
                    tokensFreed = tokens,
                    firstKeptEntryId = firstKept,
                    status = status,
                    errorMessage = event.errorMessage,
                    reason = event.reason,
                    usage = usage,
                ),
            )
        }
        val current = items[index] as CompactionMarker
        items[index] = current.copy(
            summary = summary.ifEmpty { current.summary },
            tokensFreed = tokens ?: current.tokensFreed,
            firstKeptEntryId = firstKept ?: current.firstKeptEntryId,
            status = status,
            errorMessage = event.errorMessage,
            usage = usage ?: current.usage,
        )
        if (status != CompactionMarker.Status.Running) runningCompactionIndex = null
        return TranscriptChange.Updated(index)
    }

    // ----------------------------------------------------------- entry seeding

    /**
     * Project one persisted pi entry (a JSONL record from the session file, or
     * the same object carried by a `get_entries` response) onto the stream.
     *
     * Entry types that are not conversation content — `label`, `session_info`,
     * the `session` header and anything newer than this build — are inert rather
     * than fatal. A `custom` entry is extension state and is inert here too: see
     * the `custom` arm below.
     */
    fun onEntry(entry: JsonObject): TranscriptChange {
        val type = entry.str("type").orEmpty()
        val entryId = entry.str("id")
        val ts = entry.timestamp(now())
        val separator = maybeDaySeparator(ts)
        val change = when (type) {
            "message" -> entry.obj("message")?.let { onHistoryMessage(it, entryId, ts) }
                ?: TranscriptChange.None

            // `model_change` is the persisted entry type. There is no
            // `model_select` entry (session-manager.ts) and no `model_select`
            // event on RPC stdout either — `_emitModelSelect` calls
            // `_extensionRunner.emit(...)`, never `_emit`/`subscribe`
            // (`core/agent-session.ts:1658-1670`). A record with that type is
            // therefore inert here; the app's live model indicator comes from the
            // `get_state` poll after `agent_settled`, and the row below is the
            // app's own (pi's TUI draws nothing for `model_change`:
            // `sessionEntryToContextMessages` returns `[]` for it,
            // `core/session-manager.ts:383-408`).
            "model_change" -> onModelEntry(entry, entryId, ts)

            "thinking_level_change" -> {
                val level = entry.str("thinkingLevel") ?: entry.str("level")
                if (!level.isNullOrBlank()) thinkingLevel = level
                TranscriptChange.None
            }

            "compaction" -> onCompactionEntry(entry, entryId, ts)
            "branch_summary" -> onBranchEntry(entry, entryId, ts)

            // `custom_message` is pi's name; `hook_message` is an alias accepted
            // for the same shape.
            "custom_message", "hook_message" -> onHookEntry(entry, entryId, ts)

            // An extension's own persisted state (`{ type, customType, data }`,
            // core/session-manager.ts:104-108). pi draws it only through the renderer the
            // extension registered with `registerEntryRenderer(customType, …)` and adds
            // nothing when there is none (`interactive-mode.js addCustomEntryToChat`).
            // The reducer keeps every entry as an [ExtensionEntry]; the chat screen shows
            // only those whose type the host says has a renderer (`render.entry`), so the
            // "JSON noise under every tool card" the old projection caused stays gone.
            "custom" -> entry.str("customType")?.let {
                append(ExtensionEntry(key = keyFor(entryId, "entry"), ts = ts, customType = it, data = entry["data"]))
            } ?: TranscriptChange.None

            // F26: there is deliberately **no** `skill` / `skill_invocation` case
            // here. pi has neither an entry type nor an event with those names —
            // the persisted union in the pinned engine is exactly message,
            // thinking_level_change, model_change, usage, compaction,
            // branch_summary, custom, custom_message, context_edit, label and
            // session_info (`core/session-manager.ts:183-194`, 1.1.0) —
            // because `_expandSkillCommand` rewrites the user message itself
            // (`core/agent-session.ts`). The real projection is the `<skill …>`
            // split in [projectUser] from that user message, which is reachable
            // from a live `message` entry and from history. The aliases that used
            // to live here were reachable only by hand-feeding a `JsonObject`.
            //
            // `usage` (new in 0.86.1, `UsageEntry` at `core/session-manager.ts:77`)
            // is in the union and is deliberately **not** projected: pi appends one
            // per cache-warming refresh (`core/agent-session.ts:403` wires the
            // warmer's `onWarmed` to `entry_appended`), and its own converter
            // returns `[]` for it (`sessionEntryToContextMessages`,
            // `core/session-manager.ts:405-432`), so the entry is not part of the
            // conversation context. The TUI alone draws it as a dim "cache warmed"
            // row, and only when `showCacheMissNotices` is on
            // (`modes/interactive/interactive-mode.ts:3284-3295` live and
            // `:3880`/`:3892` on replay); RPC mode carries the entry but no
            // rendering, so a `TranscriptChange.None` here is the same projection
            // pi's context builder makes.
            //
            // **What showing that row would take (0.86.1 gap, not yet closed).**
            // pi's sentence is `Cache warmed[ (note)]: $<cost>`
            // (`core/cache-warmer.ts:433-437`, with `cost` = `usage.cost.total`), and
            // it is drawn only while `showCacheMissNotices` is on
            // (`interactive-mode.ts:3893` starts `addCacheWarmingUsage` with that
            // check). This reducer is pure and has no settings, and the app's own
            // gate (`prefs.showCacheMissNotices`, `PiSessionViewModel.kt:452` read at
            // `:1201`, passed as `showBilledCost` from `ChatScreen.kt:2147`) only
            // reaches [CompactionMarker]/[BranchSummary]. Projecting this entry as a
            // [Notice] without a gate on that path would show the row for users who
            // turned the switch **off** — i.e. it would lie — so it is left
            // unprojected until the gate exists. The honest patch is a defaulted
            // gate flag on [Notice] plus one filter where the renderer's item list is
            // built, not an unconditional row here.

            // pi has no `system_prompt` or `error` entry type — the persisted
            // union is exactly message, thinking_level_change, model_change,
            // usage, compaction, branch_summary, custom, custom_message,
            // context_edit, label and session_info
            // (`core/session-manager.ts:183-194`, 1.1.0). `context_edit` (new in
            // 1.1.0) is not projected: it is a **model-context** edit — a
            // `targetId` plus an optional `replacement` — that pi applies when it
            // builds the LLM context (`projectContextEntry`, `core/session-manager.ts:519`),
            // not a conversation row, and nothing here turns one into a row. The
            // system prompt
            // is only reachable through `getSystemPrompt()`, which no RPC command
            // exposes (`rpc-types.ts:20-71`), and a failure arrives as a
            // `stopReason`/delta event, so neither is handled here. (The
            // `system-prompt` item kind was deleted in F22: nothing could ever
            // produce it — pi renders no prompt text at all.)
            else -> TranscriptChange.None
        }
        return if (change == TranscriptChange.None && separator) {
            TranscriptChange.Appended(items.lastIndex)
        } else {
            change
        }
    }

    /**
     * Rebuild the whole stream from pi's persisted entries (the `get_entries`
     * result). Reopening a session therefore produces exactly the same rows as
     * watching it live, and keys are pi's entry ids so scroll position can be
     * restored. Day separators are re-inserted here, which is the only place
     * that knows the full time span.
     */
    fun seedFromHistory(entries: List<JsonObject>): TranscriptChange {
        reset()
        for (entry in entries) {
            maybeDaySeparator(entry.timestamp(now()), force = true)
            onEntry(entry)
        }
        // A rebuilt transcript has no live `agent_start` to zero the accumulator, so
        // this turn's usage is recomputed from pi's own records: every assistant
        // message **after the last user entry**. Same definition as the live path,
        // same "final usage per message" rule — the entries carry the usage pi
        // settled on (`SessionEntries`' assistant rows parse the same field).
        turnUsage = turnUsageOf(entries)
        // A separator with nothing after it is noise (e.g. an empty session).
        while (items.isNotEmpty() && items.last() is DateSeparator) {
            items.removeAt(items.lastIndex)
        }
        return if (items.isEmpty()) TranscriptChange.None else TranscriptChange.Appended(items.lastIndex)
    }

    /**
     * Losslessly prepend an older history page ahead of the existing transcript rows — without
     * wiping newer messages or interrupting an in-flight streaming turn at the tail.
     *
     * Projects [olderEntries] in an isolated reducer, deduplicates keys, reconciles the boundary
     * [DateSeparator] when the older page and existing head fall on the same calendar day, shifts
     * all live index maps by the exact head delta, and leaves tail streaming state untouched.
     *
     * @return net number of items inserted at the head (0 if nothing was added).
     */
    fun prependOlderHistory(olderEntries: List<JsonObject>): Int {
        if (olderEntries.isEmpty()) return 0
        val older = TranscriptReducer(messageDeltaThrottleMs = 0L, now = now).also {
            it.seedFromHistory(olderEntries)
        }
        return prependPrepared(older)
    }

    /**
     * Merges a pre-projected [older] reducer ahead of [items]. Separating projection from adoption
     * allows callers (`PiEngineSession.prependHistory`) to fold JSON on `Dispatchers.Default` and
     * only hold `transcriptLock` for the O(n) list prepend + index shift.
     */
    fun prependPrepared(older: TranscriptReducer): Int {
        if (older.items.isEmpty()) return 0
        val existingKeys = items.mapTo(HashSet(items.size)) { it.key }
        val toInsert = ArrayList<TranscriptItem>(older.items.size)
        for (raw in older.items) {
            when {
                raw is DateSeparator -> {
                    val safeKey = if (raw.key in existingKeys) nextKey("date") else raw.key
                    existingKeys += safeKey
                    toInsert += if (safeKey == raw.key) raw else raw.copy(key = safeKey)
                }
                raw.key !in existingKeys -> {
                    existingKeys += raw.key
                    toInsert += raw
                }
            }
        }
        while (toInsert.isNotEmpty() && toInsert.last() is DateSeparator) {
            toInsert.removeAt(toInsert.lastIndex)
        }
        if (toInsert.isEmpty()) return 0

        // Reconcile boundary DateSeparator: if the head of existing items is a DateSeparator on the
        // same calendar day as the tail of the newly prepended page, drop the redundant separator.
        val dropExistingHeadSep = items.firstOrNull() is DateSeparator &&
            epochDay(items.first().ts) == epochDay(toInsert.last().ts)
        if (dropExistingHeadSep) {
            items.removeAt(0)
        }
        val delta = toInsert.size - if (dropExistingHeadSep) 1 else 0

        items.addAll(0, toInsert)
        shiftIndices(delta)

        // Populate tool/diff lookup maps for older items without overwriting live tail entries.
        for ((index, item) in toInsert.withIndex()) {
            when (item) {
                is ToolCall -> if (item.toolCallId.isNotEmpty() && item.toolCallId !in toolIndexByCallId) {
                    toolIndexByCallId[item.toolCallId] = index
                }
                is ToolDiff -> {
                    val callId = item.toolCallId
                    if (!callId.isNullOrEmpty() && callId !in diffIndexByCallId) {
                        diffIndexByCallId[callId] = index
                    }
                }
                else -> Unit
            }
        }
        if (currentDay == null) {
            currentDay = epochDay(items.last().ts)
        }
        return delta
    }

    private fun shiftIndices(delta: Int) {
        if (delta == 0) return
        fun shiftMap(map: MutableMap<*, Int>) {
            @Suppress("UNCHECKED_CAST")
            val typed = map as MutableMap<Any?, Int>
            for (k in typed.keys.toList()) {
                val old = typed[k] ?: continue
                typed[k] = old + delta
            }
        }
        shiftMap(toolIndexByCallId)
        shiftMap(diffIndexByCallId)
        shiftMap(textIndexByContentIndex)
        shiftMap(thinkingIndexByContentIndex)
        shiftMap(settledThinkingIndexByContentIndex)
        runningCompactionIndex = runningCompactionIndex?.let { it + delta }
        summarizationNoticeIndex = summarizationNoticeIndex?.let { it + delta }
        suppressedToolUpdate = suppressedToolUpdate?.let { it + delta }
        if (suppressedMessageIndices.isNotEmpty()) {
            val shifted = suppressedMessageIndices.map { it + delta }
            suppressedMessageIndices.clear()
            suppressedMessageIndices.addAll(shifted)
        }
        if (pendingUserEchoes.isNotEmpty()) {
            val shifted = pendingUserEchoes.map { it.copy(start = it.start + delta) }
            pendingUserEchoes.clear()
            pendingUserEchoes.addAll(shifted)
        }
    }

    /** [turnUsage] over a session log: assistant messages after the last user entry. */
    private fun turnUsageOf(entries: List<JsonObject>): TokenUsage? {
        val lastUser = entries.indexOfLast { entry ->
            entry.str("type") == "message" &&
                entry.obj("message")?.str("role")?.lowercase() == "user"
        }
        var total: TokenUsage? = null
        for (index in (lastUser + 1) until entries.size) {
            val entry = entries[index]
            if (entry.str("type") != "message") continue
            val message = entry.obj("message") ?: continue
            if (message.str("role")?.lowercase() != "assistant") continue
            val usage = message.obj("usage")?.let(PiEvents::parseUsage) ?: continue
            total = addUsage(total, usage)
        }
        return total
    }

    private fun onHistoryMessage(
        message: JsonObject,
        entryId: String?,
        ts: Long,
    ): TranscriptChange {
        // One entry can carry several blocks (thinking + text + tool calls), so
        // keys hang off pi's entry id: `a1`, `a1-1`, `a1-2`. Tool cards keep the
        // tool call id, which is already stable in pi's own records.
        var blockSeq = 0
        val blockKey: (String) -> String = { prefix ->
            if (entryId == null) {
                nextKey(prefix)
            } else if (blockSeq == 0) {
                blockSeq++
                entryId
            } else {
                entryId + "-" + blockSeq++
            }
        }

        return when (message.str("role")?.lowercase()) {
            "user" -> {
                // Images have their own block, so the text is text blocks only.
                val text = userText(message["content"]).ifEmpty {
                    message.str("text").orEmpty()
                }
                projectUser(text, imageBlocks(message["content"]), ts, blockKey)
            }

            "assistant" -> onHistoryAssistant(message, entryId, ts, blockKey)

            "toolresult", "tool_result", "tool" -> {
                val callId = message.str("toolCallId")
                    ?: message.str("tool_call_id")
                    ?: message.str("id")
                    ?: return TranscriptChange.None
                finalizeTool(
                    callId = callId,
                    toolName = message.str("toolName") ?: message.str("name"),
                    output = contentText(message["content"]) ?: message.str("text"),
                    isError = message.bool("isError") ?: message.bool("is_error") ?: false,
                    details = message["details"],
                    ts = ts,
                    // Reload must not lose what the live path keeps (F16).
                    images = imageBlocks(message["content"]),
                    // pi 1.1.0 把执行耗时写进了 `toolResult` 消息本身
                    // （`pi-agent-core` 的 `createToolResultMessage`），所以重开会话后
                    // 卡上的读数和实时时是同一个数，而不是重算的墙钟。旧会话没有这个键，
                    // 那时 `elapsedMs` 回落墙钟 —— 与 1.0.3 时代的行为一致。
                    durationMs = message.long("durationMs"),
                )
            }

            else -> TranscriptChange.None
        }
    }

    private fun onHistoryAssistant(
        message: JsonObject,
        entryId: String?,
        ts: Long,
        blockKey: (String) -> String,
    ): TranscriptChange {
        var change: TranscriptChange = TranscriptChange.None
        val blocks = message["content"] as? JsonArray
        if (blocks == null) {
            val text = contentText(message["content"]) ?: message.str("text")
            if (!text.isNullOrEmpty()) {
                change = append(AssistantText(key = blockKey("assistant"), ts = ts, text = text))
            }
        } else {
            for (block in blocks) {
                val obj = block as? JsonObject ?: continue
                change = when (obj.str("type")) {
                    "text" -> obj.str("text")?.takeIf { it.isNotEmpty() }
                        ?.let { append(AssistantText(key = blockKey("assistant"), ts = ts, text = it)) }
                        ?: change

                    "thinking", "reasoning" -> {
                        val text = obj.str("thinking") ?: obj.str("text")
                        if (text.isNullOrEmpty()) {
                            change
                        } else {
                            append(
                                ThinkingBlock(
                                    key = blockKey("thinking"),
                                    ts = ts,
                                    text = text,
                                    streaming = false,
                                    level = thinkingLevel,
                                ),
                            )
                        }
                    }

                    "toolcall", "toolCall", "tool_call", "tool_use" -> {
                        val callId = obj.str("id") ?: obj.str("toolCallId") ?: nextKey("toolcall")
                        val name = obj.str("name") ?: obj.str("toolName").orEmpty()
                        val args = obj["arguments"] as? JsonObject
                            ?: obj["args"] as? JsonObject
                            ?: obj["input"] as? JsonObject
                        if (toolIndexByCallId.containsKey(callId)) {
                            change
                        } else {
                            toolIndexByCallId[callId] = items.size
                            append(
                                ToolCall(
                                    key = callId,
                                    ts = ts,
                                    toolCallId = callId,
                                    toolName = name,
                                    args = args,
                                    status = ToolStatus.Pending,
                                ),
                            )
                        }
                    }

                    else -> change
                }
            }
        }
        // Some pi versions keep reasoning outside `content`.
        val reasoning = message.str("reasoning") ?: message.str("thinking")
        if (!reasoning.isNullOrEmpty()) {
            change = append(
                ThinkingBlock(
                    key = blockKey("thinking"),
                    ts = ts,
                    text = reasoning,
                    streaming = false,
                    level = thinkingLevel,
                ),
            )
        }
        // A persisted assistant entry keeps the whole assistant message including
        // `stopReason`/`errorMessage` (`packages/ai/src/types.ts:440,443`; the
        // session file stores `SessionMessageEntry.message` verbatim, and
        // `core/session-manager.ts:386-394` hands that same object back as an
        // `AgentMessage` on replay). So a turn that aborted, errored or was cut
        // off by the token limit is decided here exactly as pi decides it on
        // replay: `interactive-mode.ts:3735-3746` closes every tool component the
        // aborted assistant message opened, and `assistant-message.ts:180-199`
        // prints the truncation / abort / error line under the partial content.
        //
        // `hasToolCalls` is the same predicate on the same array pi reads
        // (`assistant-message.ts:180`), and `failTurn` applies the same two
        // conditions as the live path. Without this branch the live stream and a
        // reopened session disagree: the live `message_end` path already reports
        // the failure (see [failTurn]), and the replay path silently produced a
        // clean-looking transcript — F2/F3's root cause.
        val stopReason = message.str("stopReason")?.lowercase()
        if (stopReason in TURN_FAILURE_REASONS) {
            val errorMessage = message.str("errorMessage")
            return failTurn(stopReason, errorMessage, hasToolCallBlock(message["content"]), key = failureKey(entryId))
        }
        return change
    }

    private fun onModelEntry(entry: JsonObject, entryId: String?, ts: Long): TranscriptChange {
        val nested = entry.obj("model")
        val provider = entry.str("provider") ?: nested?.str("provider")
        val modelId = entry.str("modelId")
            ?: entry.str("model")
            ?: nested?.str("id")
            ?: nested?.str("modelId")
        if (provider.isNullOrBlank() && modelId.isNullOrBlank()) return TranscriptChange.None
        return append(
            ModelChange(
                key = keyFor(entryId, "model"),
                ts = ts,
                provider = provider,
                modelId = modelId.orEmpty(),
            ),
        )
    }

    private fun onCompactionEntry(entry: JsonObject, entryId: String?, ts: Long): TranscriptChange {
        val summary = entry.str("summary")
            ?: entry.str("text")
            ?: contentText(entry["content"]).orEmpty()
        val tokens = entry.long("tokensFreed")
            ?: entry.long("tokensBefore")
            ?: entry.long("tokens")
        val firstKept = entry.str("firstKeptEntryId")
        // The persisted entry carries the summarization usage too, so a replayed
        // session shows the same cost as the live one (F18).
        val usage = entry.obj("usage")?.let(PiEvents::parseUsage)
        val index = runningCompactionIndex?.takeIf { items.getOrNull(it) is CompactionMarker }
            ?: items.indexOfLast { it is CompactionMarker && it.status == CompactionMarker.Status.Running }
        if (index >= 0) {
            val current = items[index] as CompactionMarker
            items[index] = current.copy(
                summary = summary.ifEmpty { current.summary },
                tokensFreed = tokens ?: current.tokensFreed,
                firstKeptEntryId = firstKept ?: current.firstKeptEntryId,
                status = CompactionMarker.Status.Done,
                errorMessage = null,
                usage = usage ?: current.usage,
            )
            runningCompactionIndex = null
            return TranscriptChange.Updated(index)
        }
        return append(
            CompactionMarker(
                key = keyFor(entryId, "compaction"),
                ts = ts,
                summary = summary,
                tokensFreed = tokens,
                firstKeptEntryId = firstKept,
                status = CompactionMarker.Status.Done,
                usage = usage,
            ),
        )
    }

    private fun onBranchEntry(entry: JsonObject, entryId: String?, ts: Long): TranscriptChange {
        val summary = entry.str("summary") ?: contentText(entry["content"]).orEmpty()
        val branchId = entry.str("branchId") ?: entry.str("fromId") ?: entry.str("parentId")
        if (summary.isEmpty() && branchId == null) return TranscriptChange.None
        return append(
            BranchSummary(
                key = keyFor(entryId, "branch"),
                ts = ts,
                summary = summary,
                branchId = branchId,
                // F18: the persisted entry carries what the summarization call
                // cost (`core/session-manager.ts` `BranchSummaryEntry.usage`), and
                // `SessionEntries.kt` already parses it for the tree screen — this
                // is the same figure reaching the transcript, live and on replay.
                usage = entry.obj("usage")?.let(PiEvents::parseUsage),
            ),
        )
    }

    private fun onHookEntry(entry: JsonObject, entryId: String?, ts: Long): TranscriptChange {
        // `display: false` marks a custom message pi keeps in context but hides
        // from the transcript.
        if (entry.bool("display") == false) return TranscriptChange.None
        val customType = entry.str("customType")
            ?: entry.str("custom_type")
            ?: entry.str("name")
            ?: "extension"
        val text = entry.str("content")
            ?: contentText(entry["content"])
            ?: entry.str("text")
            ?: entry.str("markdown")
            ?: ""
        if (customType.isBlank() && text.isEmpty()) return TranscriptChange.None
        return append(
            HookMessage(
                key = keyFor(entryId, "hook"),
                ts = ts,
                customType = customType,
                markdown = text,
                details = entry["details"],
            ),
        )
    }

    /**
     * Text blocks of a pi content array. Unlike [contentText] this drops the
     * `[image]` marker, because the images are rendered by their own block.
     *
     * Image blocks themselves come from the shared `imageBlocks` in `Events.kt`,
     * so the live `tool_execution_end` path and history replay use one parser.
     */
    private fun userText(element: JsonElement?): String {
        val array = element as? JsonArray ?: return contentText(element).orEmpty()
        return array.mapNotNull { block ->
            val obj = block as? JsonObject ?: return@mapNotNull null
            if (obj.str("type") == "text") obj.str("text") else null
        }.joinToString("")
    }

    /**
     * Emit the rows for a user message: a [SkillInvocation] card plus the
     * trailing user text when pi expanded `/skill:name`, otherwise one
     * [UserMessage].
     *
     * pi keeps no `skill` entry — `_expandSkillCommand` rewrites the user
     * message itself (`core/agent-session.ts`) and its TUI splits the text back
     * out with `parseSkillBlock` (`modes/interactive/interactive-mode.ts`).
     * Replaying history without the same split leaves the literal `<skill …>`
     * wrapper and the whole SKILL.md body in the user's bubble, and makes the
     * skill card unreachable.
     */
    private fun projectUser(
        text: String,
        images: List<PiImage>,
        ts: Long,
        key: (String) -> String,
    ): TranscriptChange {
        val skill = parsePiSkillBlock(text)
        if (skill == null) {
            if (text.isEmpty() && images.isEmpty()) return TranscriptChange.None
            return append(UserMessage(key = key("user"), ts = ts, text = text, images = images))
        }
        var change = append(
            SkillInvocation(
                key = key("skill"),
                ts = ts,
                skillName = skill.name,
                body = skill.content,
            ),
        )
        skill.userMessage?.let {
            change = append(UserMessage(key = key("user"), ts = ts, text = it, images = images))
        }
        return change
    }

    // ------------------------------------------------------- public single-row

    /** Append a [HookMessage] block (an extension-injected custom message). */
    fun onHookMessage(
        customType: String,
        text: String,
        entryId: String? = null,
        details: JsonElement? = null,
    ): TranscriptChange {
        if (customType.isBlank() && text.isEmpty()) return TranscriptChange.None
        return append(
            HookMessage(
                key = keyFor(entryId, "hook"),
                ts = now(),
                customType = customType,
                markdown = text,
                details = details,
            ),
        )
    }

    // ------------------------------------------------------------------ helpers

    /**
     * A turn is over: pi has stopped working, so [streaming] may now go false.
     *
     * Only `agent_end` and `agent_settled` come here. `message_end` does **not**:
     * one turn is many messages, and a turn with tool calls ends a message before
     * every tool call it asked for.
     */
    private fun endTurn(): TranscriptChange = finishStreaming(endsTurn = true)

    /**
     * Close the current assistant message's rows.
     *
     * @param endsTurn whether the *turn* is over as well as the message. This used
     *   to be one function that always cleared [streaming], which made the flag mean
     *   "a message is arriving right now" instead of pi's own meaning — "pi is
     *   working on this turn". With tool calls in a turn the two differ several
     *   times a second (`agent_start` → true, assistant text → true, `message_end` →
     *   false, a tool runs with the flag false, the tool's result message → true
     *   again), and everything downstream of the flag flickered with it: the
     *   composer's send button drew stop/send/stop/send, the AppBar's engine line
     *   fell back to 「就绪」 while a tool was running, and a tap on the 「send」
     *   frame carried no `streamingBehavior` at all — which pi answers with
     *   `Agent is already processing. Specify streamingBehavior …`
     *   (`core/agent-session.ts:1219-1223`).
     *
     *   The **rest** of this function is per-message and must keep running on every
     *   `message_end`: the content-block numbering restarts with the next assistant
     *   message (F8), and the throttled tail has to be published here or a chunk
     *   that arrived inside the 200 ms window could stay hidden for as long as the
     *   tool is silent.
     */
    private fun finishStreaming(endsTurn: Boolean): TranscriptChange {
        if (endsTurn) streaming = false
        // Flush any throttled assistant text/thinking tail BEFORE clearing content-index maps.
        val flushedMessage = flushMessageDeltas(clearBuilders = true)
        // Content-block numbering restarts with the next assistant message.
        textIndexByContentIndex.clear()
        thinkingIndexByContentIndex.clear()
        thinkingStartedAtByContentIndex.clear()
        settledThinkingIndexByContentIndex.clear()
        // F8: the tail of a throttled burst must not be lost. Every end-of-message
        // event comes through here (`message_end`, `agent_end`, `agent_settled`),
        // so the row the throttle was still holding is reported now — otherwise a
        // chunk that arrived inside the 200 ms window could stay unpublished for
        // as long as the tool is silent.
        // The row the throttle was holding is materialised here, not just reported: the
        // engine publishes whatever this returns, and a published row must be current
        // ([pendingToolOutput]).
        val flushed = suppressedToolUpdate?.takeIf { items.getOrNull(it) is ToolCall }
        suppressedToolUpdate = null
        flushToolOutputs()
        var touched = -1
        val ts = now()
        for (i in items.indices) {
            when (val item = items[i]) {
                is AssistantText -> if (item.streaming) {
                    items[i] = item.copy(streaming = false); touched = i
                }

                is ThinkingBlock -> if (item.streaming) {
                    items[i] = item.copy(
                        streaming = false,
                        elapsedMs = item.elapsedMs ?: (ts - item.ts).coerceAtLeast(0),
                    )
                    touched = i
                }

                else -> Unit
            }
        }
        return when {
            touched >= 0 -> TranscriptChange.Updated(touched)
            flushedMessage >= 0 -> TranscriptChange.Updated(flushedMessage)
            flushed != null -> TranscriptChange.Updated(flushed)
            else -> TranscriptChange.None
        }
    }

    private fun append(item: TranscriptItem): TranscriptChange {
        items += item
        return TranscriptChange.Appended(items.lastIndex)
    }

    /**
     * Insert a day boundary before [ts] when the stream's last block is from an
     * earlier day. [force] is used by history seeding, where the leading
     * separator is wanted even though the stream is still empty.
     */
    private fun maybeDaySeparator(ts: Long, force: Boolean = false): Boolean {
        val day = epochDay(ts)
        if (currentDay == day) return false
        if (currentDay == null && !force) {
            currentDay = day
            return false
        }
        items += DateSeparator(key = nextKey("date"), ts = ts, label = dayLabel(ts, now()))
        currentDay = day
        return true
    }

    /** Drop everything (new session, or a different session was opened). */
    fun reset() {
        items.clear()
        lastExtensionStatusKey = null
        toolIndexByCallId.clear()
        diffIndexByCallId.clear()
        runningCompactionIndex = null
        summarizationNoticeIndex = null
        textIndexByContentIndex.clear()
        thinkingIndexByContentIndex.clear()
        thinkingStartedAtByContentIndex.clear()
        settledThinkingIndexByContentIndex.clear()
        pendingTextBuilders.clear()
        pendingThinkingBuilders.clear()
        lastTextPublishAt.clear()
        lastThinkingPublishAt.clear()
        suppressedMessageIndices.clear()
        lastToolPublishAt.clear()
        suppressedToolUpdate = null
        pendingToolOutput.clear()
        lastUsage = null
        turnUsage = null
        currentDay = null
        streaming = false
        // A rebuild from `get_entries` renders every user row from the persisted
        // entry, so any optimistic row from the previous stream is already
        // represented and must not be re-matched against a future event.
        pendingUserEchoes.clear()
    }

    /**
     * Retract unconfirmed trailing optimistic user rows when the host rejects a prompt before
     * accepting it, so no ghost bubble stays in the chat. Only removes rows strictly at the
     * tail of [items] so earlier indices (tool/diff maps) can never shift.
     */
    private fun retractRejectedEchoes(): TranscriptChange {
        var firstRemoved: Int? = null
        while (pendingUserEchoes.isNotEmpty()) {
            val echo = pendingUserEchoes.removeLast()
            if (echo.start + echo.count == items.size && echo.start >= 0) {
                repeat(echo.count) { items.removeAt(echo.start) }
                var removedIdx = echo.start
                if (echo.addedDaySeparator && items.lastOrNull() is DateSeparator) {
                    items.removeAt(items.lastIndex)
                    removedIdx = items.size
                }
                firstRemoved = firstRemoved?.let { minOf(it, removedIdx) } ?: removedIdx
            }
        }
        if (firstRemoved != null) {
            currentDay = items.lastOrNull()?.let { epochDay(it.ts) }
            return TranscriptChange.RemovedFrom(firstRemoved)
        }
        return TranscriptChange.None
    }

    /**
     * One optimistic user row (or row group) awaiting pi's confirming
     * `message_end`: the text that was echoed, and where its projection landed.
     */
    private data class PendingUserEcho(
        val text: String,
        val start: Int,
        val count: Int,
        val imageCount: Int = 0,
        val addedDaySeparator: Boolean = false,
    )

    private companion object {

        /**
         * The RPC commands the app echoes locally ([onUserPrompt]) and therefore
         * waits for pi to confirm with a `message_end`. A `success:false`
         * response for one of them means pi refused the send before accepting it,
         * so no confirmation will arrive and the echo has to be dropped
         * (`docs/rpc.md`: "`success: false` means the prompt was rejected before
         * acceptance").
         */
        val ECHOED_COMMANDS = setOf(
            "prompt",
            "steer",
            "follow_up",
            "session.prompt",
            "session.steer",
            "session.followUp",
            "chat.send",
        )
        /**
         * Entry-shaped events that a newer pi may emit directly on stdout. They
         * are projectable through [onEntry]; everything else unknown is inert.
         *
         * Only **real** pi entry types belong here — this is the list's whole
         * point, because a name that pi cannot emit makes an unknown event look
         * projectable and lets a hand-fed record masquerade as wire data. The
         * persisted union in the pinned engine is `core/session-manager.ts:183-194`
         * (1.1.0): message, thinking_level_change, model_change, usage, compaction,
         * branch_summary, custom, custom_message, context_edit, label, session_info.
         * `context_edit` is in that union and is not listed below: this reducer does
         * not project it (it edits the model context, not the transcript), and pi
         * does not push a bare entry type on stdout — listing it would only let a
         * hand-fed record look projectable. So `model_select`,
         * `system_prompt` and `error` are absent (the first is extension-only,
         * the other two are not entry types), and F26 removed the former
         * `skill`/`skill_invocation` aliases for the same reason: pi has no such
         * entry, it rewrites the user message instead (`core/agent-session.ts`).
         * `custom` is in the union and is projectable. `hook_message` is the one
         * deliberate extra: it is the alias [onEntry] accepts for
         * `custom_message`'s shape, kept so an app-side or older record still
         * lands.
         */
        val ENTRY_EVENT_TYPES = setOf(
            "model_change",
            "thinking_level_change",
            "compaction",
            "branch_summary",
            "custom",
            "custom_message",
            "hook_message",
        )

        /**
         * Event names this build knows and that pi deliberately never writes to RPC
         * stdout, so the `PiEvent.Unknown` arm of [onEvent] must not report them as
         * "an event newer than this build".
         *
         * `model_select` is the only one today, and the proof is a call site:
         * `AgentSession._emitModelSelect` hands the event to
         * `this._extensionRunner.emit(...)` and never to `_emit`/`subscribe`
         * (`core/agent-session.ts:1658-1670`), while `RpcMode` prints only what
         * `session.subscribe(...)` delivers (`modes/rpc/rpc-mode.ts:355-360`). So a
         * `model_select` record is hand-fed or app-synthesised, never evidence of a
         * newer pi — and the notice's "升级 App 后可能可见" would be false for it.
         * The app learns about a model switch by polling `get_state` after
         * `agent_settled` instead.
         *
         * Extend this set only with the same kind of proof (a pi call site showing
         * the name cannot be emitted) — never to silence an unknown-kind notice that
         * is doing its job.
         */
        val NON_WIRE_EVENT_TYPES = setOf("model_select")
    }
}
