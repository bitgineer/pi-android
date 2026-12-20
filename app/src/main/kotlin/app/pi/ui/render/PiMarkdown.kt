package app.pi.ui.render

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import app.pi.bridge.rememberPiGuestImageTransformer
import app.pi.protocol.PiImage
import app.pi.ui.render.rich.PiFootnoteMarkdown
import app.pi.ui.theme.PiContrast
import app.pi.ui.theme.PiTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.CancellationToken
import org.intellij.markdown.parser.MarkdownParser

private class ParsedMarkdownDoc(
    val rawMarkdown: String,
    val streaming: Boolean,
    val content: String,
    val root: ASTNode,
    val referenceLinks: Map<String, String>,
    val inlineMath: PiInlineMath.Extracted?,
    val hasDisplayGrid: Boolean,
)

private data class MarkdownParseRequest(
    val markdown: String,
    val streaming: Boolean,
)

private class LastStreamingSplitRef(
    var value: StreamingMarkdownSplit? = null,
)

/**
 * Shared stateless GFM flavour & parser instance.
 * `MarkdownParser.doParse` keeps all parse state in call-local variables, so sharing one instance
 * across every chat message avoids allocating fresh lexer tables and marker-block factories per row.
 */
internal val PiSharedGfmFlavour: GFMFlavourDescriptor = GFMFlavourDescriptor()
internal val PiSharedMarkdownParser: MarkdownParser = MarkdownParser(
    flavour = PiSharedGfmFlavour,
    assertionsEnabled = false,
    cancellationToken = CancellationToken.NonCancellable,
)

/**
 * Thresholds for synchronous frame-0 AST parsing:
 *  - Settled messages (`!streaming`): <= 2 KiB parses in <0.4 ms on ARM64, avoiding async latency.
 *  - Streaming tail chunks (`streaming`): <= 1.5 KiB parses synchronously in <0.3 ms on frame 0 so
 *    tokens render smoothly at 30–60 fps with zero async chunking; only giant open code fences or
 *    un-splittable tail blocks > 1.5 KiB fall back to the conflated `Dispatchers.Default` worker.
 */
internal const val PI_MARKDOWN_SYNC_SETTLED_LIMIT = 2048
private const val SYNC_PARSE_STREAMING_TAIL_LIMIT = 1536
private const val STREAMING_ASYNC_PARSE_PACE_MS = 33L

/**
 * Bounded cross-scroll LRU cache of settled (`!streaming`) GFM AST + math/footnote parses.
 * Scrolling back over long settled replies hits frame 0 synchronously with zero re-parse and zero blank flash.
 */
private object PiMarkdownDocCache {
    private const val MAX_ENTRIES = 512
    private const val MAX_CHARS = 2 * 1024 * 1024
    private val map = LinkedHashMap<String, ParsedMarkdownDoc>(MAX_ENTRIES, 0.75f, true)
    private var totalChars = 0

    @Synchronized
    fun get(markdown: String): ParsedMarkdownDoc? = map[markdown]

    @Synchronized
    fun contains(markdown: String): Boolean = map.containsKey(markdown)

    @Synchronized
    fun put(markdown: String, doc: ParsedMarkdownDoc) {
        if (markdown.length > 128 * 1024) return
        val prev = map.put(markdown, doc)
        if (prev == null) totalChars += markdown.length
        val it = map.entries.iterator()
        while ((map.size > MAX_ENTRIES || totalChars > MAX_CHARS) && it.hasNext()) {
            val evicted = it.next()
            totalChars = (totalChars - evicted.key.length).coerceAtLeast(0)
            it.remove()
        }
    }

    @Synchronized
    fun clear() {
        map.clear()
        totalChars = 0
    }
}

internal fun hasPiMarkdownDocCached(markdown: String): Boolean = PiMarkdownDocCache.contains(markdown)

/**
 * Pre-parses a settled Markdown message on a background thread (`Dispatchers.Default`) into
 * [PiMarkdownDocCache] before it enters the viewport, eliminating frame-0 main-thread parse spikes
 * when scrolling back over long messages or large tables.
 */
