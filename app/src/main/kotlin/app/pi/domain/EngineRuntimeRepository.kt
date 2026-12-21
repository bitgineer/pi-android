package app.pi.domain

import app.pi.engine.PiEngineHost
import app.pi.runtime.DualSystemSwitchState
import app.pi.runtime.termux.GuestSystem
import app.pi.session.ResumeTarget
import app.pi.ui.settings.EngineDiagnostics
import app.pi.ui.RuntimeSwitchState
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Domain repository owning process-wide engine runtime status, dual-system
 * (Ubuntu 24.04 / Termux Native) switch progress, restart coordination,
 * and last exit diagnostics.
 */
class EngineRuntimeRepository(
    val host: PiEngineHost,
) {
    /**
     * Exact session checkpoint captured when the engine is killed by Android/OEM while backgrounded.
     * Consumed immediately on the next foreground resume (`MainActivity.onStart`) so recovery
     * ALWAYS reconnects the exact same session and NEVER spawns into a frozen background cgroup.
     */
    internal data class PendingCrashRecovery(
        val resumeTarget: ResumeTarget,
        val system: GuestSystem,
        val wasTurnRunning: Boolean,
        val exitCode: Int?,
        val stderr: String?,
    )

    internal val _runtimeSwitch = MutableStateFlow(RuntimeSwitchState())
    val runtimeSwitch: StateFlow<RuntimeSwitchState> = _runtimeSwitch.asStateFlow()

    internal var runtimeSwitchGeneration: Int = 0
    internal var runtimeSwitchJob: Job? = null
    internal var dualSystemState: DualSystemSwitchState? = null

    internal var lastEngineExit: EngineDiagnostics? = null
    internal var engineTransition: Boolean = false
    internal var autoEngineRestarts: Int = 0
    internal var provisioningRepairAttempted: Boolean = false
    internal var pendingCrashRecovery: PendingCrashRecovery? = null

    fun engineEntryLabel(): String? = host.lastEngineEntry?.label
}
