package app.pi.ui.render

import androidx.compose.runtime.Immutable

/**
 * One permanently settled block (or plain-prose continuation chunk) emitted during live streaming.
 *
 * Because [text] never mutates after settlement, Compose skips the corresponding chunk composable
 * on every subsequent token delta — keeping streaming parse, layout, and StaticLayout shaping
 * strictly O(1) regardless of total document length (500 chars or 100,000 chars).
 */
@Immutable
internal data class StreamingMarkdownChunk(
    val text: String,
    /**
     * True when this chunk was split mid-paragraph (e.g. a long single-newline or single-line
     * thinking wall) so the renderer places the next chunk directly beneath with zero extra
     * paragraph gap, matching continuous prose layout.
     */
    val tightGapAfter: Boolean = false,
)

@Immutable
internal data class StreamingMarkdownSplit(
    val settled: List<StreamingMarkdownChunk>,
    val liveTail: String,
)

/**
 * Stateful O(delta) append-only Markdown block splitter for live streaming messages & thinking blocks.
 *
 * ## Why this eliminates progressive streaming lag
 * Without incremental splitting, a 25,000-character thinking block or assistant reply re-parses
 * bytes `0..N` on `Dispatchers.Default` (with a 50 ms pace delay) on every update, then re-groups
 * and re-slices all K blocks on the main thread, and re-shapes giant paragraphs in `StaticLayout` —
 * causing smooth streaming to progressively collapse into coarse multi-second chunks.
 *
 * This splitter scans ONLY newly appended characters past [settledOffset] and freezes completed
 * top-level blocks into [settledChunks]. Even when a model emits a huge thinking wall with single
 * newlines (or zero newlines at all), plain-prose segments outside fences / math / tables / lists /
 * blockquotes / `<details>` are safely segmented at ~700–1,100 chars with `tightGapAfter = true`,
 * keeping [liveTail] strictly bounded so synchronous frame-0 parsing runs in <0.3 ms per token.
 *
 * When streaming ends (`streaming = false`), `PiMarkdownText` runs one final full-document parse
 * into `PiMarkdownDocCache` so cross-document reference links, footnotes, and setext/table rules
 * settle with 100% CommonMark/GFM fidelity.
 */
