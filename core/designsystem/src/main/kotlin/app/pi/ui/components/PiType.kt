package app.pi.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pi.ui.theme.PiTheme
import app.pi.ui.theme.numeric

/**
 * **The** type role table. Every piece of UI text in the app names one of these
 * roles; nothing picks a size by hand and nothing borrows an M3 slot.
 *
 * ## Why this object exists at all
 *
 * The app grew three parallel vocabularies for the same job:
 *
 *  - [app.pi.ui.theme.PiTextStyles] — the *font* layer: `meta` / `mono` /
 *    `monoSmall` / `prose` / `code`. It owns the family, the OpenType features
 *    and the four-step user size offset, and it is what the markdown renderer
 *    and the transcript read. It is **not** a role table: `meta` is "12sp in the
 *    UI face", which says nothing about whether it is a caption or a label.
 *  - M3's `Typography` — fifteen slots the theme fills in. A screen that wanted
 *    "a title" reached for `titleMedium` and a screen that wanted "a row title"
 *    reached for `bodyLarge`, so the same semantic ended up at 17/24 in one
 *    place and 15/23 in another.
 *  - this object — the roles that were already named, but only four of them.
 *
 * Three vocabularies means three answers to "how big is a row title", which is
 * exactly the drift this table ends. A role is now a **single value** that holds
 * everywhere it is used.
 *
 * ## The roles
 *
 * | role            | size / leading | weight | tracking | used for                          |
 * |-----------------|----------------|--------|----------|-----------------------------------|
 * | [display]       | 28 / 36        | 600    | −0.4     | boot screen, empty-state headline |
 * | [screenTitle]   | 20 / 28        | 600    | −0.3     | a screen's own title              |
 * | [sectionTitle]  | 17 / 24        | 600    | −0.2     | sheet / card / group heading      |
 * | [topBarTitle]   | 16 / 22        | 600    | −0.15    | the chat top bar's session title  |
 * | [rowTitle]      | 15 / 22        | 500    | 0        | a row's title                     |
 * | [prose]         | 16 / 26        | 400    | 0        | transcript body (human text)      |
 * | [body]          | 14 / 20        | 400    | 0        | UI body copy inside a card        |
 * | [caption]       | 13 / 18        | 400    | +0.1     | supporting explanation            |
 * | [chipLabel]     | 13 / 18        | 500    | +0.1     | text on a control                 |
 * | [label]         | 12 / 16        | 500    | +0.3     | the smallest tracked label        |
 * | [mono]          | 13 / 20        | 400    | 0        | paths, commands, machine text     |
 * | [monoSmall]     | 12 / 18        | 400    | 0        | dense machine text                |
 * | [code]          | 13.5 / 21      | 400    | 0        | fenced code and diffs             |
 *
 * ## Why the leading is not a multiple of 4 everywhere
 *
 * A strict 4dp baseline grid would want 20 / 24 / 28 / 32. The leadings here are
 * the ones the transcript, the settings rows and the markdown rhythm were tuned
 * against, and every one of them is a **measured** value: changing 22 to 20
 * changes the height of every row in the app, which is the one thing the
 * streaming transcript cannot absorb (its row heights are cached and its scroll
 * anchoring depends on them). New roles introduced by this table therefore sit on
 * the grid ([display] 36, [screenTitle] 28), and the existing ones keep their
 * measured leading. A role's leading is now written down in one place instead of
 * being re-derived at each call site, which is the part that was actually broken.
 *
 * ## Why tracking differs per role
 *
 * Optical tracking: the larger the size, the tighter the letters; the smaller and
 * more label-like, the looser. The numbers are small on purpose — tracking that is
 * visible *as* tracking is already wrong.
 *
 * Tracking is a **Latin** adjustment. CJK glyphs are full-width squares with no
 * side bearings to tighten, so the same −0.4sp on a Chinese headline opens visible
 * gaps between characters. Roles that are predominantly CJK in this app
 * ([prose], [body], [rowTitle]) therefore carry no tracking, and only the display
 * and label roles — where Latin words, numbers and symbols dominate — carry it.
 *
 * ## The size offset
 *
 * `app.appearance.fontSize` shifts every role by −1 / 0 / +1 / +2 sp. Roles are
 * never pinned to constants: pinning them would make a "larger" setting's heading
 * smaller than its own body text.
 */
object PiType {

    /**
     * Build a role from the app's UI face, carrying the user's size offset, the
     * precise font metrics (no font padding, centred leading, trimmed first/last
     * line) and the role's own optical settings.
     */
    @Composable
    @ReadOnlyComposable
    private fun role(
        size: Int,
        leading: Int,
        weight: FontWeight,
        tracking: Float = 0f,
        heading: Boolean = false,
    ): TextStyle {
        val shift = PiTheme.typography.fontSizeOffsetSp
        return PiTheme.text.meta.copy(
            fontSize = (size + shift).sp,
            lineHeight = (leading + shift).sp,
            fontWeight = weight,
            letterSpacing = tracking.sp,
            lineBreak = if (heading) LineBreak.Heading else LineBreak.Paragraph,
        )
    }

