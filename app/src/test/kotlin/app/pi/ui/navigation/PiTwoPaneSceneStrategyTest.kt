package app.pi.ui.navigation

import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.scene.SceneStrategyScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PiTwoPaneSceneStrategyTest {

    private fun entry(
        key: String,
        metadata: Map<String, Any> = emptyMap(),
    ): NavEntry<String> = NavEntry(
        key = key,
        contentKey = key,
        metadata = metadata,
    ) { }

    @Test
    fun compactWindow_alwaysFallsBackToSinglePane() {
        val strategy = PiTwoPaneSceneStrategy<String>(enabled = false)
        val scope = SceneStrategyScope<String>()
        val entries = listOf(
            entry("chat", PiTwoPaneSceneStrategy.listPane()),
            entry("workbench", PiTwoPaneSceneStrategy.detailPane()),
        )
        val scene = with(strategy) { scope.calculateScene(entries) }
        assertNull(scene)
    }

    @Test
    fun wideWindow_pairsListAndDetailEntriesAndPreservesPredictiveBackTarget() {
        val strategy = PiTwoPaneSceneStrategy<String>(enabled = true, listWeight = 0.5f)
        val scope = SceneStrategyScope<String>()
        val list = entry("chat", PiTwoPaneSceneStrategy.listPane())
        val detail = entry("workbench", PiTwoPaneSceneStrategy.detailPane())

        val scene = with(strategy) { scope.calculateScene(listOf(list, detail)) }
        assertNotNull(scene)
        assertTrue(scene is PiTwoPaneScene)
        val twoPane = scene as PiTwoPaneScene
        assertEquals(listOf(list, detail), twoPane.entries)
        assertEquals(listOf(list), twoPane.previousEntries)
    }

    @Test
    fun wideWindow_rendersListWithPlaceholderWhenOnlyListOnStack() {
        val strategy = PiTwoPaneSceneStrategy<String>(enabled = true)
        val scope = SceneStrategyScope<String>()
        val home = entry("home", PiTwoPaneSceneStrategy.listPane(detailPlaceholder = {}))

        val scene = with(strategy) { scope.calculateScene(listOf(home)) }
        assertNotNull(scene)
        assertTrue(scene is PiTwoPanePlaceholderScene)
        assertEquals(listOf(home), scene?.entries)
        assertEquals(emptyList<NavEntry<String>>(), scene?.previousEntries)
    }

    @Test
    fun wideWindow_unmarkedDetailRouteExpandsToFullSinglePane() {
        val strategy = PiTwoPaneSceneStrategy<String>(enabled = true)
        val scope = SceneStrategyScope<String>()
        val home = entry("home", PiTwoPaneSceneStrategy.listPane(detailPlaceholder = {}))
        val fullWidthResources = entry("resources")

        val scene = with(strategy) { scope.calculateScene(listOf(home, fullWidthResources)) }
        assertNull(scene)
    }
}
