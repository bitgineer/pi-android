package app.pi.ui.theme

import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.Alignment
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The width classes the app lays out for.
 *
 * The app had **no** adaptive layout at all: every screen was a single column
 * stretched to whatever width it was given. On a phone that is correct and on a
 * tablet, a foldable or a landscape phone it is a phone UI in a letterbox.
 *
 * Thresholds are the Material ones (600 / 840 dp), because they are what the
 * platform's own layouts and the window-size-class library assume, and because
 * "a number I picked" is not a reason to diverge from the ecosystem.
 */
enum class PiWidthClass {
    /** Phones in portrait. One pane, full width. */
    Compact,

    /** Large phones in landscape, small tablets. Two panes where the screen has a list. */
    Medium,

    /** Tablets, foldables unfolded, desktops. Two panes with a wider detail. */
    Expanded,
    ;

    /** True when a list/detail screen should show both panes at once. */
    val isTwoPane: Boolean get() = this != Compact
}

/** Pure Material window-width classifier (600 / 840 dp breakpoints) for unit testing and adaptive UI. */
internal fun classifyWindowWidth(widthDp: Int): PiWidthClass = when {
    widthDp < 600 -> PiWidthClass.Compact
    widthDp < 840 -> PiWidthClass.Medium
    else -> PiWidthClass.Expanded
}

/** Pure height classifier: windows shorter than 480 dp (landscape phones, split-screen) need compact chrome. */
internal fun isShortWindowHeight(heightDp: Int): Boolean = heightDp < 480

/**
 * Current window width in dp via Compose 1.13 [LocalWindowInfo.current.containerDpSize],
 * tracking Android 17 multi-window & desktop freeform resizing without legacy `LocalConfiguration`.
 */
@Composable
@ReadOnlyComposable
fun piWindowWidthDp(): Int {
    val w = LocalWindowInfo.current.containerDpSize.width.value.toInt()
    return if (w > 0) w else LocalConfiguration.current.screenWidthDp
}

/**
 * Current window height in dp via Compose 1.13 [LocalWindowInfo.current.containerDpSize].
 */
@Composable
@ReadOnlyComposable
fun piWindowHeightDp(): Int {
    val h = LocalWindowInfo.current.containerDpSize.height.value.toInt()
    return if (h > 0) h else LocalConfiguration.current.screenHeightDp
}

/** The current width class, reacting live to window resize and foldable posture changes. */
@Composable
@ReadOnlyComposable
fun piWidthClass(): PiWidthClass = classifyWindowWidth(piWindowWidthDp())

/** The current height class: a phone in landscape or split-screen is short, and dialogs/sheets adapt. */
@Composable
@ReadOnlyComposable
fun piIsShortWindow(): Boolean = isShortWindowHeight(piWindowHeightDp())

/** Pane metrics for the list/detail pattern. */
object PiPanes {
    /** The list pane's fixed width on [PiWidthClass.Medium]. */
    val listMedium: Dp = 320.dp

    /** The list pane's fixed width on [PiWidthClass.Expanded]. */
    val listExpanded: Dp = 380.dp

    /** A detail pane never gets narrower than this; below it, fall back to one pane. */
    val detailMin: Dp = 320.dp
}

/**
 * The list/detail scaffold.
 *
 * On [PiWidthClass.Compact] this is a plain swap — the detail replaces the list,
 * exactly as the app behaves today, so a phone's navigation is unchanged. On wider
 * windows both panes are on screen and the list keeps its own scroll, which is the
 * whole point: a tablet should not make you navigate back to see the list again.
 *
 * @param showDetail whether a detail is selected. On a one-pane window this decides
 *   which of the two is visible; on a two-pane window it only decides whether the
 *   detail pane has content.
 */
@Composable
fun PiTwoPane(
    showDetail: Boolean,
    modifier: Modifier = Modifier,
    list: @Composable (Modifier) -> Unit,
    detail: @Composable (Modifier) -> Unit,
) {
    val width = piWidthClass()
    if (!width.isTwoPane) {
        Box(modifier.fillMaxSize()) {
            if (showDetail) detail(Modifier.fillMaxSize()) else list(Modifier.fillMaxSize())
        }
        return
    }
    val listWidth = when (width) {
        PiWidthClass.Expanded -> PiPanes.listExpanded
        else -> PiPanes.listMedium
    }
    Row(modifier.fillMaxSize()) {
        list(
            Modifier
                .width(listWidth)
                .fillMaxHeight(),
        )
        Box(
            Modifier
                .width(PiSpacing.hairlineThin)
                .fillMaxHeight()
                .background(PiTheme.palette.borderMuted.copy(alpha = 0.55f)),
        )
        Box(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .fillMaxWidth(),
        ) {
            CompositionLocalProvider(
                LocalPiInDetailPane provides true,
                LocalPiSharedKey provides null,
            ) {
                detail(Modifier.fillMaxSize())
            }
        }
    }
}

/** True when rendering inside the right-hand detail pane of [PiTwoPane]. */
val LocalPiInDetailPane = compositionLocalOf { false }

/**
 * Calm centered placeholder shown in the right-hand detail pane of [PiTwoPane]
 * on wide screens before any item is selected, preventing a stark blank void.
 */
@Composable
fun PiTwoPaneEmptyDetail(
    scene: app.pi.ui.components.PiIllustrationScene,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        app.pi.ui.components.PiIllustration(scene = scene, width = 160.dp)
        Spacer(Modifier.height(18.dp))
        Text(
            text = title,
            style = app.pi.ui.components.PiType.sectionTitle,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = subtitle,
            style = app.pi.ui.components.PiType.caption,
            color = PiTheme.palette.muted,
            textAlign = TextAlign.Center,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