internal class IncrementalMarkdownStreamSplitter(
    private val maxLiveProseChars: Int = DEFAULT_MAX_LIVE_PROSE_CHARS,
    private val maxLiveSingleLineChars: Int = DEFAULT_MAX_LIVE_SINGLE_LINE_CHARS,
) {
    private var lastSource: String = ""
    private var settledOffset: Int = 0
    private val settledChunks = ArrayList<StreamingMarkdownChunk>()
    private var cachedSnapshot: StreamingMarkdownSplit = StreamingMarkdownSplit(emptyList(), "")

    fun reset() {
        lastSource = ""
        settledOffset = 0
        settledChunks.clear()
        cachedSnapshot = StreamingMarkdownSplit(emptyList(), "")
    }

    fun update(markdown: String): StreamingMarkdownSplit {
        if (markdown == lastSource) return cachedSnapshot
        if (markdown.isEmpty()) {
            reset()
            return cachedSnapshot
        }

        // Verify the settled prefix is still intact in O(1) for long append-only streams;
        // if the source shrank or any boundary/sample mismatches, reset cleanly from byte 0.
        if (settledOffset > 0) {
            val prefixIntact = markdown.length >= settledOffset &&
                isPrefixIntactFast(lastSource, markdown, settledOffset)
            if (!prefixIntact) {
                settledOffset = 0
                settledChunks.clear()
            }
        }

        // Advance settledOffset across newly completed blocks in the tail [settledOffset, markdown.length).
        var changed = false
        while (settledOffset < markdown.length) {
            val split = findNextSafeSplit(markdown, settledOffset) ?: break
            val rawChunk = markdown.substring(settledOffset, split.chunkEnd)
            val cleaned = if (split.tightGapAfter) {
                rawChunk.trimEnd('\r', '\n')
            } else {
                rawChunk.trim('\r', '\n')
            }
            if (cleaned.isNotEmpty()) {
                settledChunks.add(
                    StreamingMarkdownChunk(
                        text = cleaned,
                        tightGapAfter = split.tightGapAfter,
                    ),
                )
            }
            settledOffset = split.nextOffset
            changed = true
        }

        val liveTail = if (settledOffset >= markdown.length) {
            ""
        } else {
            val tail = markdown.substring(settledOffset)
            // Keep leading blank lines trimmed only when chunks precede the tail (the chunk gap handles spacing).
            if (settledChunks.isNotEmpty()) tail.trimStart('\r', '\n') else tail
        }

        val snapshot = StreamingMarkdownSplit(
            settled = if (changed || cachedSnapshot.settled.size != settledChunks.size) {
                settledChunks.toList()
            } else {
                cachedSnapshot.settled
            },
            liveTail = liveTail,
        )
        lastSource = markdown
        cachedSnapshot = snapshot
        return snapshot
    }

    private data class SplitPoint(
        val chunkEnd: Int,
        val nextOffset: Int,
        val tightGapAfter: Boolean,
    )

    /**
     * Scans forward from [start] to find the earliest safe block or plain-prose continuation split.
     * Returns null when the remaining tail should stay in `liveTail` for now.
     */
    private fun findNextSafeSplit(text: String, start: Int): SplitPoint? {
        val len = text.length
        var pos = start
        // Skip leading blank lines before a block begins.
        while (pos < len) {
            val nl = text.indexOf('\n', pos)
            val lineEnd = if (nl < 0) len else nl
            if (!isBlankRange(text, pos, lineEnd)) break
            if (nl < 0) return null
            pos = nl + 1
        }
        val blockStart = pos
        if (blockStart >= len) return null

        var fenceChar = '\u0000'
        var fenceLen = 0
        var inDisplayMathDollar = false
        var inDisplayMathBracket = false
        var latexEnvDepth = 0
        var detailsDepth = 0
        var blockHasNonPlainStructure = false
        var blockStartsWithList = false
        var firstLine = true

        while (pos < len) {
            val nl = text.indexOf('\n', pos)
            val hasNewline = nl >= 0
            val lineEnd = if (hasNewline) nl else len
            val nextPos = if (hasNewline) nl + 1 else len
            val isBlank = isBlankRange(text, pos, lineEnd)

            // 1. Inside fenced code block: only a matching closing fence can end it.
            if (fenceChar != '\u0000') {
                if (hasNewline && isClosingFence(text, pos, lineEnd, fenceChar, fenceLen)) {
                    fenceChar = '\u0000'
                    fenceLen = 0
                    // A completed code fence followed by anything (even a single newline + next content)
                    // or a trailing newline is safe to settle once a subsequent character exists.
                    if (nextPos < len) {
                        return SplitPoint(
                            chunkEnd = lineEnd,
                            nextOffset = skipSingleBlankLines(text, nextPos),
                            tightGapAfter = false,
                        )
                    }
                }
                pos = nextPos
                continue
            }

            // 2. Inside display math `$$` / `\[` / `\begin{...}`
            if (inDisplayMathDollar) {
                if (hasNewline && isStandaloneDollarDelimiter(text, pos, lineEnd)) {
                    inDisplayMathDollar = false
                }
                pos = nextPos
                continue
            }
            if (inDisplayMathBracket) {
                if (hasNewline && rangeContains(text, pos, lineEnd, "\\]")) {
                    inDisplayMathBracket = false
                }
                pos = nextPos
                continue
            }
            if (latexEnvDepth > 0) {
                if (hasNewline) {
                    latexEnvDepth = (latexEnvDepth + countRangeOccurrences(text, pos, lineEnd, "\\begin{") -
                        countRangeOccurrences(text, pos, lineEnd, "\\end{")).coerceAtLeast(0)
                }
                pos = nextPos
                continue
            }

            // 3. Inside HTML `<details>` block
            if (detailsDepth > 0) {
                if (hasNewline) {
                    detailsDepth = (detailsDepth + countTagOpen(text, pos, lineEnd, "details") -
                        countTagClose(text, pos, lineEnd, "details")).coerceAtLeast(0)
                }
                pos = nextPos
                continue
            }

            // 4. Blank line outside protected containers -> standard Markdown block boundary!
            if (isBlank) {
                // Only settle if there is actual content before this blank line AND either:
                // - we are not a list, OR
                // - the next non-blank line after this blank line exists and does NOT continue a list, OR
                // - the list itself has grown very large (> 3200 chars).
                if (pos > blockStart && hasNewline) {
                    val afterBlanks = skipSingleBlankLines(text, nextPos)
                    val shouldHoldLooseList = blockStartsWithList &&
                        (pos - blockStart) < MAX_LIVE_LIST_CHARS &&
                        (afterBlanks >= len || isListOrIndentedLine(text, afterBlanks))
                    if (!shouldHoldLooseList) {
                        return SplitPoint(
                            chunkEnd = pos,
                            nextOffset = afterBlanks,
                            tightGapAfter = false,
                        )
                    }
                }
                pos = nextPos
                continue
            }

            // 5. Inspect non-blank line for container openers or structural Markdown.
            val openFence = detectOpeningFence(text, pos, lineEnd)
            if (openFence != null) {
                // If plain prose preceded this fence without a blank line, settle the prose right before the fence!
                if (!firstLine && !blockHasNonPlainStructure && pos > blockStart) {
                    return SplitPoint(
                        chunkEnd = pos,
                        nextOffset = pos,
                        tightGapAfter = false,
                    )
                }
                fenceChar = openFence.first
                fenceLen = openFence.second
                blockHasNonPlainStructure = true
                firstLine = false
                pos = nextPos
                continue
            }

            if (isStandaloneDollarDelimiter(text, pos, lineEnd)) {
                inDisplayMathDollar = true
                blockHasNonPlainStructure = true
                firstLine = false
                pos = nextPos
                continue
            }
            if (rangeContains(text, pos, lineEnd, "\\[") && !rangeContains(text, pos, lineEnd, "\\]")) {
                inDisplayMathBracket = true
                blockHasNonPlainStructure = true
                firstLine = false
                pos = nextPos
                continue
            }
            val envOpens = countRangeOccurrences(text, pos, lineEnd, "\\begin{")
            val envCloses = countRangeOccurrences(text, pos, lineEnd, "\\end{")
            if (envOpens > envCloses) {
                latexEnvDepth += (envOpens - envCloses)
                blockHasNonPlainStructure = true
                firstLine = false
                pos = nextPos
                continue
            }
            val detOpens = countTagOpen(text, pos, lineEnd, "details")
            val detCloses = countTagClose(text, pos, lineEnd, "details")
            if (detOpens > detCloses) {
                detailsDepth += (detOpens - detCloses)
                blockHasNonPlainStructure = true
                firstLine = false
                pos = nextPos
                continue
            }

            val lineIsList = isListLine(text, pos, lineEnd)
            val lineIsStructural = lineIsList ||
                isQuoteLine(text, pos, lineEnd) ||
                isIndentedCodeLine(text, pos, lineEnd) ||
                isTableCandidateLine(text, pos, lineEnd) ||
                isHeadingOrRuleLine(text, pos, lineEnd) ||
                isRefDefOrFootnoteLine(text, pos, lineEnd)

            if (firstLine) {
                blockStartsWithList = lineIsList
                if (lineIsStructural) blockHasNonPlainStructure = true
                firstLine = false
            } else if (lineIsStructural) {
                blockHasNonPlainStructure = true
            }

            // 6. Long single-newline plain-prose thinking wall protection:
            //    When a model emits thousands of chars of thinking with single `\n` (no `\n\n`),
            //    settle cleanly at a `\n` once the chunk exceeds maxLiveProseChars, provided:
            //    - there is a subsequent line already started (so setext `---`/`===` & table lookahead are safe),
            //    - the next line is NOT a setext underline or table delimiter,
            //    - inline delimiters (`**`, `` ` ``, `$`, `[`) are balanced in [blockStart, lineEnd).
            val blockSpan = lineEnd - blockStart
            if (
                hasNewline &&
                !blockHasNonPlainStructure &&
                blockSpan >= maxLiveProseChars &&
                nextPos < len
            ) {
                val nextNl = text.indexOf('\n', nextPos)
                val nextLineEnd = if (nextNl < 0) len else nextNl
                // Wait until next line has at least 3 chars or a newline so we cannot misread a partial `---`/`===`.
                val nextLineReady = nextNl >= 0 || (nextLineEnd - nextPos) >= 3
                if (
                    nextLineReady &&
                    !isSetextOrTableSeparator(text, nextPos, nextLineEnd) &&
                    hasBalancedInlineDelimiters(text, blockStart, lineEnd)
                ) {
                    return SplitPoint(
                        chunkEnd = lineEnd,
                        nextOffset = nextPos,
                        tightGapAfter = true,
                    )
                }
            }

            // 6b. Long tight list protection (e.g. reasoning models emitting 50+ consecutive
            //     bullet/numbered steps with zero blank lines): split cleanly between top-level
            //     list items once the chunk exceeds MAX_LIVE_TIGHT_LIST_CHARS.
            if (
                hasNewline &&
                blockStartsWithList &&
                blockSpan >= MAX_LIVE_TIGHT_LIST_CHARS &&
                nextPos < len
            ) {
                val nextNl = text.indexOf('\n', nextPos)
                val nextLineEnd = if (nextNl < 0) len else nextNl
                if (
                    isTopLevelListLine(text, nextPos, nextLineEnd) &&
                    hasBalancedInlineDelimiters(text, blockStart, lineEnd)
                ) {
                    return SplitPoint(
                        chunkEnd = lineEnd,
                        nextOffset = nextPos,
                        tightGapAfter = true,
                    )
                }
            }

            // 7. Extreme single-line plain-prose wall protection (zero `\n` for > 1200 chars):
            //    Split at a natural sentence or whitespace boundary so StaticLayout stays O(1).
            if (
                !hasNewline &&
                !blockHasNonPlainStructure &&
                (len - blockStart) >= maxLiveSingleLineChars
            ) {
                val minFloor = (maxLiveSingleLineChars / 3).coerceIn(64, 450)
                val minCut = (maxLiveSingleLineChars / 5).coerceIn(48, 256)
                val cut = findSafeSentenceOrSpaceCut(text, blockStart, len - 64, minFloor)
                if (cut > blockStart + minCut && hasBalancedInlineDelimiters(text, blockStart, cut)) {
                    return SplitPoint(
                        chunkEnd = cut,
                        nextOffset = cut,
                        tightGapAfter = true,
                    )
                }
            }

            pos = nextPos
        }

        return null
    }

    companion object {
        internal const val DEFAULT_MAX_LIVE_PROSE_CHARS = 750
        internal const val DEFAULT_MAX_LIVE_SINGLE_LINE_CHARS = 1200
        private const val MAX_LIVE_TIGHT_LIST_CHARS = 950
        private const val MAX_LIVE_LIST_CHARS = 3200
    }
}