internal const val PI_MARKDOWN_PREWARM_MIN_CHARS = 513
internal const val PI_MARKDOWN_PREWARM_MAX_CHARS = 65_536

internal fun prewarmPiMarkdownDoc(markdown: String) {
    if (markdown.length < PI_MARKDOWN_PREWARM_MIN_CHARS || markdown.length > PI_MARKDOWN_PREWARM_MAX_CHARS) return
    if (PiMarkdownDocCache.contains(markdown)) return
    prepareAndParseDocument(markdown, streaming = false)
}

internal fun clearPiMarkdownDocCache() {
    PiMarkdownDocCache.clear()
}

/**
 * Pi's native Compose Markdown entry point, backed directly by JetBrains `org.jetbrains:markdown`
 * GFM AST with zero third-party Compose renderer wrappers.
 *
 * Features:
 *  - **O(1) incremental live streaming**: while `streaming = true`, [IncrementalMarkdownStreamSplitter]
 *    freezes completed blocks and long plain-prose segments into immutable chunks that Compose skips
 *    100% on subsequent deltas, parsing ONLY the tiny active tail (<1.5 KiB) synchronously in <0.3 ms.
 *    This eliminates O(N²) full-document re-parsing, main-thread AST re-slicing, and progressive
 *    chunked-burst degradation on long thinking blocks and replies.
 *  - **Zero-flash settle handoff**: when `streaming` turns `false` on a long message, the last
 *    incremental streaming view stays visible while `Dispatchers.Default` computes the final
 *    full-document AST (with cross-document reference links, footnotes, and math), then swaps
 *    cleanly with zero height collapse or raw-Markdown flash.
 *  - First-class inline & display LaTeX, rich fences (Mermaid, SVG, MathJax, CSV/TSV, JSON/YAML/XML,
 *    stack traces, HTML, diffs, 35+ native syntax highlighters), 100% theme-driven via [PiTheme].
 */
