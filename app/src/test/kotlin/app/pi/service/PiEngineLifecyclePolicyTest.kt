package app.pi.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PiEngineLifecyclePolicyTest {

    @Test
    fun shouldHoldWakeLock_alwaysMaxWhileEngineOrTerminalAlive() {
        assertFalse(
            PiEngineLifecyclePolicy.shouldHoldWakeLock(
                booting = false,
                turnRunning = false,
                mediaJobsActive = false,
                terminalSessionsActive = false,
                engineAttached = false,
            ),
        )
        assertTrue(
            PiEngineLifecyclePolicy.shouldHoldWakeLock(
                booting = false,
                turnRunning = false,
                engineAttached = true,
            ),
        )
        assertTrue(
            PiEngineLifecyclePolicy.shouldHoldWakeLock(
                booting = false,
                turnRunning = false,
                terminalSessionsActive = true,
            ),
        )
        assertTrue(
            PiEngineLifecyclePolicy.shouldHoldWakeLock(
                booting = true,
                turnRunning = false,
            ),
        )
        assertTrue(
            PiEngineLifecyclePolicy.shouldHoldWakeLock(
                booting = false,
                turnRunning = true,
            ),
        )
        assertTrue(
            PiEngineLifecyclePolicy.shouldHoldWakeLock(
                booting = false,
                turnRunning = false,
                mediaJobsActive = true,
            ),
        )
    }

    @Test
    fun shouldServiceRun_protectsActiveEngineAndTerminals() {
        assertFalse(
            PiEngineLifecyclePolicy.shouldServiceRun(
                keepAlive = true,
                engineAttached = false,
                bootInProgress = false,
                turnRunning = false,
                mediaJobsActive = false,
                terminalSessionsActive = false,
            ),
        )
        assertTrue(
            PiEngineLifecyclePolicy.shouldServiceRun(
                keepAlive = true,
                engineAttached = true,
                bootInProgress = false,
            ),
        )
        assertTrue(
            PiEngineLifecyclePolicy.shouldServiceRun(
                keepAlive = false,
                engineAttached = false,
                bootInProgress = false,
                terminalSessionsActive = true,
            ),
        )
        assertTrue(
            PiEngineLifecyclePolicy.shouldServiceRun(
                keepAlive = false,
                engineAttached = true,
                bootInProgress = false,
                turnRunning = true,
            ),
        )
    }

    @Test
    fun shouldDemoteMediaTimeoutToSpecialUse_preservesEngineService() {
        val mediaFlag = 1 shl 9
        val specialUseFlag = 1 shl 30

        assertTrue(
            PiEngineLifecyclePolicy.shouldDemoteMediaTimeoutToSpecialUse(
                timedOutFgsType = mediaFlag,
                mediaProcessingTypeFlag = mediaFlag,
                engineStillNeedsForeground = true,
            ),
        )
        assertFalse(
            PiEngineLifecyclePolicy.shouldDemoteMediaTimeoutToSpecialUse(
                timedOutFgsType = mediaFlag,
                mediaProcessingTypeFlag = mediaFlag,
                engineStillNeedsForeground = false,
            ),
        )
        assertFalse(
            PiEngineLifecyclePolicy.shouldDemoteMediaTimeoutToSpecialUse(
                timedOutFgsType = specialUseFlag,
                mediaProcessingTypeFlag = mediaFlag,
                engineStillNeedsForeground = true,
            ),
        )
    }

    @Test
    fun wakeLockRenewal_alwaysBeforeLeaseExpiry() {
        assertTrue(PiEngineLifecyclePolicy.WAKE_LOCK_RENEW_INTERVAL_MS > 0L)
        assertTrue(PiEngineLifecyclePolicy.WAKE_LOCK_RENEW_INTERVAL_MS < PiEngineLifecyclePolicy.WAKE_LOCK_LEASE_MS)
    }

    @Test
    fun startCommand_handlesSystemRestartAndActions() {
        assertEquals(
            PiEngineLifecyclePolicy.StartCommand.StopEngine,
            PiEngineLifecyclePolicy.startCommand(PiEngineLifecyclePolicy.ACTION_STOP, systemRestart = false),
        )
        assertEquals(
            PiEngineLifecyclePolicy.StartCommand.CancelMediaJobs,
            PiEngineLifecyclePolicy.startCommand(PiEngineLifecyclePolicy.ACTION_CANCEL_MEDIA_JOBS, systemRestart = false),
        )
        assertEquals(
            PiEngineLifecyclePolicy.StartCommand.MediaJobUpdate,
            PiEngineLifecyclePolicy.startCommand(PiEngineLifecyclePolicy.ACTION_MEDIA_JOB_UPDATE, systemRestart = false),
        )
        assertEquals(
            PiEngineLifecyclePolicy.StartCommand.StopEngine,
            PiEngineLifecyclePolicy.startCommand(null, systemRestart = true),
        )
        assertEquals(
            PiEngineLifecyclePolicy.StartCommand.StartEngine,
            PiEngineLifecyclePolicy.startCommand(null, systemRestart = false),
        )
    }

    @Test
    fun nextCountdownDelayMs_staysWithinBounds() {
        assertEquals(0L, PiEngineLifecyclePolicy.nextCountdownDelayMs(0L))
        assertEquals(0L, PiEngineLifecyclePolicy.nextCountdownDelayMs(-50L))
        assertEquals(250L, PiEngineLifecyclePolicy.nextCountdownDelayMs(1250L))
        assertEquals(1000L, PiEngineLifecyclePolicy.nextCountdownDelayMs(3000L))
    }
}
