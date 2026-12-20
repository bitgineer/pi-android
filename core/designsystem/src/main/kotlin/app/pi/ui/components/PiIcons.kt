package app.pi.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import com.composables.icons.lucide.Activity
import com.composables.icons.lucide.ArrowLeft
import com.composables.icons.lucide.ArrowLeftRight
import com.composables.icons.lucide.ArrowRight
import com.composables.icons.lucide.ArrowUp
import com.composables.icons.lucide.ArrowUpDown
import com.composables.icons.lucide.AtSign
import com.composables.icons.lucide.Bookmark
import com.composables.icons.lucide.Bot
import com.composables.icons.lucide.Braces
import com.composables.icons.lucide.Brain
import com.composables.icons.lucide.Camera
import com.composables.icons.lucide.Captions
import com.composables.icons.lucide.CaptionsOff
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronLeft
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.ChevronUp
import com.composables.icons.lucide.ChevronsDown
import com.composables.icons.lucide.ChevronsUp
import com.composables.icons.lucide.CircleAlert
import com.composables.icons.lucide.CircleCheck
import com.composables.icons.lucide.CirclePlay
import com.composables.icons.lucide.Clapperboard
import com.composables.icons.lucide.Clipboard
import com.composables.icons.lucide.Clock
import com.composables.icons.lucide.CloudDownload
import com.composables.icons.lucide.Code
import com.composables.icons.lucide.Copy
import com.composables.icons.lucide.CornerDownLeft
import com.composables.icons.lucide.CornerDownRight
import com.composables.icons.lucide.Cpu
import com.composables.icons.lucide.Delete
import com.composables.icons.lucide.Download
import com.composables.icons.lucide.Ellipsis
import com.composables.icons.lucide.EllipsisVertical
import com.composables.icons.lucide.Eraser
import com.composables.icons.lucide.ExternalLink
import com.composables.icons.lucide.Eye
import com.composables.icons.lucide.EyeOff
import com.composables.icons.lucide.FastForward
import com.composables.icons.lucide.File
import com.composables.icons.lucide.FilePen
import com.composables.icons.lucide.FileText
import com.composables.icons.lucide.FileUp
import com.composables.icons.lucide.Files
import com.composables.icons.lucide.Film
import com.composables.icons.lucide.Flag
import com.composables.icons.lucide.Folder
import com.composables.icons.lucide.FolderArchive
import com.composables.icons.lucide.FolderCog
import com.composables.icons.lucide.FolderOpen
import com.composables.icons.lucide.FolderPlus
import com.composables.icons.lucide.Gauge
import com.composables.icons.lucide.GitFork
import com.composables.icons.lucide.Globe
import com.composables.icons.lucide.Hand
import com.composables.icons.lucide.History
import com.composables.icons.lucide.Hourglass
import com.composables.icons.lucide.House
import com.composables.icons.lucide.Image
import com.composables.icons.lucide.ImageOff
import com.composables.icons.lucide.Images
import com.composables.icons.lucide.Info
import com.composables.icons.lucide.Key
import com.composables.icons.lucide.Keyboard
import com.composables.icons.lucide.KeyboardOff
import com.composables.icons.lucide.Layers
import com.composables.icons.lucide.Lightbulb
import com.composables.icons.lucide.Link
import com.composables.icons.lucide.List
import com.composables.icons.lucide.ListChecks
import com.composables.icons.lucide.LocateFixed
import com.composables.icons.lucide.LogOut
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Maximize2
import com.composables.icons.lucide.Megaphone
import com.composables.icons.lucide.Mic
import com.composables.icons.lucide.MicOff
import com.composables.icons.lucide.Minimize2
import com.composables.icons.lucide.Minus
import com.composables.icons.lucide.Moon
import com.composables.icons.lucide.Music
import com.composables.icons.lucide.Network
import com.composables.icons.lucide.NotebookPen
import com.composables.icons.lucide.Package
import com.composables.icons.lucide.PackageOpen
import com.composables.icons.lucide.Palette
import com.composables.icons.lucide.Paperclip
import com.composables.icons.lucide.Pause
import com.composables.icons.lucide.Pencil
import com.composables.icons.lucide.Play
import com.composables.icons.lucide.Plug
import com.composables.icons.lucide.Plus
import com.composables.icons.lucide.Power
import com.composables.icons.lucide.Printer
import com.composables.icons.lucide.Puzzle
import com.composables.icons.lucide.Quote
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.Rewind
import com.composables.icons.lucide.RotateCcw
import com.composables.icons.lucide.Scissors
import com.composables.icons.lucide.Search
import com.composables.icons.lucide.Server
import com.composables.icons.lucide.Settings
import com.composables.icons.lucide.Share2
import com.composables.icons.lucide.ShieldAlert
import com.composables.icons.lucide.ShieldCheck
import com.composables.icons.lucide.SlidersHorizontal
import com.composables.icons.lucide.Smartphone
import com.composables.icons.lucide.Sparkles
import com.composables.icons.lucide.Square
import com.composables.icons.lucide.SquareDashedBottom
import com.composables.icons.lucide.Sun
import com.composables.icons.lucide.Terminal
import com.composables.icons.lucide.TriangleAlert
import com.composables.icons.lucide.Trash2
import com.composables.icons.lucide.Volume2
import com.composables.icons.lucide.VolumeX
import com.composables.icons.lucide.WandSparkles
import com.composables.icons.lucide.WrapText
import com.composables.icons.lucide.Wrench
import com.composables.icons.lucide.X

