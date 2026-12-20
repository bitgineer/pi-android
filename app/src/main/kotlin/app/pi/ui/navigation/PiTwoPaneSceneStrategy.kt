package app.pi.ui.navigation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.scene.Scene
import androidx.navigation3.scene.SceneStrategy
import androidx.navigation3.scene.SceneStrategyScope
import app.pi.ui.theme.PiPanes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.PiWidthClass
import app.pi.ui.theme.piWidthClass

/**
 * First-class Jetpack Navigation 3 [SceneStrategy] for adaptive two-pane layouts
 * across Android 17 tablets, unfolded foldables, and desktop freeform windows.
 *
 * Instead of tearing down `NavDisplay` behind an `if (isTwoPane)` branch, this strategy
 * composes two live [NavEntry] destinations side-by-side inside a single Navigation 3 [Scene],
 * keeping both entries' `ViewModelStore` and `SaveableStateHolder` intact and letting
 * Navigation 3 compute predictive-back targets from [Scene.previousEntries].
 */
class PiTwoPaneSceneStrategy<T : Any>(
    private val enabled: Boolean,
    private val fixedListWidth: Dp? = null,
    private val listWeight: Float = 0.44f,
) : SceneStrategy<T> {

    override fun SceneStrategyScope<T>.calculateScene(entries: List<NavEntry<T>>): Scene<T>? {
        if (!enabled || entries.isEmpty()) return null

        val top = entries.last()
        val prev = entries.getOrNull(entries.lastIndex - 1)

        // Case 1: [..., listPane, detailPane] -> render both entries side-by-side.
        if (prev != null &&
            prev.metadata[ROLE_KEY] == PaneRole.List &&
            top.metadata[ROLE_KEY] == PaneRole.Detail
        ) {
            return PiTwoPaneScene(
                key = Pair(prev.contentKey, top.contentKey),
                listEntry = prev,
                detailEntry = top,
                previousEntries = entries.dropLast(1),
                fixedListWidth = fixedListWidth,
                listWeight = listWeight,
            )
        }

        // Case 2: [..., listPane] with a detail placeholder -> keep list anchored on left + placeholder on right.
        if (top.metadata[ROLE_KEY] == PaneRole.List) {
            @Suppress("UNCHECKED_CAST")
            val placeholder = top.metadata[PLACEHOLDER_KEY] as? (@Composable () -> Unit)
            if (placeholder != null) {
                return PiTwoPanePlaceholderScene(
                    key = Pair(top.contentKey, "placeholder"),
                    listEntry = top,
                    placeholder = placeholder,
                    previousEntries = entries.dropLast(1),
                    fixedListWidth = fixedListWidth,
                    listWeight = listWeight,
                )
            }
        }

        // Otherwise fall back to SinglePaneSceneStrategy (e.g., full-width routes or single Chat).
        return null
    }

    internal enum class PaneRole { List, Detail }

    companion object {
        private const val ROLE_KEY = "app.pi.nav3.paneRole"
        private const val PLACEHOLDER_KEY = "app.pi.nav3.detailPlaceholder"

        /** Marks a [NavEntry] as the primary/list pane in a two-pane Navigation 3 [Scene]. */
        fun listPane(
            detailPlaceholder: (@Composable () -> Unit)? = null,
        ): Map<String, Any> = buildMap {
            put(ROLE_KEY, PaneRole.List)
            if (detailPlaceholder != null) {
                put(PLACEHOLDER_KEY, detailPlaceholder)
            }
        }

        /** Marks a [NavEntry] as a detail pane that pairs with a preceding [listPane]. */
        fun detailPane(): Map<String, Any> = mapOf(ROLE_KEY to PaneRole.Detail)
    }
}

@Immutable
internal data class PiTwoPaneScene<T : Any>(
    override val key: Any,
    val listEntry: NavEntry<T>,
    val detailEntry: NavEntry<T>,
    override val previousEntries: List<NavEntry<T>>,
    val fixedListWidth: Dp?,
    val listWeight: Float,
) : Scene<T> {
    override val entries: List<NavEntry<T>> = listOf(listEntry, detailEntry)

    override val content: @Composable () -> Unit = {
        TwoPaneSceneFrame(
            fixedListWidth = fixedListWidth,
            listWeight = listWeight,
            list = { listEntry.Content() },
            detail = { detailEntry.Content() },
        )
    }
}

@Immutable
internal data class PiTwoPanePlaceholderScene<T : Any>(
    override val key: Any,
    val listEntry: NavEntry<T>,
    val placeholder: @Composable () -> Unit,
    override val previousEntries: List<NavEntry<T>>,
    val fixedListWidth: Dp?,
    val listWeight: Float,
) : Scene<T> {
    override val entries: List<NavEntry<T>> = listOf(listEntry)

    override val content: @Composable () -> Unit = {
        TwoPaneSceneFrame(
            fixedListWidth = fixedListWidth,
            listWeight = listWeight,
            list = { listEntry.Content() },
            detail = placeholder,
        )
    }
}

@Composable
private fun TwoPaneSceneFrame(
    fixedListWidth: Dp?,
    listWeight: Float,
    list: @Composable () -> Unit,
    detail: @Composable () -> Unit,
) {
    val clampedWeight = listWeight.coerceIn(0.25f, 0.70f)
    Row(Modifier.fillMaxSize()) {
        val listModifier = if (fixedListWidth != null) {
            Modifier.width(fixedListWidth).fillMaxHeight()
        } else {
            Modifier.weight(clampedWeight).fillMaxHeight()
        }
        Box(listModifier) {
            list()
        }
        Box(
            Modifier
                .width(PiSpacing.hairlineThin)
                .fillMaxHeight()
                .background(PiTheme.palette.borderMuted.copy(alpha = 0.55f)),
        )
        val detailModifier = if (fixedListWidth != null) {
            Modifier.weight(1f).fillMaxHeight()
        } else {
            Modifier.weight(1f - clampedWeight).fillMaxHeight()
        }
        Box(detailModifier) {
            detail()
        }
    }
}

/**
 * Remembers a [PiTwoPaneSceneStrategy] adapted to the live Compose 1.13 window width class.
 */
@Composable
fun <T : Any> rememberPiTwoPaneSceneStrategy(
    minWidthClass: PiWidthClass = PiWidthClass.Medium,
    useFixedListWidth: Boolean = false,
    listWeight: Float = 0.44f,
): PiTwoPaneSceneStrategy<T> {
    val widthClass = piWidthClass()
    val enabled = when (minWidthClass) {
        PiWidthClass.Compact -> true
        PiWidthClass.Medium -> widthClass.isTwoPane
        PiWidthClass.Expanded -> widthClass == PiWidthClass.Expanded
    }
    val fixedWidth = if (!useFixedListWidth) {
        null
    } else if (widthClass == PiWidthClass.Expanded) {
        PiPanes.listExpanded
    } else {
        PiPanes.listMedium
    }
    return remember(enabled, fixedWidth, listWeight) {
        PiTwoPaneSceneStrategy(
            enabled = enabled,
            fixedListWidth = fixedWidth,
            listWeight = listWeight,
        )
    }
}
