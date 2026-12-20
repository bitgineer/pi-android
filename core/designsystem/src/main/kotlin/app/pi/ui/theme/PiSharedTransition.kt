package app.pi.ui.theme

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * The two scopes a shared element needs, carried together.
 *
 * A shared element is only possible when both sides of the transition are inside
 * the same [SharedTransitionLayout] **and** each side is inside its own
 * [AnimatedVisibilityScope] — the scope that knows when the two states are being
 * exchanged. Neither can be looked up from inside a leaf composable: they are owned
 * by the navigation structure. So they are provided from the navigation layer and
 * read where the surfaces are.
 *
 * @property shared the layout that both sides live in.
 * @property visibility the scope of the *current* content state.
 */
class PiSharedScope(
    val shared: SharedTransitionScope,
    val visibility: AnimatedVisibilityScope,
)

/**
 * The active shared-transition scopes, or `null` when the current layout cannot
 * host a shared element.
 *
 * `null` is not an error state — it is the normal case in two places:
 *
 *  - **A wide window.** The list and the detail are side by side, so nothing needs
 *    to travel: the row the user tapped is still on screen. There is no
 *    `AnimatedContent` and therefore no visibility scope, and providing one would
 *    be a lie.
 *  - **A surface that is not part of a transition** — a sheet, a dialog, a menu.
 *    These live in their own window, and a shared element cannot cross a window
 *    boundary.
 *
 * Every consumer must therefore treat `null` as "draw normally", never as "fail".
 */
val LocalPiSharedScope = staticCompositionLocalOf<PiSharedScope?> { null }

/**
 * The key of the route currently being transitioned **into**, so a top bar can mark
 * its own title without every screen having to be told which route it is.
 *
 * A screen's title is the natural shared element: it is the one thing that exists in
 * both states and that the user is tracking. Threading the key through twenty
 * screens' signatures to say "your title is the same object as that row" would be
 * twenty chances to get it wrong, so the key travels in a local instead.
 */
val LocalPiSharedKey = compositionLocalOf<String?> { null }
