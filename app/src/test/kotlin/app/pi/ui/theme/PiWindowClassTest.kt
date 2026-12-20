package app.pi.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PiWindowClassTest {

    @Test
    fun classifyWindowWidth_followsMaterialBreakpoints() {
        assertEquals(PiWidthClass.Compact, classifyWindowWidth(360))
        assertEquals(PiWidthClass.Compact, classifyWindowWidth(599))
        assertEquals(PiWidthClass.Medium, classifyWindowWidth(600))
        assertEquals(PiWidthClass.Medium, classifyWindowWidth(839))
        assertEquals(PiWidthClass.Expanded, classifyWindowWidth(840))
        assertEquals(PiWidthClass.Expanded, classifyWindowWidth(1280))
    }

    @Test
    fun isTwoPane_matchesCompactVsMediumExpanded() {
        assertFalse(PiWidthClass.Compact.isTwoPane)
        assertTrue(PiWidthClass.Medium.isTwoPane)
        assertTrue(PiWidthClass.Expanded.isTwoPane)
    }

    @Test
    fun isShortWindowHeight_flagsLandscapeAndSplitScreen() {
        assertTrue(isShortWindowHeight(360))
        assertTrue(isShortWindowHeight(479))
        assertFalse(isShortWindowHeight(480))
        assertFalse(isShortWindowHeight(915))
    }
}