@Composable
internal fun PiMarkdownText(
    markdown: String,
    modifier: Modifier = Modifier,
    textColor: Color? = null,
    immediate: Boolean = LocalPiMarkdownImmediate.current,
    onImageClick: ((PiImage) -> Unit)? = null,
    streaming: Boolean = false,
) {
    val palette = PiTheme.palette
    val darkTheme = PiContrast.luminance(palette.pageBg) < 0.5
    val profile = PiTheme.typography
    val colors = remember(palette, darkTheme, textColor) {
        piMarkdownColors(palette, darkTheme, textColor)
    }
    val baseTypography = remember(palette, profile, textColor) {
        piMarkdownTypography(
            palette = palette,
            profile = profile,
            textColor = textColor,
            monoParagraph = false,
        )
    }
    val spacing = remember(profile) { piMarkdownSpacing(profile) }
    val imageLoader = rememberPiGuestImageTransformer()

    // Incremental splitter kept across streaming deltas and retained across the streaming -> settled
    // transition so a long message never flashes blank while its final full AST finishes off-thread.
    val streamSplitter = remember { IncrementalMarkdownStreamSplitter() }
    val lastStreamingSplitRef = remember { LastStreamingSplitRef() }

    if (streaming) {
        val split = streamSplitter.update(markdown)
        lastStreamingSplitRef.value = split
        CompositionLocalProvider(
            LocalPiImageTransformer provides imageLoader,
            LocalPiImageClick provides onImageClick,
            LocalPiMarkdownStreaming provides true,
            LocalPiInlineMathTable provides null,
        ) {
            StreamingMarkdownDocument(
                split = split,
                colors = colors,
                typography = baseTypography,
                palette = palette,
                profile = profile,
                textColor = textColor,
                spacing = spacing,
                modifier = modifier,
            )
        }
        return
    }

    // Settled path (`streaming == false`): frame-0 cache hit / sync parse for <= 2 KiB, or conflated
    // Dispatchers.Default worker for large settled documents.
    val cachedDoc = remember(markdown) { PiMarkdownDocCache.get(markdown) }
    val syncParse = cachedDoc != null || immediate || markdown.length <= PI_MARKDOWN_SYNC_SETTLED_LIMIT
    val syncDoc = remember(markdown, syncParse, cachedDoc) {
        if (cachedDoc != null) {
            cachedDoc
        } else if (!syncParse) {
            null
        } else {
            val startedNanos = System.nanoTime()
            val parsed = prepareAndParseDocument(markdown, streaming = false)
            val nowNanos = System.nanoTime()
            piMarkdownParseBudget.chargeNanos(
                nowNanos = nowNanos,
                costNanos = nowNanos - startedNanos,
            )
            parsed
        }
    }

    var retainedDoc by remember { mutableStateOf<ParsedMarkdownDoc?>(null) }
    var parseFailed by remember { mutableStateOf(false) }

    if (!syncParse) {
        val asyncQueue = remember { Channel<MarkdownParseRequest>(Channel.CONFLATED) }
        SideEffect {
            val current = retainedDoc
            if (current == null || current.rawMarkdown != markdown || current.streaming) {
                asyncQueue.trySend(MarkdownParseRequest(markdown = markdown, streaming = false))
            }
        }
        LaunchedEffect(asyncQueue) {
            for (req in asyncQueue) {
                val current = retainedDoc
                if (current != null && current.rawMarkdown == req.markdown && !current.streaming) {
                    continue
                }
                val parsed = withContext(Dispatchers.Default) {
                    prepareAndParseDocument(req.markdown, streaming = false)
                }
                if (parsed != null) {
                    retainedDoc = parsed
                    parseFailed = false
                } else {
                    parseFailed = true
                }
            }
        }
    }

    val activeDoc = syncDoc ?: retainedDoc
    val isCurrentParsed = activeDoc != null && activeDoc.rawMarkdown == markdown && !activeDoc.streaming
    if (isCurrentParsed && lastStreamingSplitRef.value != null) {
        SideEffect {
            streamSplitter.reset()
            lastStreamingSplitRef.value = null
        }
    }

    val onParsed = LocalPiMarkdownParsed.current
    if (onParsed != null && isCurrentParsed) {
        LaunchedEffect(markdown, onParsed) {
            onParsed()
        }
    }

    val isFailed = (syncParse && syncDoc == null) || (!syncParse && parseFailed)
    val hasGrid = activeDoc?.hasDisplayGrid == true
    val activeInlineMath = activeDoc?.inlineMath
    val settledTypography = if (hasGrid) {
        remember(palette, profile, textColor) {
            piMarkdownTypography(
                palette = palette,
                profile = profile,
                textColor = textColor,
                monoParagraph = true,
            )
        }
    } else {
        baseTypography
    }

    CompositionLocalProvider(
        LocalPiImageTransformer provides imageLoader,
        LocalPiImageClick provides onImageClick,
        LocalPiMarkdownStreaming provides false,
        LocalPiInlineMathTable provides activeInlineMath,
    ) {
        val lastStreamingSplit = lastStreamingSplitRef.value
        when {
            activeDoc != null -> {
                PiMarkdownDocument(
                    content = activeDoc.content,
                    root = activeDoc.root,
                    colors = colors,
                    typography = settledTypography,
                    spacing = spacing,
                    referenceLinks = activeDoc.referenceLinks,
                    eolAsNewLine = hasGrid,
                    modifier = modifier,
                )
            }
            lastStreamingSplit != null -> {
                // Zero-flash handoff right after streaming stops while Dispatchers.Default builds
                // the final settled full-document AST in the background (~15–60 ms).
                StreamingMarkdownDocument(
                    split = lastStreamingSplit,
                    colors = colors,
                    typography = baseTypography,
                    palette = palette,
                    profile = profile,
                    textColor = textColor,
                    spacing = spacing,
                    modifier = modifier,
                )
            }
            isFailed -> {
                Text(
                    text = markdown,
                    style = baseTypography.text,
                    color = colors.text,
                    modifier = modifier,
                )
            }
            else -> {
                // First frame of a large non-immediate settled row (protected by ChatScreen's
                // rememberedRowHeight floor while Dispatchers.Default finishes).
                Box(modifier)
            }
        }
    }
}

