package app.pi.concurrency

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SuspendCatchingTest {

    @Test
    fun runSuspendCatching_returnsSuccessValue() {
        val result = runSuspendCatching { 42 }
        assertTrue(result.isSuccess)
        assertEquals(42, result.getOrNull())
    }

    @Test
    fun runSuspendCatching_capturesNonCancellationFailures() {
        val result = runSuspendCatching { throw IllegalStateException("boom") }
        assertTrue(result.isFailure)
        assertEquals("boom", result.exceptionOrNull()?.message)
    }

    @Test(expected = CancellationException::class)
    fun runSuspendCatching_rethrowsCancellationException() {
        runSuspendCatching { throw CancellationException("cancelled") }
    }

    @Test(expected = CancellationException::class)
    fun rethrowIfCancellation_rethrowsCancellation() {
        CancellationException("stop").rethrowIfCancellation()
    }

    @Test
    fun rethrowIfCancellation_ignoresNormalException() {
        IllegalArgumentException("keep").rethrowIfCancellation()
    }
}
