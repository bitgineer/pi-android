package app.pi.ui.session

import app.pi.engine.PiEngineSession
import app.pi.ui.Boot
import app.pi.ui.PiSessionViewModel
import app.pi.protocol.QueueMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PiSessionStatusCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parseQueueModeMapsKnownWireValuesAndRejectsUnknown() {
        for (mode in QueueMode.entries) {
            assertEquals(mode, PiSessionStatusCoordinator.parseQueueMode(mode.wire))
        }
        assertNull(PiSessionStatusCoordinator.parseQueueMode("unknown-mode"))
        assertNull(PiSessionStatusCoordinator.parseQueueMode(null))
    }

    @Test
    fun resolveGuestSessionPathRejectsEscapesAndMapsValidSessions() {
        val agentDir = tempFolder.newFolder("agent")
        val sessionsDir = File(agentDir, "sessions/proj-a").apply { mkdirs() }
        val sessionFile = File(sessionsDir, "s1.jsonl").apply { writeText("{}\n") }
        val outsideFile = File(tempFolder.root, "outside.jsonl").apply { writeText("{}\n") }

        assertEquals(
            "/root/.pi/agent/sessions/proj-a/s1.jsonl",
            PiSessionStatusCoordinator.resolveGuestSessionPath(sessionFile, agentDir, "/root/.pi/agent"),
        )
        assertNull(
            PiSessionStatusCoordinator.resolveGuestSessionPath(outsideFile, agentDir, "/root/.pi/agent"),
        )
    }

    @Test
    fun isEngineStartingMatchesOnlyReadyBootAndStartingEngine() {
        val starting = PiSessionViewModel.UiState(
            boot = Boot.Ready,
            engine = PiEngineSession.EngineState.Starting,
        )
        val ready = PiSessionViewModel.UiState(
            boot = Boot.Ready,
            engine = PiEngineSession.EngineState.Ready,
        )
        assertTrue(PiSessionStatusCoordinator.isEngineStarting(starting))
        assertFalse(PiSessionStatusCoordinator.isEngineStarting(ready))
    }

    @Test
    fun formatEngineLabelPrioritizesBusyAndQueuedStates() {
        val busyState = PiSessionViewModel.UiState(
            boot = Boot.Ready,
            engine = PiEngineSession.EngineState.Ready,
            busy = "Compacting…",
        )
        assertEquals("Compacting…", PiSessionStatusCoordinator.formatEngineLabel(busyState))

        val queuedState = PiSessionViewModel.UiState(
            boot = Boot.Ready,
            engine = PiEngineSession.EngineState.Ready,
            queueFollowUp = 2,
        )
        val label = PiSessionStatusCoordinator.formatEngineLabel(queuedState)
        assertTrue(label == "排队中" || label == "Queued")
    }
}
