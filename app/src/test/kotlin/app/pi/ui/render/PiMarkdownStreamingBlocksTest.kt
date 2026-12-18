package app.pi.ui.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PiMarkdownStreamingBlocksTest {

    @Test
    fun `multi-paragraph streaming settles completed paragraphs and preserves settled list identity`() {
        val splitter = IncrementalMarkdownStreamSplitter()

        val s1 = splitter.update("First paragraph still typing")
        assertTrue(s1.settled.isEmpty())
        assertEquals("First paragraph still typing", s1.liveTail)

        val s2 = splitter.update("First paragraph done.\n\nSecond")
        assertEquals(1, s2.settled.size)
        assertEquals("First paragraph done.", s2.settled[0].text)
        assertFalse(s2.settled[0].tightGapAfter)
        assertEquals("Second", s2.liveTail)

        // Subsequent deltas inside the live tail MUST reuse the exact settled list reference.
        val s3 = splitter.update("First paragraph done.\n\nSecond paragraph keeps growing")
        assertSame(s2.settled, s3.settled)
        assertEquals("Second paragraph keeps growing", s3.liveTail)

        // Appending a streaming cursor at the tail never invalidates settled chunks.
        val s4 = splitter.update("First paragraph done.\n\nSecond paragraph keeps growing ▍")
        assertSame(s2.settled, s4.settled)
        assertEquals("Second paragraph keeps growing ▍", s4.liveTail)
    }

    @Test
    fun `fenced code blocks never split mid-fence and settle cleanly after closing fence`() {
        val splitter = IncrementalMarkdownStreamSplitter()

        val openFence = """
            Intro text before code.

            ```kotlin
            fun alpha() {
                println("line 1")

                println("blank line inside fence must not split")
            }
        """.trimIndent()

        val mid = splitter.update(openFence)
        assertEquals(1, mid.settled.size)
        assertEquals("Intro text before code.", mid.settled[0].text)
        assertTrue(mid.liveTail.startsWith("```kotlin"))
        assertTrue(mid.liveTail.contains("blank line inside fence"))

        val closedFence = openFence + "\n```\n\nAfter code."
        val done = splitter.update(closedFence)
        assertEquals(2, done.settled.size)
        assertTrue(done.settled[1].text.startsWith("```kotlin"))
        assertTrue(done.settled[1].text.endsWith("```"))
        assertEquals("After code.", done.liveTail)
    }

    @Test
    fun `display math and details blocks stay intact across internal blank lines`() {
        val splitter = IncrementalMarkdownStreamSplitter()

        val mathOpen = "$$\n\\int_0^1 x^2 dx\n\n= \\frac{1}{3}"
        val s1 = splitter.update(mathOpen)
        assertTrue(s1.settled.isEmpty())
        assertEquals(mathOpen, s1.liveTail)

        val mathClosed = "$mathOpen\n$$\n\nNext paragraph."
        val s2 = splitter.update(mathClosed)
        assertEquals(1, s2.settled.size)
        assertTrue(s2.settled[0].text.startsWith("$$"))
        assertTrue(s2.settled[0].text.endsWith("$$"))
        assertEquals("Next paragraph.", s2.liveTail)

        val splitter2 = IncrementalMarkdownStreamSplitter()
        val details = "<details>\n<summary>Trace</summary>\n\nBody inside details\n\n</details>\n\nAfter."
        val d = splitter2.update(details)
        assertEquals(1, d.settled.size)
        assertTrue(d.settled[0].text.contains("</details>"))
        assertEquals("After.", d.liveTail)
    }

    @Test
    fun `long single-newline thinking wall splits cleanly with tightGapAfter and balanced delimiters`() {
        val splitter = IncrementalMarkdownStreamSplitter(maxLiveProseChars = 200)
        val sb = StringBuilder()
        repeat(20) { i ->
            sb.append("思考步骤 ${i + 1}：分析 `ChatScreen` 和 **PiMarkdown** 的增量渲染路径，确认没有任何 O(N^2) 回退。\n")
            splitter.update(sb.toString())
        }
        val finalSplit = splitter.update(sb.toString())
        assertTrue("Expected settled chunks for long single-newline thinking wall", finalSplit.settled.size >= 3)
        assertTrue(finalSplit.settled.all { it.tightGapAfter })
        assertTrue("Live tail must stay bounded", finalSplit.liveTail.length < 400)
        // Rejoining chunks + liveTail preserves all content without dropping characters.
        val rejoined = (finalSplit.settled.map { it.text } + finalSplit.liveTail).joinToString("\n")
        assertEquals(sb.toString().trimEnd('\n'), rejoined.trimEnd('\n'))
    }

    @Test
    fun `long single-line prose wall splits at natural sentence boundary and bounds liveTail`() {
        val splitter = IncrementalMarkdownStreamSplitter(maxLiveSingleLineChars = 360)
        val sentence = "首先检查布局回调是否在每一帧都触发了无效重组，然后确认增量块缓存能够直接复用已经定稿的前缀内容。"
        val sb = StringBuilder()
        var lastSplit = StreamingMarkdownSplit(emptyList(), "")
        repeat(25) {
            sb.append(sentence)
            lastSplit = splitter.update(sb.toString())
        }
        assertTrue("Expected multiple settled chunks for giant single-line wall", lastSplit.settled.size >= 3)
        assertTrue(lastSplit.settled.all { it.tightGapAfter })
        assertTrue("Expected bounded live tail, got ${lastSplit.liveTail.length}", lastSplit.liveTail.length < 420)
        val rejoined = lastSplit.settled.joinToString("") { it.text } + lastSplit.liveTail
        assertEquals(sb.toString(), rejoined)
    }

    @Test
    fun `unbalanced inline delimiters delay mid-paragraph split until closed`() {
        assertTrue(hasBalancedInlineDelimiters("hello **world** and `code` and \$x+1\$", 0, 36))
        assertFalse(hasBalancedInlineDelimiters("hello **unclosed bold", 0, 21))
        assertFalse(hasBalancedInlineDelimiters("hello `unclosed code", 0, 20))
        assertFalse(hasBalancedInlineDelimiters("hello [unclosed link", 0, 20))

        val splitter = IncrementalMarkdownStreamSplitter(maxLiveProseChars = 80)
        val unclosed = "a".repeat(90) + " **bold starts\nand continues on next line"
        val s1 = splitter.update(unclosed)
        assertTrue("Must not split across unclosed bold span", s1.settled.isEmpty())

        val closed = unclosed + " and closes**\nnext clean line here"
        val s2 = splitter.update(closed)
        assertEquals(1, s2.settled.size)
        assertTrue(s2.settled[0].text.contains("**bold starts"))
        assertTrue(s2.settled[0].text.contains("and closes**"))
        assertEquals("next clean line here", s2.liveTail)
    }

    @Test
    fun `prefix rewrite resets splitter cleanly`() {
        val splitter = IncrementalMarkdownStreamSplitter()
        val s1 = splitter.update("Alpha\n\nBeta")
        assertEquals(1, s1.settled.size)

        val s2 = splitter.update("Completely different prefix\n\nGamma")
        assertEquals(1, s2.settled.size)
        assertEquals("Completely different prefix", s2.settled[0].text)
        assertEquals("Gamma", s2.liveTail)
    }

    @Test
    fun `long tight markdown list splits cleanly between top-level list items`() {
        val splitter = IncrementalMarkdownStreamSplitter(maxLiveTightListChars = 220)
        val sb = StringBuilder()
        var lastSplit = StreamingMarkdownSplit(emptyList(), "")
        repeat(24) { i ->
            sb.append("- 第 ${i + 1} 项分析：检查长列表在流式思考中是否会在顶级列表项之间安全切分而不会破坏嵌套子项。\n")
            lastSplit = splitter.update(sb.toString())
        }
        assertTrue("Expected settled chunks for long tight list", lastSplit.settled.size >= 3)
        assertTrue(lastSplit.settled.all { it.tightGapAfter })
        assertTrue("Live tail must stay bounded, got ${lastSplit.liveTail.length}", lastSplit.liveTail.length < 360)
        val rejoined = (lastSplit.settled.map { it.text } + lastSplit.liveTail).joinToString("\n")
        assertEquals(sb.toString().trimEnd('\n'), rejoined.trimEnd('\n'))
    }

    @Test
    fun `containsCrossDocLinksOrFootnotes detects reference definitions and footnotes`() {
        assertFalse(containsCrossDocLinksOrFootnotes("Normal paragraph with [inline](https://example.com) link."))
        assertTrue(containsCrossDocLinksOrFootnotes("See detail[^note]\n\n[^note]: Footnote body."))
        assertTrue(containsCrossDocLinksOrFootnotes("See [docs][ref]\n\n[ref]: https://example.com"))
    }
}