/**
 * Renders an incrementally split live stream as:
 *   1. N permanently frozen [StreamingMarkdownChunk]s (100% skipped by Compose after settlement).
 *   2. 1 bounded [StreamingMarkdownSplit.liveTail] parsed synchronously in <0.3 ms when <= 1.5 KiB
 *      (or via conflated background worker for giant unclosed code fences).
 */
@Composable
private fun StreamingMarkdownDocument(
    split: StreamingMarkdownSplit,
    colors: PiMarkdownColors,
    typography: PiMarkdownTypography,
    palette: app.pi.ui.theme.PiPalette,
    profile: app.pi.ui.theme.PiTypographyProfile,
    textColor: Color?,
    spacing: PiMarkdownSpacing,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        val settled = split.settled
        settled.forEachIndexed { idx, chunk ->
            key(idx) {
                if (idx > 0 && !settled[idx - 1].tightGapAfter) {
                    Spacer(Modifier.height(spacing.block))
                }
                StreamingSettledChunk(
                    text = chunk.text,
                    colors = colors,
                    typography = typography,
                    palette = palette,
                    profile = profile,
                    textColor = textColor,
                    spacing = spacing,
                )
            }
        }
        val tail = split.liveTail
        if (tail.isNotEmpty()) {
            if (settled.isNotEmpty() && !settled.last().tightGapAfter) {
                Spacer(Modifier.height(spacing.block))
            }
            StreamingLiveTail(
                markdown = tail,
                colors = colors,
                typography = typography,
                palette = palette,
                profile = profile,
                textColor = textColor,
                spacing = spacing,
            )
        }
    }
}

/**
 * Renders a single LazyColumn-virtualized chunk of a long streaming or settled Markdown block.
 *
 * - Frozen settled chunks (`!isLiveTail`) hit [PiMarkdownDocCache] on frame 0 in ~1 µs (or parse
 *   synchronously once in <0.25 ms and stay cached across scroll recycling).
 * - Active live tail (`isLiveTail`) parses synchronously in <0.25 ms when <= 1.5 KiB.
 */
@Composable
internal fun PiMarkdownVirtualChunk(
    markdown: String,
    isLiveTail: Boolean,
    streaming: Boolean,
    modifier: Modifier = Modifier,
    textColor: Color? = null,
    onImageClick: ((PiImage) -> Unit)? = null,
) {
    val palette = PiTheme.palette
    val darkTheme = PiContrast.luminance(palette.pageBg) < 0.5
    val profile = PiTheme.typography
    val colors = remember(palette, darkTheme, textColor) {
        piMarkdownColors(palette, darkTheme, textColor)
    }
    val baseTypography = remember(palette, profile, textColor) {
        piMarkdownTypography(
            palette = palette,
            profile = profile,
            textColor = textColor,
            monoParagraph = false,
        )
    }
    val spacing = remember(profile) { piMarkdownSpacing(profile) }
    val imageLoader = rememberPiGuestImageTransformer()

    if (!isLiveTail) {
        val cachedDoc = remember(markdown) { PiMarkdownDocCache.get(markdown) }
        val syncAllowed = cachedDoc != null || markdown.length <= 8192
        val syncDoc = remember(markdown, syncAllowed, cachedDoc) {
            cachedDoc ?: if (syncAllowed) prepareAndParseDocument(markdown, streaming = false) else null
        }
        var asyncDoc by remember(markdown) { mutableStateOf<ParsedMarkdownDoc?>(null) }
        if (!syncAllowed && asyncDoc == null) {
            LaunchedEffect(markdown) {
                asyncDoc = withContext(Dispatchers.Default) {
                    prepareAndParseDocument(markdown, streaming = false)
                }
            }
        }
        val doc = syncDoc ?: asyncDoc
        CompositionLocalProvider(
            LocalPiImageTransformer provides imageLoader,
            LocalPiImageClick provides onImageClick,
            LocalPiMarkdownStreaming provides false,
            LocalPiInlineMathTable provides doc?.inlineMath,
        ) {
            if (doc != null) {
                val resolvedTypo = if (doc.hasDisplayGrid) {
                    remember(palette, profile, textColor) {
                        piMarkdownTypography(
                            palette = palette,
                            profile = profile,
                            textColor = textColor,
                            monoParagraph = true,
                        )
                    }
                } else {
                    baseTypography
                }
                PiMarkdownDocument(
                    content = doc.content,
                    root = doc.root,
                    colors = colors,
                    typography = resolvedTypo,
                    spacing = spacing,
                    referenceLinks = doc.referenceLinks,
                    eolAsNewLine = doc.hasDisplayGrid,
                    modifier = modifier,
                )
            } else {
                Text(
                    text = markdown,
                    style = baseTypography.text,
                    color = colors.text,
                    modifier = modifier,
                )
            }
        }
        return
    }

    CompositionLocalProvider(
        LocalPiImageTransformer provides imageLoader,
        LocalPiImageClick provides onImageClick,
        LocalPiMarkdownStreaming provides streaming,
        LocalPiInlineMathTable provides null,
    ) {
        Box(modifier = modifier) {
            StreamingLiveTail(
                markdown = markdown,
                colors = colors,
                typography = baseTypography,
                palette = palette,
                profile = profile,
                textColor = textColor,
                spacing = spacing,
            )
        }
    }
}

