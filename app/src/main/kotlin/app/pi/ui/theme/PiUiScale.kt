package app.pi.ui.theme

import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import kotlin.math.roundToInt

/**
 * Zero-restart in-app UI scale controller (`app.appearance.uiScale`).
 *
 * Replicates Android Developer Options "Smallest width" DPI scaling purely inside the app
 * by scaling Compose's [LocalDensity] and [LocalConfiguration] together from an unscaled
 * root baseline ([LocalPiBaseScaleSource]):
 *  - Default is `86%` (`411 / 480 ≈ 0.856`) so standard 411 dp phones get a 480 dp density
 *    out of the box, while 480 dp phones can set `100%` for native 1:1 parity.
 *  - Single source of truth is app-private `SharedPreferences` (`pi_ui_scale`), completely
 *    decoupled from Ubuntu / Termux `app-prefs.json` so dual-system switches never alter UI scale.
 *  - Read synchronously in `PiApplication.onCreate()` (< 0.1 ms) for zero frame-0 layout flash.
 */
object PiUiScale {
    private const val PREFS_NAME = "pi_ui_scale"
    private const val KEY_SCALE_PERCENT = "scale_percent"

    const val SETTING_KEY = "app.appearance.uiScale"
    const val DEFAULT_PERCENT = 86
    const val MIN_PERCENT = 70
    const val MAX_PERCENT = 120
    const val NATIVE_PERCENT = 100

    val PRESET_PERCENTS: List<Int> = listOf(75, DEFAULT_PERCENT, NATIVE_PERCENT, 110)

    var scalePercent: Int by mutableIntStateOf(DEFAULT_PERCENT)
        private set

    val scale: Float
        get() = scalePercent / 100f

    fun init(context: Context) {
        val app = context.applicationContext
        val saved = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_SCALE_PERCENT, DEFAULT_PERCENT)
        scalePercent = clampPercent(saved)
    }

    fun setScalePercent(context: Context, percent: Int) {
        val clamped = clampPercent(percent)
        scalePercent = clamped
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_SCALE_PERCENT, clamped)
            .apply()
    }

    fun clampPercent(percent: Int): Int = percent.coerceIn(MIN_PERCENT, MAX_PERCENT)

    fun parsePercent(raw: String?): Int {
        val cleaned = raw?.trim()?.removeSuffix("%")?.trim().orEmpty()
        if (cleaned.isEmpty()) return DEFAULT_PERCENT
        val parsed = cleaned.toIntOrNull()
            ?: cleaned.toFloatOrNull()?.takeIf { it.isFinite() }?.roundToInt()
            ?: return DEFAULT_PERCENT
        return clampPercent(parsed)
    }

    fun effectiveWidthDp(baseWidthDp: Int, percent: Int = scalePercent): Int {
        if (baseWidthDp <= 0) return baseWidthDp
        val factor = clampPercent(percent) / 100f
        return (baseWidthDp / factor).roundToInt().coerceAtLeast(1)
    }
}

/**
 * Scaled [Density] that preserves Android 14+ nonlinear font scaling (`FontScaleConverter`).
 *
 * `sp <-> dp` conversions delegate to the platform [base] density (keeping the nonlinear
 * accessibility curve intact), while `dp <-> px` uses `base.density * scale`.
 */
@Immutable
internal data class PiScaledDensity(
    val base: Density,
    val scale: Float,
) : Density {
    override val density: Float get() = base.density * scale
    override val fontScale: Float get() = base.fontScale
    override fun TextUnit.toDp(): Dp = with(base) { this@toDp.toDp() }
    override fun Dp.toSp(): TextUnit = with(base) { this@toSp.toSp() }
}

internal fun unwrapBaseDensity(density: Density): Density {
    var current = density
    while (current is PiScaledDensity) {
        current = current.base
    }
    return current
}

@Immutable
data class PiBaseScaleSource(
    val density: Density,
    val configuration: Configuration,
)

/**
 * Unscaled platform baseline captured once at `MainActivity.setContent` root.
 * Penetrates `Dialog` / `Popup` sub-compositions so [ProvidePiUiScale] is strictly idempotent.
 */
val LocalPiBaseScaleSource = staticCompositionLocalOf<PiBaseScaleSource?> { null }

internal fun buildScaledConfiguration(base: Configuration, scale: Float): Configuration =
    Configuration(base).apply {
        if (screenWidthDp != Configuration.SCREEN_WIDTH_DP_UNDEFINED) {
            screenWidthDp = (base.screenWidthDp / scale).roundToInt().coerceAtLeast(1)
        }
        if (screenHeightDp != Configuration.SCREEN_HEIGHT_DP_UNDEFINED) {
            screenHeightDp = (base.screenHeightDp / scale).roundToInt().coerceAtLeast(1)
        }
        if (smallestScreenWidthDp != Configuration.SMALLEST_SCREEN_WIDTH_DP_UNDEFINED) {
            smallestScreenWidthDp = (base.smallestScreenWidthDp / scale).roundToInt().coerceAtLeast(1)
        }
        if (densityDpi != Configuration.DENSITY_DPI_UNDEFINED) {
            densityDpi = (base.densityDpi * scale).roundToInt().coerceAtLeast(1)
        }
    }

/**
 * Captures the unscaled system [LocalDensity] and [LocalConfiguration] at the root of the
 * activity window so nested [ProvidePiUiScale] calls (including inside `Dialog` / `Popup`)
 * always scale exactly once.
 */
@Composable
fun ProvidePiBaseScaleSource(content: @Composable () -> Unit) {
    val rawDensity = unwrapBaseDensity(LocalDensity.current)
    val rawConfig = LocalConfiguration.current
    val source = remember(rawDensity, rawConfig) {
        PiBaseScaleSource(density = rawDensity, configuration = rawConfig)
    }
    CompositionLocalProvider(LocalPiBaseScaleSource provides source, content = content)
}

/**
 * Applies [scalePercent] (70..120) to [LocalDensity] and [LocalConfiguration] idempotently.
 */
@Composable
fun ProvidePiUiScale(
    scalePercent: Int = PiUiScale.scalePercent,
    content: @Composable () -> Unit,
) {
    val clamped = PiUiScale.clampPercent(scalePercent)
    val baseSource = LocalPiBaseScaleSource.current
    val baseDensity = baseSource?.density ?: unwrapBaseDensity(LocalDensity.current)
    val baseConfig = baseSource?.configuration ?: LocalConfiguration.current

    if (clamped == PiUiScale.NATIVE_PERCENT) {
        CompositionLocalProvider(
            LocalDensity provides baseDensity,
            LocalConfiguration provides baseConfig,
            content = content,
        )
        return
    }

    val scale = clamped / 100f
    val scaledDensity = remember(baseDensity, scale) { PiScaledDensity(baseDensity, scale) }
    val scaledConfig = remember(baseConfig, scale) { buildScaledConfiguration(baseConfig, scale) }

    CompositionLocalProvider(
        LocalDensity provides scaledDensity,
        LocalConfiguration provides scaledConfig,
        content = content,
    )
}
