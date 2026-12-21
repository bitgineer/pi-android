package app.pi.engine

/**
 * Policy for truly **unexpected** mid-session engine exits (e.g., Android LMK killing the guest
 * Node process under memory pressure).
 *
 * Intentional teardowns (dual-system switching, container runtime switching, manual restart,
 * Termux uninstall, notification "Stop", Activity close) are marked `StopCause.Intentional` on
 * [PiEngineSession] and NEVER enter this recovery path.
 */
internal object EngineCrashRecovery {

    /**
     * At most one automatic recovery attempt per consecutive unexpected crash.
     * Eliminates repetitive restart loops while seamlessly re-attaching the exact same session
     * after a single OS kill.
     */
    const val MAX_AUTO_RESTARTS: Int = 1

    /** Brief settle pause before respawning so Android finishes reclaiming the killed process tree. */
    const val RESTART_DELAY_MS: Long = 800L

    enum class Decision {
        /** App is visible in foreground: quietly respawn pinned to the exact same session once. */
        RestartNow,

        /**
         * App is backgrounded: do NOT spawn a new engine into the frozen background cgroup.
         * Hold the pinned session target and seamlessly reconnect the instant the user returns.
         */
        DeferUntilForeground,

        /** Hand control to the user via the failure recovery card (Retry / Switch System). */
        GiveUp,
    }

    fun decide(
        attempts: Int,
        exitCode: Int?,
        stderr: String?,
        appInForeground: Boolean = true,
    ): Decision {
        if (attempts >= MAX_AUTO_RESTARTS) return Decision.GiveUp
        if (exitCode == 126 || exitCode == 127) return Decision.GiveUp
        if (isConfigurationFailure(stderr)) return Decision.GiveUp
        return if (appInForeground) Decision.RestartNow else Decision.DeferUntilForeground
    }

    /** True when the exit looks like an external OS SIGKILL/SIGTERM (137/143/null) rather than V8 OOM. */
    fun isLikelySystemKill(exitCode: Int?, stderr: String?): Boolean {
        val text = stderr.orEmpty()
        if (text.contains("heap out of memory") || text.contains("FATAL ERROR")) return false
        return exitCode == null || exitCode == 137 || exitCode == 143
    }

    fun isConfigurationFailure(stderr: String?): Boolean {
        if (stderr.isNullOrBlank()) return false
        return CONFIGURATION_FAILURES.any { stderr.contains(it) }
    }

    fun causeLabel(exitCode: Int?, stderr: String?): String = when {
        !stderr.isNullOrBlank() -> "退出码 ${exitCode ?: "未知"}"
        exitCode == null -> "没有退出码（进程被系统结束）"
        else -> "退出码 $exitCode"
    }

    private val CONFIGURATION_FAILURES = listOf(
        "Unknown option",
        "Failed to load extension",
        "@file arguments are not supported",
        "Model not found",
        "Cannot find module",
    )
}