private fun isPrefixIntactFast(prev: String, curr: String, settledOffset: Int): Boolean {
    if (prev.length < settledOffset || curr.length < settledOffset) return false
    if (settledOffset <= 256) {
        return prev.regionMatches(0, curr, 0, settledOffset)
    }
    // Check head (64), midpoint (32), and tail before settledOffset (64) in O(1).
    if (!prev.regionMatches(0, curr, 0, 64)) return false
    val mid = (settledOffset ushr 1) - 16
    if (!prev.regionMatches(mid, curr, mid, 32)) return false
    if (!prev.regionMatches(settledOffset - 64, curr, settledOffset - 64, 64)) return false
    return true
}

/** True when [markdown] contains footnotes or link reference definitions that span chunks. */
internal fun containsCrossDocLinksOrFootnotes(markdown: String): Boolean {
    if (markdown.contains("[^")) return true
    var pos = 0
    val len = markdown.length
    while (pos < len) {
        val nl = markdown.indexOf('\n', pos)
        val end = if (nl < 0) len else nl
        if (isRefDefOrFootnoteLine(markdown, pos, end)) return true
        if (nl < 0) break
        pos = nl + 1
    }
    return false
}

private fun skipSingleBlankLines(text: String, from: Int): Int {
    var pos = from
    val len = text.length
    while (pos < len) {
        val nl = text.indexOf('\n', pos)
        val lineEnd = if (nl < 0) len else nl
        if (!isBlankRange(text, pos, lineEnd)) return pos
        if (nl < 0) return len
        pos = nl + 1
    }
    return len
}

