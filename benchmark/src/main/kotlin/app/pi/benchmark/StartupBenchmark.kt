package app.pi.benchmark

import android.content.Intent
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Cold-start timing (TTID + TTFD via `ReportDrawnWhen`) and 120fps scroll frame-timing
 * benchmarks for `app.pi.MainActivity`.
 *
 * `StartupMode.COLD` kills the process between iterations so `startup()` measures the full
 * `PiApplication.onCreate` → `MainActivity.onCreate` → first meaningful `PiRoot` frame.
 * `scrollFrameTiming()` measures frame duration percentiles (P50 / P90 / P95 / P99) under
 * repeated fling gestures using [FrameTimingMetric].
 */
@RunWith(AndroidJUnit4::class)
class StartupBenchmark {

    @get:Rule
    val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun startup() = benchmarkRule.measureRepeated(
        packageName = "app.pi",
        metrics = listOf(StartupTimingMetric()),
        startupMode = StartupMode.COLD,
        iterations = 10,
    ) {
        pressHome()
        startActivityAndWait(
            Intent(Intent.ACTION_MAIN).apply {
                setClassName("app.pi", "app.pi.MainActivity")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            },
        )
    }

    @Test
    fun scrollFrameTiming() = benchmarkRule.measureRepeated(
        packageName = "app.pi",
        metrics = listOf(FrameTimingMetric()),
        startupMode = StartupMode.WARM,
        iterations = 5,
        setupBlock = {
            pressHome()
            startActivityAndWait(
                Intent(Intent.ACTION_MAIN).apply {
                    setClassName("app.pi", "app.pi.MainActivity")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                },
            )
            device.wait(Until.hasObject(By.pkg("app.pi")), 5_000L)
        },
    ) {
        val scrollable = device.findObject(By.scrollable(true))
        if (scrollable != null) {
            scrollable.setGestureMargin(device.displayWidth / 5)
            repeat(3) {
                scrollable.fling(Direction.UP)
                device.waitForIdle()
                scrollable.fling(Direction.DOWN)
                device.waitForIdle()
            }
        }
    }
}