@Composable
private fun StreamingSettledChunk(
    text: String,
    colors: PiMarkdownColors,
    typography: PiMarkdownTypography,
    palette: app.pi.ui.theme.PiPalette,
    profile: app.pi.ui.theme.PiTypographyProfile,
    textColor: Color?,
    spacing: PiMarkdownSpacing,
) {
    // Most settled chunks are 100–1200 chars and parse synchronously ONCE in <0.25 ms.
    // Even medium completed code fences (<=8 KiB) parse once synchronously to avoid a 1-frame raw-text swap;
    // truly huge fences (>8 KiB) parse once off-thread so the UI thread never spikes.
    val syncAllowed = text.length <= 8192
    val syncDoc = remember(text, syncAllowed) {
        if (syncAllowed) prepareAndParseDocument(text, streaming = true) else null
    }
    var asyncDoc by remember(text) { mutableStateOf<ParsedMarkdownDoc?>(null) }
    if (!syncAllowed && asyncDoc == null) {
        LaunchedEffect(text) {
            asyncDoc = withContext(Dispatchers.Default) {
                prepareAndParseDocument(text, streaming = true)
            }
        }
    }
    val doc = syncDoc ?: asyncDoc
    if (doc != null) {
        val resolvedTypo = if (doc.hasDisplayGrid) {
            remember(palette, profile, textColor) {
                piMarkdownTypography(
                    palette = palette,
                    profile = profile,
                    textColor = textColor,
                    monoParagraph = true,
                )
            }
        } else {
            typography
        }
        PiMarkdownDocument(
            content = doc.content,
            root = doc.root,
            colors = colors,
            typography = resolvedTypo,
            spacing = spacing,
            referenceLinks = doc.referenceLinks,
            eolAsNewLine = doc.hasDisplayGrid,
        )
    } else {
        Text(
            text = text,
            style = typography.text,
            color = colors.text,
        )
    }
}

