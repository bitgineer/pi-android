package app.pi.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.pi.ui.theme.PiTheme

/**
 * The icon grammar: **five sizes, one tint rule, one hit-target rule.**
 *
 * Icons were the last thing in the UI that still chose its own numbers. A row's
 * leading icon was 17dp in settings, 18dp in the workspace and 20dp in the chat
 * top bar; a chip's icon was 14dp in one sheet and 16dp in the next. None of those
 * were wrong on their own, and all of them together are why two screens that do
 * the same thing do not look like the same app.
 *
 * ## The sizes
 *
 * | size                | glyph | box | used for                                  |
 * |---------------------|-------|-----|-------------------------------------------|
 * | [PiIconSize.Inline] | 14dp  | 16dp | inside a line of text, before a label      |
 * | [PiIconSize.Control]| 18dp  | 20dp | on a control: chips, buttons, tabs         |
 * | [PiIconSize.Row]    | 20dp  | 22dp | a list row's leading icon                  |
 * | [PiIconSize.Tile]   | 22dp  | 24dp | top bar, icon tiles, sheet headers         |
 * | [PiIconSize.Hero]   | 28dp  | 32dp | empty-state anchors, onboarding            |
 *
 * The **box** is what aligns: an icon is drawn inside a fixed box so that a row of
 * mixed icons shares one baseline and one optical centre, instead of each glyph
 * centring itself in whatever space it happens to get. The **glyph** is the optical
 * size inside it.
 *
 * ## The tint rule
 *
 * An icon is ink, not decoration: it takes the colour of the text it sits with.
 *  - inside text → `LocalContentColor` (inherit; never override)
 *  - standalone on a surface → [MaterialTheme.colorScheme.onSurfaceVariant]
 *  - de-emphasised → `PiTheme.palette.muted`
 *  - semantic (error / warning / success / accent) → that token, passed explicitly
 *
 * There is no "grey icon" default: an icon that is neither inherited nor semantic
 * is a bug, and this function makes it visible by not offering a grey.
 */
enum class PiIconSize(val box: Dp, val glyph: Dp) {
    Inline(box = 16.dp, glyph = 14.dp),
    Control(box = 20.dp, glyph = 18.dp),
    Row(box = 22.dp, glyph = 20.dp),
    Tile(box = 24.dp, glyph = 22.dp),
    Hero(box = 32.dp, glyph = 28.dp),
}

/** The semantic tone an icon can carry, or `null` for plain ink. */
@Composable
fun piIconTint(
    tone: Color? = null,
    deEmphasised: Boolean = false,
): Color = when {
    tone != null -> tone
    deEmphasised -> PiTheme.palette.muted
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

/**
 * One icon, at one of the five sizes.
 *
 * The glyph is drawn at the tier's size and **nothing else is added**: no wrapper
 * box, no padding, no extra layout node. An icon that sits in a row is measured by
 * the row, and a component that quietly grows an icon's box by 4 dp changes the
 * height of every row it appears in. Callers that need an optical box (an icon
 * tile, a button) already have one and pass it as [modifier].
 *
 * @param contentDescription `null` **only** when the icon is decorative and the
 *   text next to it already says what it means. An icon that is the only content
 *   of a tappable thing must have one so screen readers can announce it.
 */
@Composable
fun PiIcon(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    size: PiIconSize = PiIconSize.Control,
    tint: Color = LocalContentColor.current,
    contentDescription: String? = null,
) {
    Icon(
        imageVector = icon,
        contentDescription = contentDescription,
        tint = tint,
        modifier = modifier.size(size.glyph),
    )
}