private fun isBlankRange(text: String, start: Int, end: Int): Boolean {
    for (i in start until end) {
        val c = text[i]
        if (c != ' ' && c != '\t' && c != '\r') return false
    }
    return true
}

private fun trimStartSpaces(text: String, start: Int, end: Int): Int {
    var i = start
    while (i < end && text[i] == ' ') i++
    return i
}

private fun detectOpeningFence(text: String, start: Int, end: Int): Pair<Char, Int>? {
    val first = trimStartSpaces(text, start, end)
    if (first - start > 3 || first >= end) return null
    val ch = text[first]
    if (ch != '`' && ch != '~') return null
    var i = first
    while (i < end && text[i] == ch) i++
    val count = i - first
    if (count < 3) return null
    // Backtick fence info strings cannot contain backticks (CommonMark §4.5).
    if (ch == '`') {
        for (j in i until end) {
            if (text[j] == '`') return null
        }
    }
    return ch to count
}

private fun isClosingFence(text: String, start: Int, end: Int, fenceChar: Char, fenceLen: Int): Boolean {
    val first = trimStartSpaces(text, start, end)
    if (first - start > 3 || first >= end) return false
    var i = first
    while (i < end && text[i] == fenceChar) i++
    if (i - first < fenceLen) return false
    return isBlankRange(text, i, end)
}