/**
 * **The** icon set.
 *
 * ## Why not Material icons
 *
 * The app used `androidx.compose.material.icons`, and it used it two ways at once:
 * `Icons.Filled.*` in some screens and `Icons.Rounded.*` in others. Those are two
 * different families — different corner treatment, different optical weight, different
 * metaphor for the same concept (`Filled.ContentCopy` and `Rounded.ContentCopy` are
 * not the same drawing). The result is an app whose icons do not agree with each
 * other, which is the single loudest "this was assembled, not designed" signal a UI
 * can send.
 *
 * ## Why Lucide
 *
 * [Lucide](https://lucide.dev) (ISC) is one family with one construction rule: a 24 dp
 * grid, a uniform 2 dp stroke, round caps and round joins, and no filled variants.
 * That is the Linear / shadcn lineage, and it is what the rest of this UI already
 * argues for — hairlines, tonal surfaces, restrained ink. 1521 icons, so the set
 * never runs out of a metaphor.
 *
 * The trade is honest: Lucide has no solid glyphs, so the handful of places that
 * used a *filled* icon to mean "this is on" now need a tint or a container to carry
 * that state instead of the glyph. [PiIconTile] and the segmented control's raised
 * thumb already do exactly that, which is why the swap costs nothing there.
 *
 * ## Why a semantic layer instead of calling Lucide names directly
 *
 * Call sites say `PiIcons.Close`, not `Lucide.X`. Three reasons:
 *
 *  1. **The sweep is reviewable.** `Icons.Filled.Close` → `PiIcons.Close` is a
 *     meaning-preserving rename; `Icons.Filled.Close` → `Lucide.X` is not, and a
 *     128-icon sweep that changes names cannot be reviewed by reading the diff.
 *  2. **The metaphor stays stable.** `PiIcons.Backspace` keeps meaning "the key that
 *     deletes backwards" even though the drawing is Lucide's `Delete`.
 *  3. **The family is swappable.** Changing icon sets again is one file.
 *
 * ## Directional icons
 *
 * `androidx.compose.material.icons` has `Icons.AutoMirrored.*`, which flips a
 * directional glyph in RTL. Lucide has no such thing, and this app declares
 * `android:supportsRtl="true"` — so the mirroring is done here, in the six
 * directional entries below. They are `@Composable` getters because they read
 * [LocalLayoutDirection]; every other entry is a plain value and can be used
 * anywhere an `ImageVector` is expected.
 */
object PiIcons {

