package app.pi.concurrency

import kotlinx.coroutines.CancellationException

/**
 * Structured-concurrency helper: rethrows [CancellationException] immediately so
 * broad exception handlers inside `suspend` functions never swallow coroutine
 * cancellation and leak background work or native handles.
 */
fun Throwable.rethrowIfCancellation() {
    if (this is CancellationException) throw this
}

/**
 * Cancellation-safe drop-in replacement for [kotlin.runCatching] inside `suspend`
 * functions and coroutine builders (`launch`, `async`, `withContext`, `LaunchedEffect`).
 *
 * Unlike [kotlin.runCatching], this helper ALWAYS rethrows [CancellationException]
 * so structured concurrency remains intact when a scope or composable is cancelled.
 */
inline fun <T> runSuspendCatching(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        Result.failure(t)
    }