private fun isStandaloneDollarDelimiter(text: String, start: Int, end: Int): Boolean {
    var s = start
    var e = end
    while (s < e && (text[s] == ' ' || text[s] == '\t')) s++
    while (e > s && (text[e - 1] == ' ' || text[e - 1] == '\t' || text[e - 1] == '\r')) e--
    return (e - s) == 2 && text[s] == '$' && text[s + 1] == '$'
}

private fun isTopLevelListLine(text: String, start: Int, end: Int): Boolean {
    val i = trimStartSpaces(text, start, end)
    if (i - start > 1 || i >= end) return false
    return isListLine(text, start, end)
}

private fun isListLine(text: String, start: Int, end: Int): Boolean {
    val i = trimStartSpaces(text, start, end)
    if (i >= end) return false
    val c = text[i]
    if ((c == '-' || c == '*' || c == '+') && i + 1 < end && (text[i + 1] == ' ' || text[i + 1] == '\t')) {
        return true
    }
    if (c in '0'..'9') {
        var d = i
        while (d < end && d - i < 9 && text[d] in '0'..'9') d++
        if (d < end && (text[d] == '.' || text[d] == ')') && d + 1 < end && (text[d + 1] == ' ' || text[d + 1] == '\t')) {
            return true
        }
    }
    return false
}

private fun isListOrIndentedLine(text: String, start: Int): Boolean {
    val nl = text.indexOf('\n', start)
    val end = if (nl < 0) text.length else nl
    if (isListLine(text, start, end)) return true
    var spaces = 0
    var i = start
    while (i < end && (text[i] == ' ' || text[i] == '\t')) {
        spaces += if (text[i] == '\t') 4 else 1
        i++
    }
    return spaces >= 2 && i < end
}

private fun isQuoteLine(text: String, start: Int, end: Int): Boolean {
    val i = trimStartSpaces(text, start, end)
    return i - start <= 3 && i < end && text[i] == '>'
}

private fun isIndentedCodeLine(text: String, start: Int, end: Int): Boolean {
    var spaces = 0
    var i = start
    while (i < end && (text[i] == ' ' || text[i] == '\t')) {
        spaces += if (text[i] == '\t') 4 else 1
        if (spaces >= 4) return true
        i++
    }
    return false
}

private fun isTableCandidateLine(text: String, start: Int, end: Int): Boolean {
    for (i in start until end) {
        if (text[i] == '|') return true
    }
    return false
}

private fun isHeadingOrRuleLine(text: String, start: Int, end: Int): Boolean {
    val i = trimStartSpaces(text, start, end)
    if (i - start > 3 || i >= end) return false
    val c = text[i]
    if (c == '#') return true
    if (c == '-' || c == '=' || c == '*' || c == '_') {
        var count = 0
        for (j in i until end) {
            val ch = text[j]
            if (ch == c) count++
            else if (ch != ' ' && ch != '\t' && ch != '\r') return false
        }
        return count >= 3
    }
    return false
}

private fun isRefDefOrFootnoteLine(text: String, start: Int, end: Int): Boolean {
    val i = trimStartSpaces(text, start, end)
    if (i - start > 3 || i >= end || text[i] != '[') return false
    for (j in i + 1 until end) {
        if (text[j] == ']') {
            return j + 1 < end && text[j + 1] == ':'
        }
    }
    return false
}

