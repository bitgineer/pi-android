package app.pi.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineCrashRecoveryTest {

    @Test
    fun decide_restartsImmediatelyInForegroundAndDefersInBackground() {
        assertEquals(
            EngineCrashRecovery.Decision.RestartNow,
            EngineCrashRecovery.decide(
                attempts = 0,
                exitCode = 137,
                stderr = "[host] sdk via bundle in 914ms",
                appInForeground = true,
            ),
        )
        assertEquals(
            EngineCrashRecovery.Decision.DeferUntilForeground,
            EngineCrashRecovery.decide(
                attempts = 0,
                exitCode = 137,
                stderr = "[host] sdk via bundle in 914ms",
                appInForeground = false,
            ),
        )
    }

    @Test
    fun decide_givesUpAfterMaxAttemptsOrFatalConfigErrors() {
        assertEquals(
            EngineCrashRecovery.Decision.GiveUp,
            EngineCrashRecovery.decide(
                attempts = EngineCrashRecovery.MAX_AUTO_RESTARTS,
                exitCode = 137,
                stderr = null,
                appInForeground = true,
            ),
        )
        assertEquals(
            EngineCrashRecovery.Decision.GiveUp,
            EngineCrashRecovery.decide(attempts = 0, exitCode = 127, stderr = null, appInForeground = true),
        )
        assertEquals(
            EngineCrashRecovery.Decision.GiveUp,
            EngineCrashRecovery.decide(attempts = 0, exitCode = 126, stderr = null, appInForeground = false),
        )
        assertEquals(
            EngineCrashRecovery.Decision.GiveUp,
            EngineCrashRecovery.decide(
                attempts = 0,
                exitCode = 1,
                stderr = "Error: Cannot find module '@earendil-works/pi-coding-agent'",
                appInForeground = true,
            ),
        )
    }

    @Test
    fun isLikelySystemKill_distinguishesSigkillFromV8HeapOom() {
        assertTrue(EngineCrashRecovery.isLikelySystemKill(137, "[host] sdk via bundle in 914ms"))
        assertTrue(EngineCrashRecovery.isLikelySystemKill(143, null))
        assertTrue(EngineCrashRecovery.isLikelySystemKill(null, ""))
        assertFalse(
            EngineCrashRecovery.isLikelySystemKill(
                137,
                "FATAL ERROR: Reached heap limit Allocation failed - JavaScript heap out of memory",
            ),
        )
        assertFalse(EngineCrashRecovery.isLikelySystemKill(1, "ReferenceError: x is not defined"))
    }
}