@Composable
private fun StreamingLiveTail(
    markdown: String,
    colors: PiMarkdownColors,
    typography: PiMarkdownTypography,
    palette: app.pi.ui.theme.PiPalette,
    profile: app.pi.ui.theme.PiTypographyProfile,
    textColor: Color?,
    spacing: PiMarkdownSpacing,
) {
    val syncParse = markdown.length <= SYNC_PARSE_STREAMING_TAIL_LIMIT
    val syncDoc = remember(markdown, syncParse) {
        if (syncParse) prepareAndParseDocument(markdown, streaming = true) else null
    }
    var retainedDoc by remember { mutableStateOf<ParsedMarkdownDoc?>(null) }

    if (syncDoc != null) {
        SideEffect {
            if (retainedDoc !== syncDoc) retainedDoc = syncDoc
        }
    } else {
        // Only reached when a single un-splittable tail block (e.g. a huge open code fence) exceeds 1.5 KiB.
        val asyncQueue = remember { Channel<String>(Channel.CONFLATED) }
        SideEffect {
            val current = retainedDoc
            if (current == null || current.rawMarkdown != markdown) {
                asyncQueue.trySend(markdown)
            }
        }
        LaunchedEffect(asyncQueue) {
            for (nextMd in asyncQueue) {
                val current = retainedDoc
                if (current != null && current.rawMarkdown == nextMd) continue
                val parsed = withContext(Dispatchers.Default) {
                    prepareAndParseDocument(nextMd, streaming = true)
                }
                if (parsed != null) retainedDoc = parsed
                delay(STREAMING_ASYNC_PARSE_PACE_MS)
            }
        }
    }

    val activeDoc = syncDoc ?: retainedDoc
    if (activeDoc != null) {
        val resolvedTypo = if (activeDoc.hasDisplayGrid) {
            remember(palette, profile, textColor) {
                piMarkdownTypography(
                    palette = palette,
                    profile = profile,
                    textColor = textColor,
                    monoParagraph = true,
                )
            }
        } else {
            typography
        }
        PiMarkdownDocument(
            content = activeDoc.content,
            root = activeDoc.root,
            colors = colors,
            typography = resolvedTypo,
            spacing = spacing,
            referenceLinks = activeDoc.referenceLinks,
            eolAsNewLine = activeDoc.hasDisplayGrid,
        )
    } else {
        Text(
            text = markdown,
            style = typography.text,
            color = colors.text,
        )
    }
}

private fun prepareAndParseDocument(markdown: String, streaming: Boolean): ParsedMarkdownDoc? =
    runCatching {
        val hasMathSyntax = markdown.contains('$') ||
            markdown.contains("\\(") ||
            markdown.contains("\\[") ||
            markdown.contains("\\begin{")
        val inlineExtracted = if (streaming || !hasMathSyntax) {
            null
        } else {
            runCatching { PiInlineMath.extract(markdown) }.getOrNull()
        }
        val activeInlineMath = inlineExtracted?.takeIf { it.hasInlineMath }
        val prepared = when {
            !hasMathSyntax -> PiLatex.PreparedMath(markdown, false)
            inlineExtracted != null && (inlineExtracted.hasInlineMath || inlineExtracted.hasBlockMath) ->
                PiLatex.PreparedMath(inlineExtracted.markdown, false)
            else -> {
                val keepBlockMath = !streaming && piDisplayMathIsStandalone(markdown)
                runCatching { PiLatex.prepare(markdown, keepBlockMath = keepBlockMath) }
                    .getOrElse { PiLatex.PreparedMath(markdown, false) }
            }
        }
        val content = if (!streaming && prepared.text.contains("[^")) {
            runCatching { PiFootnoteMarkdown.rewrite(prepared.text) }.getOrNull() ?: prepared.text
        } else {
            prepared.text
        }
        val root = PiSharedMarkdownParser.buildMarkdownTreeFromString(content as CharSequence)
        val refs = extractPiReferenceLinks(content, root)
        ParsedMarkdownDoc(
            rawMarkdown = markdown,
            streaming = streaming,
            content = content,
            root = root,
            referenceLinks = refs,
            inlineMath = activeInlineMath,
            hasDisplayGrid = prepared.hasDisplayGrid,
        ).also { doc ->
            if (!streaming) PiMarkdownDocCache.put(markdown, doc)
        }
    }.getOrNull()

internal fun piDisplayMathIsStandalone(markdown: String): Boolean {
    if (!markdown.contains("$$")) return false
    var seen = false
    for (line in markdown.lineSequence()) {
        if (!line.contains("$$")) continue
        seen = true
        val trimmed = line.trim()
        if (trimmed == "$$") continue
        val occurrences = countOccurrences(trimmed, "$$")
        if (occurrences != 2) return false
        if (!trimmed.startsWith("$$") || !trimmed.endsWith("$$") || trimmed.length <= 4) return false
    }
    return seen
}

private fun countOccurrences(text: String, needle: String): Int {
    var count = 0
    var index = text.indexOf(needle)
    while (index >= 0) {
        count++
        index = text.indexOf(needle, index + needle.length)
    }
    return count
}