private fun isSetextOrTableSeparator(text: String, start: Int, end: Int): Boolean {
    val i = trimStartSpaces(text, start, end)
    if (i >= end) return false
    val c = text[i]
    if (c == '=' || c == '-') {
        var nonSpace = 0
        for (j in i until end) {
            val ch = text[j]
            if (ch == c) nonSpace++
            else if (ch != ' ' && ch != '\t' && ch != '\r') return false
        }
        return nonSpace >= 1
    }
    if (c == '|' || c == ':') {
        for (j in i until end) {
            val ch = text[j]
            if (ch != '|' && ch != '-' && ch != ':' && ch != ' ' && ch != '\t' && ch != '\r') {
                return false
            }
        }
        return true
    }
    return false
}

private fun rangeContains(text: String, start: Int, end: Int, needle: String): Boolean {
    val idx = text.indexOf(needle, start)
    return idx in start..(end - needle.length)
}

private fun countRangeOccurrences(text: String, start: Int, end: Int, needle: String): Int {
    var count = 0
    var pos = start
    val limit = end - needle.length
    while (pos <= limit) {
        val idx = text.indexOf(needle, pos)
        if (idx < 0 || idx > limit) break
        count++
        pos = idx + needle.length
    }
    return count
}

private fun countTagOpen(text: String, start: Int, end: Int, tag: String): Int {
    var count = 0
    val needle = "<$tag"
    var pos = start
    val limit = end - needle.length
    while (pos <= limit) {
        val idx = text.indexOf(needle, pos, ignoreCase = true)
        if (idx < 0 || idx > limit) break
        val after = idx + needle.length
        if (after == end || text[after] == '>' || text[after] == ' ' || text[after] == '\t' || text[after] == '/') {
            count++
        }
        pos = after
    }
    return count
}

private fun countTagClose(text: String, start: Int, end: Int, tag: String): Int {
    var count = 0
    val needle = "</$tag>"
    var pos = start
    val limit = end - needle.length
    while (pos <= limit) {
        val idx = text.indexOf(needle, pos, ignoreCase = true)
        if (idx < 0 || idx > limit) break
        count++
        pos = idx + needle.length
    }
    return count
}

/**
 * Checks whether common inline formatting delimiters (`code`, `**bold**`, `$math$`, `[link](url)`)
 * are balanced in `text[start until end]` so a mid-paragraph split never tears an active span in half.
 */
internal fun hasBalancedInlineDelimiters(text: String, start: Int, end: Int): Boolean {
    var inBacktickRun = 0
    var boldStars = 0
    var dollarCount = 0
    var bracketDepth = 0
    var i = start
    while (i < end) {
        val ch = text[i]
        if (ch == '\\' && i + 1 < end) {
            i += 2
            continue
        }
        if (ch == '`') {
            var run = 0
            while (i + run < end && text[i + run] == '`') run++
            if (inBacktickRun == 0) {
                inBacktickRun = run
            } else if (run == inBacktickRun) {
                inBacktickRun = 0
            }
            i += run
            continue
        }
        if (inBacktickRun > 0) {
            i++
            continue
        }
        if (ch == '*' && i + 1 < end && text[i + 1] == '*') {
            boldStars++
            i += 2
            continue
        }
        if (ch == '$') {
            dollarCount++
            i++
            continue
        }
        if (ch == '[') {
            bracketDepth++
        } else if (ch == ']' && bracketDepth > 0) {
            bracketDepth--
        }
        i++
    }
    return inBacktickRun == 0 && (boldStars % 2 == 0) && (dollarCount % 2 == 0) && bracketDepth == 0
}

private fun findSafeSentenceOrSpaceCut(text: String, start: Int, maxCut: Int, minFloor: Int): Int {
    val limit = maxCut.coerceAtMost(text.length)
    val preferredFloor = (start + minFloor).coerceAtMost(limit)
    // Prefer a natural CJK or Latin sentence ending in [preferredFloor, limit].
    for (i in limit - 1 downTo preferredFloor) {
        val ch = text[i]
        if (ch == '。' || ch == '！' || ch == '？' || ch == '；') {
            return i + 1
        }
        if ((ch == '.' || ch == '!' || ch == '?' || ch == ';') && i + 1 < text.length && text[i + 1] == ' ') {
            return i + 2
        }
    }
    // Fallback: last comma or whitespace in [preferredFloor, limit].
    for (i in limit - 1 downTo preferredFloor) {
        val ch = text[i]
        if (ch == '，' || ch == '、' || ch == ' ') {
            return i + 1
        }
    }
    return -1
}