    /** 28/36 · 600 · −0.4 — boot screen and empty-state headline. */
    val display: TextStyle
        @Composable @ReadOnlyComposable get() = role(28, 36, FontWeight.SemiBold, tracking = -0.4f, heading = true)

    /** 20/28 · 600 · −0.3 — a screen's own title. */
    val screenTitle: TextStyle
        @Composable @ReadOnlyComposable get() = role(20, 28, FontWeight.SemiBold, tracking = -0.3f, heading = true)

    /** 17/24 · 600 · −0.2 — sheet head, card head, group heading, empty-state title. */
    val sectionTitle: TextStyle
        @Composable @ReadOnlyComposable get() = role(17, 24, FontWeight.SemiBold, tracking = -0.2f, heading = true)

    /** 16/22 · 600 · −0.15 — the chat top bar's session title (one step under [sectionTitle]). */
    val topBarTitle: TextStyle
        @Composable @ReadOnlyComposable get() = role(16, 22, FontWeight.SemiBold, tracking = -0.15f, heading = true)

    /** 15/22 · 500 — a row's title. */
    val rowTitle: TextStyle
        @Composable @ReadOnlyComposable get() = role(15, 22, FontWeight.Medium)

    /** 14/20 · 400 — UI body copy inside a card or a dialog. */
    val body: TextStyle
        @Composable @ReadOnlyComposable get() = role(14, 20, FontWeight.Normal)

    /** 13/18 · 400 · +0.1 — supporting explanation under a title. */
    val caption: TextStyle
        @Composable @ReadOnlyComposable get() = role(13, 18, FontWeight.Normal, tracking = 0.1f)

    /** 13/18 · 500 · +0.1 — text on a control (chips, segmented buttons, tabs). */
    val chipLabel: TextStyle
        @Composable @ReadOnlyComposable get() = role(13, 18, FontWeight.Medium, tracking = 0.1f)

    /** 12/16 · 500 · +0.3 — the smallest tracked label (badges, counts, overlines). */
    val label: TextStyle
        @Composable @ReadOnlyComposable get() = role(12, 16, FontWeight.Medium, tracking = 0.3f)

    /**
     * 16/26 · 400 — the transcript's human body.
     *
     * Delegates to [app.pi.ui.theme.PiTextStyles.prose] rather than rebuilding it,
     * because the markdown renderer, the selection scope and the row-height cache
     * all measure *that* style. A role that re-derived it would be a second answer
     * to the transcript's most measured number.
     */
    val prose: TextStyle
        @Composable @ReadOnlyComposable get() = PiTheme.text.prose

    /** 13/20 · 400 — paths, commands and other machine text in the UI face's monospace. */
    val mono: TextStyle
        @Composable @ReadOnlyComposable get() = PiTheme.text.mono

    /** 12/18 · 400 — dense machine text (tables, key bars, inline metadata). */
    val monoSmall: TextStyle
        @Composable @ReadOnlyComposable get() = PiTheme.text.monoSmall

    /** 13.5/21 · 400 — fenced code and diffs, with ligatures on. */
    val code: TextStyle
        @Composable @ReadOnlyComposable get() = PiTheme.text.code

    /**
     * Ticking numbers (status row counters, byte counts, timers): tabular numerals,
     * slashed zero, ligatures off — so a value that changes width never reflows.
     */
    val numeric: TextStyle
        @Composable @ReadOnlyComposable get() = PiTheme.text.numeric

    /**
     * [sectionTitle] under its historical name. Kept so the ~200 call sites that
     * already say `PiType.title` keep reading as "the heading role"; new code
     * should prefer the explicit name.
     */
    val title: TextStyle
        @Composable @ReadOnlyComposable get() = sectionTitle

    /** [label] under its historical name. */
    val meta: TextStyle
        @Composable @ReadOnlyComposable get() = PiTheme.text.meta
}

/**
 * Reading-width caps.
 *
 * A line of text that runs the full width of a tablet is unreadable at any size:
 * the eye loses the start of the next line. Prose is capped so that a wide window
 * gets a centred column instead of a 1200dp line, while a phone — whose width is
 * already under the cap — is left exactly as it was.
 */
object PiMeasure {
    /** ~34 CJK characters at [PiType.prose]'s 16sp, ~62 Latin characters. */
    val prose = 560.dp

    /** The narrower column for captions and secondary explanations. */
    val caption = 420.dp

    /** A dialog or sheet's content column. */
    val sheet = 640.dp
}
