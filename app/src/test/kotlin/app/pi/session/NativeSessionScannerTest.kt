package app.pi.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NativeSessionScannerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `scans flat and cwd subdirectories with incremental index reuse`() {
        val hostAgentDir = tempFolder.newFolder("ubuntu-agent")
        val sessionsDir = File(hostAgentDir, "sessions").apply { mkdirs() }
        val projDir = File(sessionsDir, "--root-work--").apply { mkdirs() }
        val indexFile = File(tempFolder.root, "session-index.json")

        val s1 = File(projDir, "2026-12-17T10-00-00-000Z_s1.jsonl")
        s1.writeText(
            """
            {"type":"session","id":"s1","cwd":"/root/work","timestamp":"2026-12-17T10:00:00.000Z"}
            {"type":"message","timestamp":"2026-12-17T10:00:05.000Z","message":{"role":"user","content":"Hello Ubuntu"}}
            {"type":"message","timestamp":"2026-12-17T10:00:10.000Z","message":{"role":"assistant","content":[{"type":"text","text":"Hi there!"}]}}
            {"type":"session_info","name":"Ubuntu Build"}
            """.trimIndent() + "\n",
        )
        s1.setLastModified(1_765_965_610_000L)

        val s2 = File(sessionsDir, "2026-12-17T11-00-00-000Z_s2.jsonl")
        s2.writeText(
            """
            {"type":"session","id":"s2","cwd":"/root/work","timestamp":"2026-12-17T11:00:00.000Z","parentSession":"/root/.pi/agent/sessions/--root-work--/2026-12-17T10-00-00-000Z_s1.jsonl"}
            {"type":"message","timestamp":"2026-12-17T11:00:02.000Z","message":{"role":"user","content":[{"type":"text","text":"Follow up question"}]}}
            """.trimIndent() + "\n",
        )
        s2.setLastModified(1_765_969_202_000L)

        // Cold scan builds index and discovers both sessions.
        val cold = NativeSessionScanner.scan(
            hostAgentDir = hostAgentDir,
            guestAgentDir = "/root/.pi/agent",
            guestHome = "/root",
            indexFile = indexFile,
        )
        assertTrue("Disk index should be created", indexFile.isFile)
        assertEquals(2, cold.records.size)

        val page = NativeSessionScanner.project(
            scan = cold,
            query = SessionListQuery(sort = SessionSort.Threaded),
            activeGuestFile = "/root/.pi/agent/sessions/--root-work--/2026-12-17T10-00-00-000Z_s1.jsonl",
        )
        assertEquals(2, page.total)
        assertEquals(2, page.rows.size)
        // Parent comes first (depth 0), child nested beneath it (depth 1).
        val first = page.rows[0]
        val second = page.rows[1]
        assertEquals("s1", first.id)
        assertEquals("Ubuntu Build", first.name)
        assertEquals("Hello Ubuntu", first.firstMessage)
        assertEquals("~/work", first.cwdShort)
        assertEquals(2, first.messageCount)
        assertEquals(0, first.depth)
        assertTrue(first.isCurrent)

        assertEquals("s2", second.id)
        assertEquals("Follow up question", second.firstMessage)
        assertEquals(1, second.depth)
        assertTrue(second.isLast)
        assertFalse(second.isCurrent)

        // Warm scan reuses identical disk index entries cleanly.
        val warm = NativeSessionScanner.scan(
            hostAgentDir = hostAgentDir,
            guestAgentDir = "/root/.pi/agent",
            guestHome = "/root",
            indexFile = indexFile,
        )
        assertEquals(cold.records, warm.records)

        // Named-only filter returns only named sessions.
        val namedPage = NativeSessionScanner.project(
            scan = warm,
            query = SessionListQuery(namedOnly = true),
        )
        assertEquals(1, namedPage.rows.size)
        assertEquals("s1", namedPage.rows[0].id)

        // Local query filtering matches name, firstMessage, and cwd.
        val searchPage = NativeSessionScanner.project(
            scan = warm,
            query = SessionListQuery(query = "follow up"),
        )
        assertEquals(1, searchPage.rows.size)
        assertEquals("s2", searchPage.rows[0].id)
    }

    @Test
    fun `isolates Termux and Ubuntu session directories and indexes cleanly`() {
        val termuxAgent = tempFolder.newFolder("termux-agent")
        val ubuntuAgent = tempFolder.newFolder("ubuntu-agent")
        File(termuxAgent, "sessions").apply { mkdirs() }
            .resolve("t1.jsonl")
            .writeText(
                """
                {"type":"session","id":"termux-1","cwd":"/data/data/app.pi/files/termux-home","timestamp":"2026-12-17T08:00:00.000Z"}
                {"type":"message","timestamp":"2026-12-17T08:00:01.000Z","message":{"role":"user","content":"Termux prompt"}}
                """.trimIndent() + "\n",
            )
        File(ubuntuAgent, "sessions").apply { mkdirs() }
            .resolve("u1.jsonl")
            .writeText(
                """
                {"type":"session","id":"ubuntu-1","cwd":"/root/proj","timestamp":"2026-12-17T09:00:00.000Z"}
                {"type":"message","timestamp":"2026-12-17T09:00:01.000Z","message":{"role":"user","content":"Ubuntu prompt"}}
                """.trimIndent() + "\n",
            )

        val termuxScan = NativeSessionScanner.scan(
            hostAgentDir = termuxAgent,
            guestAgentDir = "/data/data/app.pi/files/termux-home/.pi/agent",
            guestHome = "/data/data/app.pi/files/termux-home",
            indexFile = File(tempFolder.root, "idx-termux.json"),
        )
        val ubuntuScan = NativeSessionScanner.scan(
            hostAgentDir = ubuntuAgent,
            guestAgentDir = "/root/.pi/agent",
            guestHome = "/root",
            indexFile = File(tempFolder.root, "idx-ubuntu.json"),
        )

        val termuxPage = NativeSessionScanner.project(termuxScan, SessionListQuery())
        val ubuntuPage = NativeSessionScanner.project(ubuntuScan, SessionListQuery())

        assertEquals(listOf("termux-1"), termuxPage.rows.map { it.id })
        assertEquals(listOf("ubuntu-1"), ubuntuPage.rows.map { it.id })
        assertEquals("~/.pi/agent/sessions/t1.jsonl", termuxPage.rows[0].pathShort)
        assertEquals("~/.pi/agent/sessions/u1.jsonl", ubuntuPage.rows[0].pathShort)
        assertEquals("~", termuxPage.rows[0].cwdShort)
        assertEquals("~/proj", ubuntuPage.rows[0].cwdShort)
    }

    @Test
    fun `skips giant media jsonl lines safely while preserving message count and first message`() {
        val hostAgentDir = tempFolder.newFolder("media-agent")
        val sessionsDir = File(hostAgentDir, "sessions").apply { mkdirs() }
        val bigBase64 = "A".repeat(48_000)
        File(sessionsDir, "media.jsonl").writeText(
            """
            {"type":"session","id":"m1","cwd":"/root","timestamp":"2026-12-17T12:00:00.000Z"}
            {"type":"message","timestamp":"2026-12-17T12:00:01.000Z","message":{"role":"user","content":"Inspect screenshot"}}
            {"type":"message","timestamp":"2026-12-17T12:00:05.000Z","message":{"role":"assistant","content":[{"type":"image","data":"$bigBase64"}]}}
            """.trimIndent() + "\n",
        )

        val scan = NativeSessionScanner.scan(
            hostAgentDir = hostAgentDir,
            guestAgentDir = "/root/.pi/agent",
            guestHome = "/root",
            indexFile = null,
        )
        assertEquals(1, scan.records.size)
        val rec = scan.records[0]
        assertEquals("m1", rec.id)
        assertEquals("Inspect screenshot", rec.firstMessage)
        assertEquals(2, rec.messageCount)
    }
}
