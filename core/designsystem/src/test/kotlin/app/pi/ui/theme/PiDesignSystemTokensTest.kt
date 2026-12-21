package app.pi.ui.theme

import androidx.compose.ui.unit.dp
import app.pi.ui.components.PiCardGroupMetrics
import app.pi.ui.components.PiCardGroupPosition
import app.pi.ui.components.PiSheetChromeMetrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Design System 3.0 structural invariants:
 *  - Single source of truth for corner geometry ([PiRadius] -> [PiShapes] -> [PiCardGroupMetrics] / [PiSheetChromeMetrics])
 *  - Strict nested corner-radius math (`outer - padding = inner`, monotonic hierarchy)
 *  - WCAG AA contrast guarantee for primary accent foreground inks across Light and Dark palettes
 */
class PiDesignSystemTokensTest {

    @Test
    fun componentMetricsBindStrictlyToPiRadius() {
        assertEquals(PiRadius.card, PiCardGroupMetrics.outerRadius)
        assertEquals(PiRadius.cardGroupInner, PiCardGroupMetrics.innerRadius)
        assertEquals(PiRadius.cardGroupPressedInner, PiCardGroupMetrics.pressedInnerRadius)
        assertEquals(PiRadius.sheetTop, PiSheetChromeMetrics.topRadius)
        assertEquals(PiRadius.sheetTop, PiRadius.dialog)
        assertEquals(PiShapes.sheet, PiSheetChromeMetrics.shape)
        assertEquals(PiShapes.control, PiShapes.button)
    }

    @Test
    fun nestedCornerRadiusMathIsMonotonic() {
        // Segmented control thumb is inset by 3.dp inside the 12.dp track -> 9.dp inner radius.
        assertEquals(PiRadius.control - 3.dp, PiRadius.controlInner)
        // Outer containers always carry larger radii than embedded inner surfaces.
        assertTrue(PiRadius.dialog > PiRadius.card)
        assertTrue(PiRadius.card > PiRadius.field)
        assertTrue(PiRadius.field > PiRadius.cardInner)
        assertEquals(PiRadius.cardInner, PiRadius.control)
        assertTrue(PiRadius.control > PiRadius.chip)
        assertTrue(PiRadius.chip > PiRadius.tag)
        assertTrue(PiRadius.cardGroupPressedInner > PiRadius.cardGroupInner)
    }

    @Test
    fun cardGroupPositionResolvesAllCardinalities() {
        assertEquals(PiCardGroupPosition.Single, PiCardGroupPosition.of(0, 1))
        assertEquals(PiCardGroupPosition.Top, PiCardGroupPosition.of(0, 2))
        assertEquals(PiCardGroupPosition.Bottom, PiCardGroupPosition.of(1, 2))
        assertEquals(PiCardGroupPosition.Top, PiCardGroupPosition.of(0, 4))
        assertEquals(PiCardGroupPosition.Middle, PiCardGroupPosition.of(1, 4))
        assertEquals(PiCardGroupPosition.Middle, PiCardGroupPosition.of(2, 4))
        assertEquals(PiCardGroupPosition.Bottom, PiCardGroupPosition.of(3, 4))
    }

    @Test
    fun primaryButtonContrastMeetsWcagAaFloor() {
        val palettes = listOf(PiPalette.Dark, PiPalette.Light)
        for (palette in palettes) {
            for (bg in listOf(palette.accent, palette.error, palette.success)) {
                val fg = palette.contrastOn(bg)
                val ratio = PiContrast.ratio(fg, bg)
                assertTrue(
                    "Expected contrast >= 4.5 for solid CTA on $bg, got $ratio",
                    ratio >= 4.5,
                )
            }
        }
    }
}
