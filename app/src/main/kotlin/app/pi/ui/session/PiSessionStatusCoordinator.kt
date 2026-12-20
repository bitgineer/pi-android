package app.pi.ui.session

import app.pi.engine.PiEngineSession
import app.pi.i18n.tr
import app.pi.ui.Boot
import app.pi.ui.PiSessionViewModel
import app.pi.protocol.QueueMode
import app.pi.ui.extension.chromeText
import java.io.File

/**
 * Pure domain coordinator extracted from [PiSessionViewModel] for engine status presentation,
 * wire queue-mode mapping, and canonical guest session path resolution.
 */
object PiSessionStatusCoordinator {

    fun formatEngineLabel(current: PiSessionViewModel.UiState): String = when {
        current.busy != null -> current.busy
        current.streaming -> current.ext.working.message
            ?.takeIf { current.ext.working.visible }
            ?.let { chromeText(it).lineSequence().firstOrNull()?.trim() }
            ?.takeIf { it.isNotEmpty() }
            ?: tr("工作中", "Working")
        current.boot !is Boot.Ready -> tr("启动中", "Starting")
        current.engine == PiEngineSession.EngineState.Failed -> tr("引擎已退出", "Engine exited")
        current.engine == PiEngineSession.EngineState.Stopped -> tr("引擎已停止", "Engine stopped")
        current.engine == PiEngineSession.EngineState.Starting -> tr("启动中", "Starting")
        current.queueSteering > 0 || current.queueFollowUp > 0 -> tr("排队中", "Queued")
        else -> tr("就绪", "Ready")
    }

    fun isEngineStarting(current: PiSessionViewModel.UiState): Boolean =
        current.boot is Boot.Ready && current.engine == PiEngineSession.EngineState.Starting

    fun parseQueueMode(wire: String?): QueueMode? =
        QueueMode.entries.firstOrNull { it.wire == wire }

    fun resolveGuestSessionPath(
        file: File,
        hostAgentDir: File,
        guestAgentDir: String,
    ): String? {
        val sessionsRoot = runCatching { File(hostAgentDir, "sessions").canonicalPath }.getOrNull() ?: return null
        val path = runCatching { file.canonicalPath }.getOrNull() ?: return null
        if (path != sessionsRoot && !path.startsWith(sessionsRoot + File.separator)) return null
        val relative = path.removePrefix(sessionsRoot).trimStart(File.separatorChar, '/')
        return "$guestAgentDir/sessions/$relative"
    }
}