    // ---------------------------------------------------------------- actions --
    val Close: ImageVector get() = Lucide.X
    val Check: ImageVector get() = Lucide.Check
    val CheckCircle: ImageVector get() = Lucide.CircleCheck
    val Add: ImageVector get() = Lucide.Plus
    val Remove: ImageVector get() = Lucide.Minus
    val Search: ImageVector get() = Lucide.Search
    val Refresh: ImageVector get() = Lucide.RefreshCw
    val Replay: ImageVector get() = Lucide.RotateCcw
    val RestartAlt: ImageVector get() = Lucide.Power
    val Copy: ImageVector get() = Lucide.Copy
    val Paste: ImageVector get() = Lucide.Clipboard
    val Cut: ImageVector get() = Lucide.Scissors
    val SelectAll: ImageVector get() = Lucide.SquareDashedBottom
    val Share: ImageVector get() = Lucide.Share2
    val Download: ImageVector get() = Lucide.Download
    val Upload: ImageVector get() = Lucide.FileUp
    val SystemUpdate: ImageVector get() = Lucide.CloudDownload
    val Edit: ImageVector get() = Lucide.Pencil
    val Rename: ImageVector get() = Lucide.FilePen
    val EditNote: ImageVector get() = Lucide.NotebookPen
    val Draw: ImageVector get() = Lucide.Pencil
    val Delete: ImageVector get() = Lucide.Trash2
    val Backspace: ImageVector get() = Lucide.Delete
    val Print: ImageVector get() = Lucide.Printer
    val More: ImageVector get() = Lucide.EllipsisVertical
    val MoreHorizontal: ImageVector get() = Lucide.Ellipsis
    val Link: ImageVector get() = Lucide.Link
    val OpenInNew: ImageVector get() = Lucide.ExternalLink
    val OpenInFull: ImageVector get() = Lucide.Maximize2
    val Fullscreen: ImageVector get() = Lucide.Maximize2
    val Compress: ImageVector get() = Lucide.Minimize2
    val Sort: ImageVector get() = Lucide.ArrowUpDown
    val Swap: ImageVector get() = Lucide.ArrowLeftRight
    val Compare: ImageVector get() = Lucide.ArrowLeftRight
    val Tune: ImageVector get() = Lucide.SlidersHorizontal
    val Filter: ImageVector get() = Lucide.SlidersHorizontal
    val Logout: ImageVector get() = Lucide.LogOut
    val Flag: ImageVector get() = Lucide.Flag
    val Bookmark: ImageVector get() = Lucide.Bookmark
    val Touch: ImageVector get() = Lucide.Hand

    // ------------------------------------------------------------- disclosure --
    val ExpandMore: ImageVector get() = Lucide.ChevronDown
    val ExpandLess: ImageVector get() = Lucide.ChevronUp
    val ChevronDown: ImageVector get() = Lucide.ChevronDown
    val ChevronUp: ImageVector get() = Lucide.ChevronUp
    val UnfoldMore: ImageVector get() = Lucide.ChevronsDown
    val UnfoldLess: ImageVector get() = Lucide.ChevronsUp

    // ---------------------------------------------------------------- status --
    val Error: ImageVector get() = Lucide.CircleAlert
    val Warning: ImageVector get() = Lucide.TriangleAlert
    val Info: ImageVector get() = Lucide.Info
    val Announcement: ImageVector get() = Lucide.Megaphone
    val Verified: ImageVector get() = Lucide.ShieldCheck
    val ShieldAlert: ImageVector get() = Lucide.ShieldAlert
    val Schedule: ImageVector get() = Lucide.Clock
    val History: ImageVector get() = Lucide.History
    val Hourglass: ImageVector get() = Lucide.Hourglass
    val Timeline: ImageVector get() = Lucide.Activity
    val Gauge: ImageVector get() = Lucide.Gauge

    // ------------------------------------------------------------------ files --
    val File: ImageVector get() = Lucide.File
    val FileText: ImageVector get() = Lucide.FileText
    val FileCopy: ImageVector get() = Lucide.Files
    val Folder: ImageVector get() = Lucide.Folder
    val FolderOpen: ImageVector get() = Lucide.FolderOpen
    val FolderSpecial: ImageVector get() = Lucide.FolderCog
    val FolderZip: ImageVector get() = Lucide.FolderArchive
    val CreateNewFolder: ImageVector get() = Lucide.FolderPlus
    val Unarchive: ImageVector get() = Lucide.PackageOpen
    val Package: ImageVector get() = Lucide.Package
    val Tree: ImageVector get() = Lucide.GitFork

