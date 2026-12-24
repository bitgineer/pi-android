package app.pi.bridge.studio

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioNativeRendererTest {

    @Test
    fun sampleTrack_interpolatesLinearAndEasedKeyframes() {
        val linear = listOf(
            StudioNativeRenderer.Keyframe(0L, 0f, StudioNativeRenderer.Easing.LINEAR),
            StudioNativeRenderer.Keyframe(1000L, 100f, StudioNativeRenderer.Easing.LINEAR),
        )
        assertEquals(0f, StudioNativeRenderer.sampleTrack(linear, -50L, 9f), 1e-4f)
        assertEquals(50f, StudioNativeRenderer.sampleTrack(linear, 500L, 9f), 1e-4f)
        assertEquals(100f, StudioNativeRenderer.sampleTrack(linear, 1500L, 9f), 1e-4f)

        val easeOut = listOf(
            StudioNativeRenderer.Keyframe(0L, 0f, StudioNativeRenderer.Easing.EASE_OUT_CUBIC),
            StudioNativeRenderer.Keyframe(1000L, 100f, StudioNativeRenderer.Easing.LINEAR),
        )
        val mid = StudioNativeRenderer.sampleTrack(easeOut, 500L, 0f)
        assertTrue("easeOutCubic midpoint should exceed linear midpoint: $mid", mid > 80f)

        val hold = listOf(
            StudioNativeRenderer.Keyframe(0L, 10f, StudioNativeRenderer.Easing.HOLD),
            StudioNativeRenderer.Keyframe(1000L, 90f, StudioNativeRenderer.Easing.LINEAR),
        )
        assertEquals(10f, StudioNativeRenderer.sampleTrack(hold, 999L, 0f), 1e-4f)
        assertEquals(90f, StudioNativeRenderer.sampleTrack(hold, 1000L, 0f), 1e-4f)
    }

    @Test
    fun framePts_isMonotonicAndMatchesFps() {
        assertEquals(0L, StudioNativeRenderer.framePtsNs(0, 60))
        assertEquals(1_000_000_000L, StudioNativeRenderer.framePtsNs(60, 60))
        assertEquals(33_333L, StudioNativeRenderer.framePtsUs(1, 30))
        assertTrue(StudioNativeRenderer.framePtsNs(2, 30) > StudioNativeRenderer.framePtsNs(1, 30))
    }

    @Test
    fun parseSceneJson_alignsDimensionsAndSortsKeyframes() {
        val json = JSONObject()
            .put("width", 1919)
            .put("height", 1079)
            .put("fps", 60)
            .put("durationMs", 2000)
            .put(
                "layers",
                JSONArray().put(
                    JSONObject()
                        .put("id", "title")
                        .put("kind", "text")
                        .put("text", "Hello")
                        .put(
                            "animAlpha",
                            JSONArray()
                                .put(JSONObject().put("timeMs", 500).put("value", 1.0))
                                .put(JSONObject().put("timeMs", 0).put("value", 0.0)),
                        ),
                ),
            )
        val spec = StudioNativeRenderer.parseSceneJson(json)
        assertEquals(1920, spec.width)
        assertEquals(1080, spec.height)
        assertEquals(120, spec.totalFrames)
        assertEquals(1, spec.layers.size)
        assertEquals(0L, spec.layers[0].animAlpha[0].timeMs)
        assertEquals(500L, spec.layers[0].animAlpha[1].timeMs)
    }

    @Test
    fun buildBenchmarkScene_producesExpected300Frame1080pScene() {
        val bench = StudioNativeRenderer.buildBenchmarkScene()
        assertEquals(1920, bench.width)
        assertEquals(1080, bench.height)
        assertEquals(30, bench.fps)
        assertEquals(300, bench.totalFrames)
        assertEquals(2, bench.layers.size)
        assertTrue(bench.enableOperatingRate)
    }
}
