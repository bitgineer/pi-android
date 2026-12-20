package app.pi.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PiEngineServiceLiveUpdateTest {

    @Test
    fun formatShortCriticalText_respectsAndroid16SevenCharBudget() {
        val cases = listOf(
            PiEngineService.formatShortCriticalText(phase = PiEngineService.AgentPhase.Booting, isZh = true),
            PiEngineService.formatShortCriticalText(phase = PiEngineService.AgentPhase.Booting, isZh = false),
            PiEngineService.formatShortCriticalText(phase = PiEngineService.AgentPhase.Thinking, isZh = true),
            PiEngineService.formatShortCriticalText(phase = PiEngineService.AgentPhase.Thinking, isZh = false),
            PiEngineService.formatShortCriticalText(phase = PiEngineService.AgentPhase.Replying, isZh = true),
            PiEngineService.formatShortCriticalText(phase = PiEngineService.AgentPhase.Replying, isZh = false),
            PiEngineService.formatShortCriticalText(
                phase = PiEngineService.AgentPhase.RunningTool,
                detail = "extremely_long_tool_name_from_mcp_server",
                isZh = false,
            ),
            PiEngineService.formatShortCriticalText(
                phase = null,
                mediaKind = "studio_render",
                progress = 100,
                indeterminate = false,
                isZh = false,
            ),
            PiEngineService.formatShortCriticalText(
                phase = null,
                mediaKind = "shizuku_exec",
                isZh = true,
            ),
        )
        for (chip in cases) {
            assertTrue("Expected non-empty chip text", chip.isNotEmpty())
            assertTrue("Chip '$chip' exceeded 7-char Android 16/17 Live Update limit", chip.length <= 7)
        }
    }

    @Test
    fun formatShortCriticalText_formatsPercentagesAndShortToolNames() {
        assertEquals(
            "64%",
            PiEngineService.formatShortCriticalText(
                phase = null,
                mediaKind = "studio_render",
                progress = 64,
                indeterminate = false,
                isZh = false,
            ),
        )
        assertEquals(
            "bash",
            PiEngineService.formatShortCriticalText(
                phase = PiEngineService.AgentPhase.RunningTool,
                detail = "bash",
                isZh = false,
            ),
        )
        assertEquals(
            "Tool",
            PiEngineService.formatShortCriticalText(
                phase = PiEngineService.AgentPhase.RunningTool,
                detail = "device_media_studio_render",
                isZh = false,
            ),
        )
    }
}