    // ----------------------------------------------------------------- media --
    val Image: ImageVector get() = Lucide.Image
    val ImageOff: ImageVector get() = Lucide.ImageOff
    val Gallery: ImageVector get() = Lucide.Images
    val Movie: ImageVector get() = Lucide.Film
    val Clapperboard: ImageVector get() = Lucide.Clapperboard
    val Audio: ImageVector get() = Lucide.Music
    val VolumeUp: ImageVector get() = Lucide.Volume2
    val VolumeOff: ImageVector get() = Lucide.VolumeX
    val Play: ImageVector get() = Lucide.Play
    val PlayCircle: ImageVector get() = Lucide.CirclePlay
    val Replay10: ImageVector get() = Lucide.Rewind
    val Forward10: ImageVector get() = Lucide.FastForward
    val Pause: ImageVector get() = Lucide.Pause
    val Stop: ImageVector get() = Lucide.Square
    val Captions: ImageVector get() = Lucide.Captions
    val CaptionsOff: ImageVector get() = Lucide.CaptionsOff
    val Camera: ImageVector get() = Lucide.Camera
    val Mic: ImageVector get() = Lucide.Mic
    val MicOff: ImageVector get() = Lucide.MicOff
    val Attach: ImageVector get() = Lucide.Paperclip

    // ------------------------------------------------------------------ chat --
    val Send: ImageVector get() = Lucide.ArrowUp
    val Mention: ImageVector get() = Lucide.AtSign
    val Quote: ImageVector get() = Lucide.Quote
    val Sparkles: ImageVector get() = Lucide.Sparkles
    val Magic: ImageVector get() = Lucide.WandSparkles
    val Bot: ImageVector get() = Lucide.Bot
    val Brain: ImageVector get() = Lucide.Brain

    // -------------------------------------------------------------- settings --
    val Settings: ImageVector get() = Lucide.Settings
    val Build: ImageVector get() = Lucide.Wrench
    val Terminal: ImageVector get() = Lucide.Terminal
    val Code: ImageVector get() = Lucide.Code
    val Data: ImageVector get() = Lucide.Braces
    val Extension: ImageVector get() = Lucide.Puzzle
    val Plug: ImageVector get() = Lucide.Plug
    val Layers: ImageVector get() = Lucide.Layers
    val Network: ImageVector get() = Lucide.Network
    val Server: ImageVector get() = Lucide.Server
    val Memory: ImageVector get() = Lucide.Cpu
    val Phone: ImageVector get() = Lucide.Smartphone
    val Key: ImageVector get() = Lucide.Key
    val Home: ImageVector get() = Lucide.House
    val Checklist: ImageVector get() = Lucide.ListChecks
    val List: ImageVector get() = Lucide.List
    val WrapText: ImageVector get() = Lucide.WrapText
    val Keyboard: ImageVector get() = Lucide.Keyboard
    val KeyboardHide: ImageVector get() = Lucide.KeyboardOff
    val Language: ImageVector get() = Lucide.Globe
    val Palette: ImageVector get() = Lucide.Palette
    val DarkMode: ImageVector get() = Lucide.Moon
    val LightMode: ImageVector get() = Lucide.Sun
    val Lightbulb: ImageVector get() = Lucide.Lightbulb
    val Cleaning: ImageVector get() = Lucide.Eraser
    val Visibility: ImageVector get() = Lucide.Eye
    val VisibilityOff: ImageVector get() = Lucide.EyeOff
    val Locate: ImageVector get() = Lucide.LocateFixed

    // ------------------------------------------------------------ directional --
    // These six mirror in RTL, the way `Icons.AutoMirrored.*` did. They are
    // @Composable because they read the layout direction; everything above is a
    // plain value usable in any context.

    val ArrowBack: ImageVector
        @Composable @ReadOnlyComposable
        get() = if (LocalLayoutDirection.current == LayoutDirection.Rtl) Lucide.ArrowRight else Lucide.ArrowLeft

    val ArrowForward: ImageVector
        @Composable @ReadOnlyComposable
        get() = if (LocalLayoutDirection.current == LayoutDirection.Rtl) Lucide.ArrowLeft else Lucide.ArrowRight

    val ChevronLeft: ImageVector
        @Composable @ReadOnlyComposable
        get() = if (LocalLayoutDirection.current == LayoutDirection.Rtl) Lucide.ChevronRight else Lucide.ChevronLeft

    val ChevronRight: ImageVector
        @Composable @ReadOnlyComposable
        get() = if (LocalLayoutDirection.current == LayoutDirection.Rtl) Lucide.ChevronLeft else Lucide.ChevronRight

    val Enter: ImageVector
        @Composable @ReadOnlyComposable
        get() = if (LocalLayoutDirection.current == LayoutDirection.Rtl) Lucide.CornerDownRight else Lucide.CornerDownLeft

    val ArrowUp: ImageVector get() = Lucide.ArrowUp
}
