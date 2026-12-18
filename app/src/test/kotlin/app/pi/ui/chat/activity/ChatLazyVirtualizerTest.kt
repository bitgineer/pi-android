package app.pi.ui.chat.activity

import app.pi.protocol.AssistantText
import app.pi.protocol.ThinkingBlock
import app.pi.protocol.ToolCall
import app.pi.protocol.ToolStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatLazyVirtualizerTest {

    @Test
    fun `expanded thinking block virtualizes into header plus chunks with settled reference reuse`() {
        val virtualizer = IncrementalChatVirtualizer()
        val p1 = "分析第一部分：检查流式思考卡片在长输出下的重组频率，确认没有任何不必要的全量测量与重绘开销。"
        val p2 = "分析第二部分：将思考正文按自然段落拆分为独立 LazyColumn 切片，使屏幕外的已定稿段落自动回收。"
        val p3 = "分析第三部分：验证流式尾部继续追加字符时，前面已经定稿的切片保持严格的对象引用复用。"

        val rows1 = listOf(
            ChatRow.Single(
                ThinkingBlock(
                    key = "think-1",
                    ts = 100L,
                    text = "$p1\n\n$p2\n\n$p3",
                    streaming = true,
                    level = "high",
                ),
            ),
        )
        val snap1 = virtualizer.update(
            displayRows = rows1,
            thinkingDefaultExpanded = true,
            activityDefaultExpanded = false,
            expandedThinkingOverrides = emptyMap(),
            expandedActivityOverrides = emptyMap(),
            hasMarkdownTransform = false,
        )

        assertTrue(snap1.items.first() is LazyChatItem.ThinkingHeader)
        val chunks1 = snap1.items.filterIsInstance<LazyChatItem.ThinkingChunk>()
        assertEquals(3, chunks1.size)
        assertFalse(chunks1[0].isLiveTail)
        assertFalse(chunks1[1].isLiveTail)
        assertTrue(chunks1[2].isLiveTail)
        assertTrue(chunks1[0].isFirstChunk)
        assertTrue(chunks1[2].isLastChunk)

        // Append more tokens to the live tail; settled chunks MUST keep === object identity!
        val rows2 = listOf(
            ChatRow.Single(
                ThinkingBlock(
                    key = "think-1",
                    ts = 100L,
                    text = "$p1\n\n$p2\n\n$p3 继续思考更多细节…",
                    streaming = true,
                    level = "high",
                ),
            ),
        )
        val snap2 = virtualizer.update(
            displayRows = rows2,
            thinkingDefaultExpanded = true,
            activityDefaultExpanded = false,
            expandedThinkingOverrides = emptyMap(),
            expandedActivityOverrides = emptyMap(),
            hasMarkdownTransform = false,
        )

        val chunks2 = snap2.items.filterIsInstance<LazyChatItem.ThinkingChunk>()
        assertEquals(3, chunks2.size)
        assertSame("Settled chunk 0 must be reused by identity", chunks1[0], chunks2[0])
        assertSame("Settled chunk 1 must be reused by identity", chunks1[1], chunks2[1])
        assertEquals("$p3 继续思考更多细节…", chunks2[2].text)

        // Collapsing switches cleanly back to a single compact Row.
        val snapCollapsed = virtualizer.update(
            displayRows = rows2,
            thinkingDefaultExpanded = true,
            activityDefaultExpanded = false,
            expandedThinkingOverrides = mapOf("think-1" to false),
            expandedActivityOverrides = emptyMap(),
            hasMarkdownTransform = false,
        )
        assertEquals(1, snapCollapsed.items.size)
        assertTrue(snapCollapsed.items[0] is LazyChatItem.Row)
    }

    @Test
    fun `streaming and long settled assistant text virtualize with settled chunk reuse and footnote fallback`() {
        val virtualizer = IncrementalChatVirtualizer()
        val para = "这是一段用于验证流式回复切片虚拟化的自然段文本，确保超过阈值后自动拆分并在每个增量更新时复用已定稿的切片对象。".repeat(3)

        val streamRows1 = listOf(
            ChatRow.Single(
                AssistantText(
                    key = "asst-1",
                    ts = 200L,
                    text = "$para\n\n$para\n\n尾部正在生成",
                    streaming = true,
                ),
            ),
        )
        val s1 = virtualizer.update(
            displayRows = streamRows1,
            thinkingDefaultExpanded = false,
            activityDefaultExpanded = false,
            expandedThinkingOverrides = emptyMap(),
            expandedActivityOverrides = emptyMap(),
            hasMarkdownTransform = false,
        )
        val c1 = s1.items.filterIsInstance<LazyChatItem.AssistantChunk>()
        assertEquals(3, c1.size)
        assertTrue(c1.last().isLiveTail)

        val streamRows2 = listOf(
            ChatRow.Single(
                AssistantText(
                    key = "asst-1",
                    ts = 200L,
                    text = "$para\n\n$para\n\n尾部正在生成更多内容",
                    streaming = true,
                ),
            ),
        )
        val s2 = virtualizer.update(
            displayRows = streamRows2,
            thinkingDefaultExpanded = false,
            activityDefaultExpanded = false,
            expandedThinkingOverrides = emptyMap(),
            expandedActivityOverrides = emptyMap(),
            hasMarkdownTransform = false,
        )
        val c2 = s2.items.filterIsInstance<LazyChatItem.AssistantChunk>()
        assertEquals(3, c2.size)
        assertSame("Settled assistant chunk 0 must be reused by identity", c1[0], c2[0])
        assertSame("Settled assistant chunk 1 must be reused by identity", c1[1], c2[1])

        // Settled long text with footnotes falls back to a single monolithic Row so references resolve.
        val footnoteLong = (1..15).joinToString("\n\n") { "第 $it 段正文包含脚注引用[^1]以及足够多的文字以超过虚拟化阈值。".repeat(3) } +
            "\n\n[^1]: 这是脚注定义。"
        val fnSnap = virtualizer.update(
            displayRows = listOf(
                ChatRow.Single(AssistantText(key = "asst-fn", ts = 300L, text = footnoteLong, streaming = false)),
            ),
            thinkingDefaultExpanded = false,
            activityDefaultExpanded = false,
            expandedThinkingOverrides = emptyMap(),
            expandedActivityOverrides = emptyMap(),
            hasMarkdownTransform = false,
        )
        assertEquals(1, fnSnap.items.size)
        assertTrue("Footnote doc must remain a single Row", fnSnap.items[0] is LazyChatItem.Row)
    }

    @Test
    fun `expanded activity group virtualizes steps and embedded expanded thinking blocks`() {
        val virtualizer = IncrementalChatVirtualizer()
        val think = ThinkingBlock(
            key = "spine-think-1",
            ts = 100L,
            text = "第一步推理内容。\n\n第二步推理内容。",
            streaming = false,
            level = "medium",
            elapsedMs = 4_200L,
        )
        val tool = ToolCall(
            key = "tool-1",
            ts = 101L,
            toolCallId = "call-1",
            toolName = "bash",
            status = ToolStatus.Success,
            output = "ok",
        )
        val summary = ActivitySummary(
            stepCount = 2,
            thinkingCount = 1,
            readCount = 0,
            editCount = 0,
            writeCount = 0,
            searchCount = 0,
            shellCount = 1,
            otherToolCount = 0,
            failedCount = 0,
            rejectedCount = 0,
            isRunning = false,
            hasPendingTool = false,
            activeStepKind = null,
            activeToolName = null,
            activeTarget = null,
            singleToolName = "bash",
            singleToolTarget = null,
            firstErrorTitle = null,
            firstErrorSnippet = null,
            totalAdded = 0,
            totalRemoved = 0,
            totalElapsedMs = 4_200L,
            images = emptyList(),
        )
        val group = ChatRow.ActivityGroup(
            key = "grp-1",
            items = listOf(think, tool),
            summary = summary,
        )

        // Expanded group with collapsed spine thinking -> ActivityHeader + 2 ActivitySteps.
        val snap1 = virtualizer.update(
            displayRows = listOf(group),
            thinkingDefaultExpanded = true,
            activityDefaultExpanded = true,
            expandedThinkingOverrides = emptyMap(),
            expandedActivityOverrides = emptyMap(),
            hasMarkdownTransform = false,
        )
        assertEquals(3, snap1.items.size)
        assertTrue(snap1.items[0] is LazyChatItem.ActivityHeader)
        assertTrue(snap1.items[1] is LazyChatItem.ActivityStep)
        assertTrue(snap1.items[2] is LazyChatItem.ActivityStep)

        // Expanding the spine thinking block flattens it into ThinkingHeader + ThinkingChunks inside the card!
        val snap2 = virtualizer.update(
            displayRows = listOf(group),
            thinkingDefaultExpanded = true,
            activityDefaultExpanded = true,
            expandedThinkingOverrides = mapOf("spine-think-1" to true),
            expandedActivityOverrides = emptyMap(),
            hasMarkdownTransform = false,
        )
        assertTrue(snap2.items[0] is LazyChatItem.ActivityHeader)
        assertTrue(snap2.items[1] is LazyChatItem.ThinkingHeader)
        assertEquals("grp-1", (snap2.items[1] as LazyChatItem.ThinkingHeader).inActivityGroup?.groupKey)
        val spineChunks = snap2.items.filterIsInstance<LazyChatItem.ThinkingChunk>()
        assertEquals(2, spineChunks.size)
        assertTrue(snap2.items.last() is LazyChatItem.ActivityStep)
    }
}
