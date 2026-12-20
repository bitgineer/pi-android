package app.pi.ui.theme

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class PiUiScaleTest {

    @Test
    fun parsePercentClampsAndHandlesFormats() {
        assertEquals(PiUiScale.DEFAULT_PERCENT, PiUiScale.parsePercent(null))
        assertEquals(PiUiScale.DEFAULT_PERCENT, PiUiScale.parsePercent(""))
        assertEquals(PiUiScale.DEFAULT_PERCENT, PiUiScale.parsePercent("not-a-number"))
        assertEquals(86, PiUiScale.parsePercent("86"))
        assertEquals(100, PiUiScale.parsePercent("100%"))
        assertEquals(95, PiUiScale.parsePercent(" 95.4 "))
        assertEquals(PiUiScale.MIN_PERCENT, PiUiScale.parsePercent("40"))
        assertEquals(PiUiScale.MAX_PERCENT, PiUiScale.parsePercent("180"))
    }

    @Test
    fun effectiveWidthDpMatchesDeveloperOptionsMath() {
        assertEquals(478, PiUiScale.effectiveWidthDp(411, 86))
        assertEquals(480, PiUiScale.effectiveWidthDp(480, 100))
        assertEquals(587, PiUiScale.effectiveWidthDp(411, 70))
        assertEquals(343, PiUiScale.effectiveWidthDp(411, 120))
    }

    @Test
    fun scaledDensityPreservesNonlinearFontScaleConverter() {
        // Simulated Android 14+ nonlinear FontScaleConverter:
        // small text scales 1.5x, large text caps closer to 1.2x.
        val nonlinearBase = object : Density {
            override val density: Float = 3.0f
            override val fontScale: Float = 1.5f
            override fun TextUnit.toDp(): Dp = when {
                value <= 14f -> (value * 1.5f).dp
                else -> (value * 1.2f).dp
            }
            override fun Dp.toSp(): TextUnit = (value / 1.5f).sp
        }

        val scaled = PiScaledDensity(base = nonlinearBase, scale = 0.86f)
        assertEquals(3.0f * 0.86f, scaled.density, 1e-5f)
        assertEquals(1.5f, scaled.fontScale, 1e-5f)

        // dp -> px scales by 0.86
        with(scaled) {
            assertEquals(100f * 3.0f * 0.86f, 100.dp.toPx(), 1e-3f)
            // sp -> dp delegates to nonlinearBase, then dp -> px multiplies by base.density * 0.86
            assertEquals(14f * 1.5f, 14.sp.toDp().value, 1e-5f)
            assertEquals(24f * 1.2f, 24.sp.toDp().value, 1e-5f)
            assertEquals(14f * 1.5f * 3.0f * 0.86f, 14.sp.toPx(), 1e-3f)
            assertEquals(24f * 1.2f * 3.0f * 0.86f, 24.sp.toPx(), 1e-3f)
        }
    }

    @Test
    fun unwrapBaseDensityPreventsDoubleScaling() {
        val base = Density(density = 2.75f, fontScale = 1.0f)
        val once = PiScaledDensity(base, 0.86f)
        val twice = PiScaledDensity(once, 0.86f)
        assertSame(base, unwrapBaseDensity(base))
        assertSame(base, unwrapBaseDensity(once))
        assertSame(base, unwrapBaseDensity(twice))
    }
}
