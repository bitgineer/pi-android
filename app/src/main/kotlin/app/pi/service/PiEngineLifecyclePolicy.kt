package app.pi.service

/**
 * The foreground service's and the engine's lifecycle decisions, as pure functions.
 *
 * ## Why they are out here
 *
 * Every one of these is a *decision* that used to be inlined in the middle of an
 * Android class, and every one of them has a wrong answer that is silent:
 *
 *  - a service that outlives the engine it exists for keeps a notification saying
 *    "PI 正在运行" and a CPU wake lock nobody needs (`START_STICKY` re-creating a
 *    service whose process — and therefore whose engine — is gone);
 *  - a wake lock taken for the service's whole lifetime both expires after six hours
 *    while a turn is still running and keeps the CPU awake for hours while pi is
 *    idle;
 *  - a countdown that polls five times a second for one displayed second of text.
 *
 * Compose and Android cannot be compiled on every machine this repository is edited
 * on, but these three can: they touch no Android type at all. That is what lets
 * `app/src/test/kotlin/app/pi/service/PiEngineLifecyclePolicyCheck.kt` pin their
 * truth tables on a bare JVM (see `tools/run-app-pure-checks.sh`, harness
 * `lifecycle-policy`).
 *
 * ## Where pi comes in
 *
 * pi has no Android lifecycle at all: its "lifecycle" is a process, and nothing in
 * `packages/coding-agent` reacts to a screen going off (`pi 无对应物（App 的决定）`
 * for every rule here). The parts of pi that *do* exist and are comparable are the
 * two places pi has its own timer, and both are cited where they are used:
 * the TUI's countdown (`modes/interactive/components/countdown-timer.ts:21`) and
 * the dialog deadline pi resolves on its own
 * (`modes/rpc/rpc-mode.ts:115-120`).
 */
object PiEngineLifecyclePolicy {

    /**
     * The notification's stop action.
     *
     * Lives here rather than in `PiEngineService` so that [startCommand] can be
     * compiled and run without Android — the service's own `ACTION_STOP` is this
     * value, so the two cannot drift.
     */
    const val ACTION_STOP = "app.pi.action.STOP_ENGINE"

    /** Notification action that cancels active background media/GPU jobs without killing the engine. */
    const val ACTION_CANCEL_MEDIA_JOBS = "app.pi.action.CANCEL_MEDIA_JOBS"

    /** Internal service start action when waking foreground protection solely for background media jobs. */
    const val ACTION_MEDIA_JOB_UPDATE = "app.pi.action.MEDIA_JOB_UPDATE"

    /** What one `onStartCommand` means. */
    enum class StartCommand { StartEngine, StopEngine, CancelMediaJobs, MediaJobUpdate }

    /**
     * What a start command means, including the one the framework sends by itself.
     *
     * `intent == null` is not "the app asked for the service": it is the system
     * re-creating a `START_STICKY` service whose process was killed. The engine lived
     * in that process, so there is nothing left to keep alive — and answering such a
     * call with a notification and a wake lock is a claim about a running agent that
     * is not true. `PiEngineController`/the ViewModel can start a new engine later;
     * the service cannot, and must not pretend it did.
     */
    fun startCommand(action: String?, systemRestart: Boolean): StartCommand = when {
        action == ACTION_STOP -> StartCommand.StopEngine
        action == ACTION_CANCEL_MEDIA_JOBS -> StartCommand.CancelMediaJobs
        action == ACTION_MEDIA_JOB_UPDATE -> StartCommand.MediaJobUpdate
        systemRestart -> StartCommand.StopEngine
        else -> StartCommand.StartEngine
    }

    /**
     * Whether the CPU and Wi-Fi must stay awake:
     *  - while the runtime is unpacking / booting,
     *  - while an AI turn is actively running,
     *  - while a native media/GPU job is rendering in the background,
     *  - while an interactive terminal tab is running (e.g., dev server, build, SSH), OR
     *  - whenever the local engine is attached and alive (always-on maximum protection against
     *    HyperOS Millet / OEM Doze freezing of background Termux & Ubuntu Node processes).
     */
    fun shouldHoldWakeLock(
        booting: Boolean,
        turnRunning: Boolean,
        mediaJobsActive: Boolean = false,
        terminalSessionsActive: Boolean = false,
        engineAttached: Boolean = false,
    ): Boolean = booting ||
        turnRunning ||
        mediaJobsActive ||
        terminalSessionsActive ||
        engineAttached

    /**
     * Whether the foreground service should exist right now.
     *
     * `keepAlive` is always enabled while an engine is alive; `turnRunning`, `mediaJobsActive`,
     * and `terminalSessionsActive` also keep foreground protection active while work is in flight.
     */
    fun shouldServiceRun(
        keepAlive: Boolean,
        engineAttached: Boolean,
        bootInProgress: Boolean,
        turnRunning: Boolean = false,
        mediaJobsActive: Boolean = false,
        terminalSessionsActive: Boolean = false,
    ): Boolean = bootInProgress ||
        mediaJobsActive ||
        terminalSessionsActive ||
        (engineAttached && (keepAlive || turnRunning))

    /**
     * Android 15+ (API 35+) enforces a 6-hour rolling quota on `FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING`,
     * whereas `FOREGROUND_SERVICE_TYPE_SPECIAL_USE` has no hard wall-clock timeout.
     *
     * When `onTimeout(startId, fgsType)` fires for `MEDIA_PROCESSING` while the engine still needs
     * foreground protection, we MUST cancel media jobs and demote cleanly to `SPECIAL_USE` rather
     * than tearing down the whole foreground service and leaving the engine unprotected.
     */
    fun shouldDemoteMediaTimeoutToSpecialUse(
        timedOutFgsType: Int,
        mediaProcessingTypeFlag: Int,
        engineStillNeedsForeground: Boolean,
    ): Boolean = engineStillNeedsForeground &&
        mediaProcessingTypeFlag != 0 &&
        (timedOutFgsType and mediaProcessingTypeFlag) != 0

    /** Duration of each acquired PARTIAL_WAKE_LOCK lease (2 hours, renewed before expiry). */
    const val WAKE_LOCK_LEASE_MS = 2L * 60L * 60L * 1000L

    /** Rolling renewal cadence while WakeLock remains needed (90 minutes < 2-hour lease). */
    const val WAKE_LOCK_RENEW_INTERVAL_MS = 90L * 60L * 1000L

    /**
     * How long a one-second countdown may sleep: up to the moment its displayed
     * number changes, never past the deadline it is counting down to.
     *
     * @return 0 when there is nothing left to wait for, otherwise 1..1000 ms.
     */
    fun nextCountdownDelayMs(remainingMs: Long): Long {
        if (remainingMs <= 0L) return 0L
        val shownSeconds = (remainingMs + 999L) / 1000L
        val untilNextSecond = remainingMs - (shownSeconds - 1L) * 1000L
        return untilNextSecond.coerceIn(1L, MAX_COUNTDOWN_SLEEP_MS)
    }

    /**
     * A hard ceiling for [nextCountdownDelayMs], so a bad input (a clock that jumped,
     * a timeout measured in days) cannot turn the loop into "never wake up again"
     * and leave the countdown frozen on screen.
     */
    const val MAX_COUNTDOWN_SLEEP_MS = 1000L
}
