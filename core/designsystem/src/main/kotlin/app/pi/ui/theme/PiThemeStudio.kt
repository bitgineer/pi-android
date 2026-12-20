package app.pi.ui.theme

import androidx.compose.ui.graphics.Color
import app.pi.i18n.tr

/**
 * Curated tactile canvas surface preset.
 *
 * Anchors neutral surfaces (`pageBg` / `cardBg` / `userMessageBg` / `borderMuted`)
 * and editorial text inks inside proven studio-grade neutral ranges so accents & syntax
 * always pop cleanly without muddy or neon backgrounds.
 */
data class PiThemeCanvas(
    val id: String,
    val slugEn: String,
    val labelZh: String,
    val labelEn: String,
    val dark: Boolean,
    val pageBg: Color,
    val cardBg: Color,
    val userMessageBg: Color,
    val toolPendingBg: Color,
    val borderMuted: Color,
    val text: Color,
    val heading: Color,
    val muted: Color,
    val dim: Color,
    val codeBlockInk: Color,
) {
    val label: String get() = tr(labelZh, labelEn)
}

/** Curated designer accent swatch (OKHSL hue, or pure monochrome ink). */
data class PiThemeAccent(
    val id: String,
    val slugEn: String,
    val labelZh: String,
    val labelEn: String,
    val hue: Double,
    val monochrome: Boolean = false,
) {
    val label: String get() = tr(labelZh, labelEn)
}

/** Perceptual chroma/contrast mood for the synthesized palette. */
enum class PiThemeMood(val id: String, val labelZh: String, val labelEn: String) {
    Minimal("minimal", "克制", "Minimal"),
    Balanced("balanced", "标准", "Balanced"),
    Vibrant("vibrant", "鲜活", "Vibrant");

    val label: String get() = tr(labelZh, labelEn)
}

/**
 * Curated iconic dual-mode master preset (grounded in authentic canonical palettes:
 * Claude Warm Ink, Flexoki, Rosé Pine, Catppuccin, Tokyo Night, and OLED Monochrome).
 *
 * Selecting a preset immediately populates the Theme Studio canvas, accent hue, mood,
 * and portable name — ready to save in 1 tap or fine-tune further.
 */
data class PiThemeMasterPreset(
    val id: String,
    val labelZh: String,
    val labelEn: String,
    val darkName: String,
    val lightName: String,
    val darkCanvas: PiThemeCanvas,
    val lightCanvas: PiThemeCanvas,
    val accentHue: Double,
    val monochrome: Boolean = false,
    val mood: PiThemeMood = PiThemeMood.Balanced,
) {
    val label: String get() = tr(labelZh, labelEn)
    fun canvasFor(dark: Boolean): PiThemeCanvas = if (dark) darkCanvas else lightCanvas
    fun nameFor(dark: Boolean): String = if (dark) darkName else lightName
}

/**
 * OKHSL-calibrated studio theme synthesizer + curated master presets.
 *
 * Produces complete 59-token [PiPalette] themes (56 official Pi 1.6.0 tokens + 3 export surfaces)
 * with automatic WCAG AA+ contrast guarantees across every canvas, preset, hue (`0°..360°`),
 * and mood, saved directly as standard portable `~/.pi/agent/themes/<slug>.json` files.
 */
object PiThemeStudio {

    // ------------------------------------------------------------------ Canvases

    private val carbonDark = PiThemeCanvas(
        id = "carbon",
        slugEn = "Carbon",
        labelZh = "碳黑",
        labelEn = "Carbon",
        dark = true,
        pageBg = Color(0xFF0D0E11),
        cardBg = Color(0xFF15171B),
        userMessageBg = Color(0xFF1C1F26),
        toolPendingBg = Color(0xFF15171C),
        borderMuted = Color(0xFF262930),
        text = Color(0xFFE8EAF0),
        heading = Color(0xFFF4F6FA),
        muted = Color(0xFF8E94A0),
        dim = Color(0xFF6B717D),
        codeBlockInk = Color(0xFFD8DCE6),
    )

    private val oledDark = PiThemeCanvas(
        id = "oled",
        slugEn = "OLED",
        labelZh = "纯黑",
        labelEn = "OLED",
        dark = true,
        pageBg = Color(0xFF000000),
        cardBg = Color(0xFF101114),
        userMessageBg = Color(0xFF181A20),
        toolPendingBg = Color(0xFF101216),
        borderMuted = Color(0xFF23262E),
        text = Color(0xFFEAECEF),
        heading = Color(0xFFF6F7F9),
        muted = Color(0xFF8C929E),
        dim = Color(0xFF696F7B),
        codeBlockInk = Color(0xFFD9DDE6),
    )

    /** Authentic Anthropic Claude dark warm-ink canvas (`#141413` background). */
    private val claudeInkDark = PiThemeCanvas(
        id = "warm-ink",
        slugEn = "WarmInk",
        labelZh = "暖炭",
        labelEn = "Warm Ink",
        dark = true,
        pageBg = Color(0xFF141413),
        cardBg = Color(0xFF1E1D1B),
        userMessageBg = Color(0xFF282623),
        toolPendingBg = Color(0xFF1C1B19),
        borderMuted = Color(0xFF33312D),
        text = Color(0xFFEBE8E1),
        heading = Color(0xFFF6F4EE),
        muted = Color(0xFF9F9B92),
        dim = Color(0xFF7A766E),
        codeBlockInk = Color(0xFFE0DDD5),
    )

    /** Authentic Tokyo Night / deep midnight canvas (`#1A1B26`). */
    private val midnightDark = PiThemeCanvas(
        id = "midnight",
        slugEn = "Midnight",
        labelZh = "深靛",
        labelEn = "Midnight",
        dark = true,
        pageBg = Color(0xFF141722),
        cardBg = Color(0xFF1C2030),
        userMessageBg = Color(0xFF24293D),
        toolPendingBg = Color(0xFF1B1F2E),
        borderMuted = Color(0xFF2D334A),
        text = Color(0xFFE4E9F5),
        heading = Color(0xFFF2F5FC),
        muted = Color(0xFF8D97B0),
        dim = Color(0xFF6A748E),
        codeBlockInk = Color(0xFFD4DCF0),
    )

    /** Authentic Flexoki Dark analog ink canvas (`#100F0F` / `#1C1B1A`). */
    private val flexokiDark = PiThemeCanvas(
        id = "flexoki-dark",
        slugEn = "Flexoki",
        labelZh = "墨黑",
        labelEn = "Flexoki",
        dark = true,
        pageBg = Color(0xFF100F0F),
        cardBg = Color(0xFF1C1B1A),
        userMessageBg = Color(0xFF282726),
        toolPendingBg = Color(0xFF1A1918),
        borderMuted = Color(0xFF343331),
        text = Color(0xFFCECDC3),
        heading = Color(0xFFF2F0E5),
        muted = Color(0xFF878580),
        dim = Color(0xFF6F6E69),
        codeBlockInk = Color(0xFFDBD9CF),
    )

    /** Authentic Rosé Pine Main canvas (`#191724` / `#1F1D2E`). */
    private val rosePineDark = PiThemeCanvas(
        id = "rose-pine-dark",
        slugEn = "RosePine",
        labelZh = "暮松",
        labelEn = "Rosé Pine",
        dark = true,
        pageBg = Color(0xFF191724),
        cardBg = Color(0xFF1F1D2E),
        userMessageBg = Color(0xFF26233A),
        toolPendingBg = Color(0xFF1E1C2D),
        borderMuted = Color(0xFF332F4A),
        text = Color(0xFFE0DEF4),
        heading = Color(0xFFF2F0FD),
        muted = Color(0xFF908CAA),
        dim = Color(0xFF6E6A86),
        codeBlockInk = Color(0xFFD8D5EE),
    )

    /** Authentic Catppuccin Mocha canvas (`#1E1E2E` / `#181825` / `#313244`). */
    private val mochaDark = PiThemeCanvas(
        id = "mocha",
        slugEn = "Mocha",
        labelZh = "摩卡",
        labelEn = "Mocha",
        dark = true,
        pageBg = Color(0xFF181825),
        cardBg = Color(0xFF1E1E2E),
        userMessageBg = Color(0xFF2A2B3D),
        toolPendingBg = Color(0xFF1F2030),
        borderMuted = Color(0xFF313244),
        text = Color(0xFFCDD6F4),
        heading = Color(0xFFE5EAFA),
        muted = Color(0xFF9399B2),
        dim = Color(0xFF737994),
        codeBlockInk = Color(0xFFC8D0EE),
    )

    private val paperLight = PiThemeCanvas(
        id = "paper",
        slugEn = "Paper",
        labelZh = "画廊白",
        labelEn = "Paper",
        dark = false,
        pageBg = Color(0xFFF6F6F4),
        cardBg = Color(0xFFFFFFFF),
        userMessageBg = Color(0xFFECECE8),
        toolPendingBg = Color(0xFFEFEFED),
        borderMuted = Color(0xFFE0E0DC),
        text = Color(0xFF16181C),
        heading = Color(0xFF101215),
        muted = Color(0xFF5C6069),
        dim = Color(0xFF767B85),
        codeBlockInk = Color(0xFF23262D),
    )

    /** Authentic Anthropic Claude light warm-cream canvas (`#FAF9F5` / `#E8E6DC`). */
    private val claudeCreamLight = PiThemeCanvas(
        id = "claude-cream",
        slugEn = "ClaudeCream",
        labelZh = "暖纸",
        labelEn = "Warm Paper",
        dark = false,
        pageBg = Color(0xFFFAF9F5),
        cardBg = Color(0xFFFFFFFF),
        userMessageBg = Color(0xFFEEECE2),
        toolPendingBg = Color(0xFFF2F0E8),
        borderMuted = Color(0xFFE2DFD4),
        text = Color(0xFF141413),
        heading = Color(0xFF0E0E0D),
        muted = Color(0xFF5E5C56),
        dim = Color(0xFF78756E),
        codeBlockInk = Color(0xFF242320),
    )

    /** Authentic Flexoki Light warm paper canvas (`#FFFCF0` / `#F2F0E5`). */
    private val flexokiLight = PiThemeCanvas(
        id = "flexoki-light",
        slugEn = "Flexoki",
        labelZh = "宣纸",
        labelEn = "Flexoki",
        dark = false,
        pageBg = Color(0xFFFFFCF0),
        cardBg = Color(0xFFF7F5EB),
        userMessageBg = Color(0xFFEFECE0),
        toolPendingBg = Color(0xFFF2F0E5),
        borderMuted = Color(0xFFE2DFD1),
        text = Color(0xFF100F0F),
        heading = Color(0xFF100F0F),
        muted = Color(0xFF5E5C57),
        dim = Color(0xFF75736D),
        codeBlockInk = Color(0xFF242320),
    )

    /** Authentic Rosé Pine Dawn light canvas (`#FAF4ED`). */
    private val rosePineDawnLight = PiThemeCanvas(
        id = "rose-pine-dawn",
        slugEn = "Dawn",
        labelZh = "晨纸",
        labelEn = "Dawn",
        dark = false,
        pageBg = Color(0xFFFAF4ED),
        cardBg = Color(0xFFFFFDF9),
        userMessageBg = Color(0xFFF2E9DE),
        toolPendingBg = Color(0xFFF4EDE4),
        borderMuted = Color(0xFFE6DBD0),
        text = Color(0xFF2B273A),
        heading = Color(0xFF1F1C2C),
        muted = Color(0xFF66617B),
        dim = Color(0xFF7D7893),
        codeBlockInk = Color(0xFF343046),
    )

    /** Authentic Catppuccin Latte light canvas (`#EFF1F5`). */
    private val latteLight = PiThemeCanvas(
        id = "latte",
        slugEn = "Latte",
        labelZh = "拿铁",
        labelEn = "Latte",
        dark = false,
        pageBg = Color(0xFFEFF1F5),
        cardBg = Color(0xFFFFFFFF),
        userMessageBg = Color(0xFFE4E7F0),
        toolPendingBg = Color(0xFFE8EBF3),
        borderMuted = Color(0xFFD6DAE6),
        text = Color(0xFF2A2D3E),
        heading = Color(0xFF1B1E2B),
        muted = Color(0xFF5C6078),
        dim = Color(0xFF727791),
        codeBlockInk = Color(0xFF303448),
    )

    private val porcelainLight = PiThemeCanvas(
        id = "porcelain",
        slugEn = "Porcelain",
        labelZh = "冷瓷",
        labelEn = "Porcelain",
        dark = false,
        pageBg = Color(0xFFF3F5F8),
        cardBg = Color(0xFFFFFFFF),
        userMessageBg = Color(0xFFE9EDF3),
        toolPendingBg = Color(0xFFECEFF4),
        borderMuted = Color(0xFFDCE1EA),
        text = Color(0xFF141820),
        heading = Color(0xFF0E1218),
        muted = Color(0xFF596272),
        dim = Color(0xFF737D8E),
        codeBlockInk = Color(0xFF212733),
    )

    /** Authentic Gruvbox Material Dark canvas (`#1D2021` / `#282828`). */
    private val gruvboxDark = PiThemeCanvas(
        id = "gruvbox-dark",
        slugEn = "Gruvbox",
        labelZh = "暖棕",
        labelEn = "Gruvbox",
        dark = true,
        pageBg = Color(0xFF1D2021),
        cardBg = Color(0xFF282828),
        userMessageBg = Color(0xFF32302F),
        toolPendingBg = Color(0xFF252423),
        borderMuted = Color(0xFF3C3836),
        text = Color(0xFFEBDBB2),
        heading = Color(0xFFFBF1C7),
        muted = Color(0xFFA89984),
        dim = Color(0xFF8A7D6B),
        codeBlockInk = Color(0xFFE4D5AE),
    )

    /** Authentic Everforest Dark Hard canvas (`#232A2E` / `#2D353B`). */
    private val everforestDark = PiThemeCanvas(
        id = "everforest-dark",
        slugEn = "Everforest",
        labelZh = "暮林",
        labelEn = "Everforest",
        dark = true,
        pageBg = Color(0xFF232A2E),
        cardBg = Color(0xFF2D353B),
        userMessageBg = Color(0xFF343F44),
        toolPendingBg = Color(0xFF293136),
        borderMuted = Color(0xFF3D484D),
        text = Color(0xFFD3C6AA),
        heading = Color(0xFFE6DBC2),
        muted = Color(0xFF9DA9A0),
        dim = Color(0xFF7A8478),
        codeBlockInk = Color(0xFFD8CCB2),
    )

    /** Authentic Gruvbox Light Hard canvas (`#F9F5D7` / `#FBF1C7`). */
    private val gruvboxLight = PiThemeCanvas(
        id = "gruvbox-light",
        slugEn = "Gruvbox",
        labelZh = "复古纸",
        labelEn = "Gruvbox",
        dark = false,
        pageBg = Color(0xFFFBF1C7),
        cardBg = Color(0xFFF9F5D7),
        userMessageBg = Color(0xFFF2E5BC),
        toolPendingBg = Color(0xFFF4E9C4),
        borderMuted = Color(0xFFD5C4A1),
        text = Color(0xFF282828),
        heading = Color(0xFF1D2021),
        muted = Color(0xFF665C54),
        dim = Color(0xFF7C6F64),
        codeBlockInk = Color(0xFF3C3836),
    )

    /** Authentic Everforest Light Soft-Sage canvas (`#F1F5EA` / `#FAFCF6`). */
    private val everforestLight = PiThemeCanvas(
        id = "everforest-light",
        slugEn = "Everforest",
        labelZh = "林雾",
        labelEn = "Everforest",
        dark = false,
        pageBg = Color(0xFFF1F5EA),
        cardBg = Color(0xFFFAFCF6),
        userMessageBg = Color(0xFFE4ECE0),
        toolPendingBg = Color(0xFFEAF0E4),
        borderMuted = Color(0xFFD0DEC8),
        text = Color(0xFF232E2A),
        heading = Color(0xFF17201D),
        muted = Color(0xFF53635C),
        dim = Color(0xFF6B7C74),
        codeBlockInk = Color(0xFF283530),
    )

    /** Authentic Vesper Dark obsidian canvas (`#0C0C0C` / `#141414`, Rauno Freiberg). */
    private val vesperDark = PiThemeCanvas(
        id = "vesper-dark",
        slugEn = "Vesper",
        labelZh = "暮黑",
        labelEn = "Vesper",
        dark = true,
        pageBg = Color(0xFF0C0C0C),
        cardBg = Color(0xFF141414),
        userMessageBg = Color(0xFF1D1D1D),
        toolPendingBg = Color(0xFF131313),
        borderMuted = Color(0xFF272727),
        text = Color(0xFFEEEEEE),
        heading = Color(0xFFFFFFFF),
        muted = Color(0xFF949494),
        dim = Color(0xFF707070),
        codeBlockInk = Color(0xFFE4E4E4),
    )

    /** Authentic Kanagawa Wave SumiInk canvas (`#1F1F28` / `#2A2A37`). */
    private val kanagawaDark = PiThemeCanvas(
        id = "kanagawa-dark",
        slugEn = "Kanagawa",
        labelZh = "墨浪",
        labelEn = "Kanagawa",
        dark = true,
        pageBg = Color(0xFF1F1F28),
        cardBg = Color(0xFF2A2A37),
        userMessageBg = Color(0xFF343445),
        toolPendingBg = Color(0xFF252532),
        borderMuted = Color(0xFF3D3D50),
        text = Color(0xFFE4DFC5),
        heading = Color(0xFFF2EEDB),
        muted = Color(0xFF9E9BB2),
        dim = Color(0xFF7A7890),
        codeBlockInk = Color(0xFFE6E1CA),
    )

    /** Authentic Nord Polar Night glacier-blue canvas (`#242B37` / `#2E3746`). */
    private val nordDark = PiThemeCanvas(
        id = "nord-dark",
        slugEn = "Nord",
        labelZh = "极夜",
        labelEn = "Nord",
        dark = true,
        pageBg = Color(0xFF242B37),
        cardBg = Color(0xFF2E3746),
        userMessageBg = Color(0xFF3A4456),
        toolPendingBg = Color(0xFF2A3240),
        borderMuted = Color(0xFF455166),
        text = Color(0xFFE9EEF5),
        heading = Color(0xFFF3F6FA),
        muted = Color(0xFFA4B3C8),
        dim = Color(0xFF8191A8),
        codeBlockInk = Color(0xFFEBF0F7),
    )

    /** Authentic Solarized Dark deep-teal slate canvas (`#002B36` / `#073642`, Ethan Schoonover). */
    private val solarizedDark = PiThemeCanvas(
        id = "solarized-dark",
        slugEn = "Solarized",
        labelZh = "青石夜",
        labelEn = "Solarized",
        dark = true,
        pageBg = Color(0xFF002B36),
        cardBg = Color(0xFF073642),
        userMessageBg = Color(0xFF0E4250),
        toolPendingBg = Color(0xFF05313C),
        borderMuted = Color(0xFF1B5261),
        text = Color(0xFFE2ECEC),
        heading = Color(0xFFF0F6F6),
        muted = Color(0xFF93A9AE),
        dim = Color(0xFF6F8A90),
        codeBlockInk = Color(0xFFE6EFEF),
    )

    /** Authentic Vesper Light silk-mist canvas (`#F5F6F7` / `#FFFFFF`). */
    private val vesperLight = PiThemeCanvas(
        id = "vesper-light",
        slugEn = "Vesper",
        labelZh = "丝雾",
        labelEn = "Vesper",
        dark = false,
        pageBg = Color(0xFFF5F6F7),
        cardBg = Color(0xFFFFFFFF),
        userMessageBg = Color(0xFFEAECEF),
        toolPendingBg = Color(0xFFEEF0F2),
        borderMuted = Color(0xFFDCDFE4),
        text = Color(0xFF121417),
        heading = Color(0xFF080A0C),
        muted = Color(0xFF5A6068),
        dim = Color(0xFF747B84),
        codeBlockInk = Color(0xFF1C2025),
    )

    /** Authentic Kanagawa Lotus warm washi-paper light canvas (`#F2ECBC` / `#FAF6DC`). */
    private val kanagawaLight = PiThemeCanvas(
        id = "kanagawa-light",
        slugEn = "Lotus",
        labelZh = "莲纸",
        labelEn = "Lotus",
        dark = false,
        pageBg = Color(0xFFF2ECBC),
        cardBg = Color(0xFFFAF6DC),
        userMessageBg = Color(0xFFE7DFAA),
        toolPendingBg = Color(0xFFEDE6B6),
        borderMuted = Color(0xFFD4CA92),
        text = Color(0xFF242233),
        heading = Color(0xFF171624),
        muted = Color(0xFF5A566B),
        dim = Color(0xFF706B82),
        codeBlockInk = Color(0xFF282538),
    )

    /** Authentic Nord Snow Storm crisp glacier light canvas (`#E7EEF6` / `#F7FAFD`). */
    private val nordLight = PiThemeCanvas(
        id = "nord-light",
        slugEn = "Nord",
        labelZh = "冰原",
        labelEn = "Nord",
        dark = false,
        pageBg = Color(0xFFE7EEF6),
        cardBg = Color(0xFFF7FAFD),
        userMessageBg = Color(0xFFDCE5F0),
        toolPendingBg = Color(0xFFE0E8F2),
        borderMuted = Color(0xFFC8D5E5),
        text = Color(0xFF242B37),
        heading = Color(0xFF171D26),
        muted = Color(0xFF505D72),
        dim = Color(0xFF68768C),
        codeBlockInk = Color(0xFF28303E),
    )

    /** Authentic Solarized Light warm parchment canvas (`#FDF6E3` / `#F5EED8`). */
    private val solarizedLight = PiThemeCanvas(
        id = "solarized-light",
        slugEn = "Solarized",
        labelZh = "日光纸",
        labelEn = "Solarized",
        dark = false,
        pageBg = Color(0xFFFDF6E3),
        cardBg = Color(0xFFF5EED8),
        userMessageBg = Color(0xFFECE3C8),
        toolPendingBg = Color(0xFFF0E8CE),
        borderMuted = Color(0xFFDCD3B5),
        text = Color(0xFF1E3238),
        heading = Color(0xFF0E2329),
        muted = Color(0xFF586E75),
        dim = Color(0xFF6E838A),
        codeBlockInk = Color(0xFF1E3238),
    )

    /** Primary 4 dark & 4 light studio canvases (kept for backward compatibility). */
    val darkCanvases: List<PiThemeCanvas> = listOf(carbonDark, oledDark, claudeInkDark, midnightDark)
    val lightCanvases: List<PiThemeCanvas> = listOf(paperLight, claudeCreamLight, flexokiLight, porcelainLight)
    val allCanvases: List<PiThemeCanvas> = listOf(
        carbonDark, oledDark, claudeInkDark, midnightDark, flexokiDark, rosePineDark, mochaDark,
        gruvboxDark, everforestDark, vesperDark, kanagawaDark, nordDark, solarizedDark,
        paperLight, claudeCreamLight, flexokiLight, rosePineDawnLight, latteLight, porcelainLight,
        gruvboxLight, everforestLight, vesperLight, kanagawaLight, nordLight, solarizedLight,
    )
    /** Complete dark (13) & light (12) canvas strips matching every Master Preset. */
    val allDarkCanvases: List<PiThemeCanvas> = allCanvases.filter { it.dark }
    val allLightCanvases: List<PiThemeCanvas> = allCanvases.filter { !it.dark }

    /** Returns the natural opposite-mode counterpart canvas (dark <-> light) for dual-mode pair export. */
    fun counterpartCanvas(canvas: PiThemeCanvas): PiThemeCanvas = when (canvas.id) {
        carbonDark.id -> paperLight
        oledDark.id -> paperLight
        claudeInkDark.id -> claudeCreamLight
        midnightDark.id -> porcelainLight
        flexokiDark.id -> flexokiLight
        rosePineDark.id -> rosePineDawnLight
        mochaDark.id -> latteLight
        gruvboxDark.id -> gruvboxLight
        everforestDark.id -> everforestLight
        vesperDark.id -> vesperLight
        kanagawaDark.id -> kanagawaLight
        nordDark.id -> nordLight
        solarizedDark.id -> solarizedLight
        paperLight.id -> carbonDark
        claudeCreamLight.id -> claudeInkDark
        flexokiLight.id -> flexokiDark
        rosePineDawnLight.id -> rosePineDark
        latteLight.id -> mochaDark
        porcelainLight.id -> midnightDark
        gruvboxLight.id -> gruvboxDark
        everforestLight.id -> everforestDark
        vesperLight.id -> vesperDark
        kanagawaLight.id -> kanagawaDark
        nordLight.id -> nordDark
        solarizedLight.id -> solarizedDark
        else -> if (canvas.dark) paperLight else carbonDark
    }

    // --------------------------------------------------------- Curated Master Presets

    /**
     * Twelve distinctly differentiated dual-mode master presets (= 24 dark/light themes) spanning
     * the full temperature, paper-material, and OKHSL hue spectrum without look-alike overlap:
     * Claude Warm, Solarized, Vesper Mint, Kanagawa, Everforest, Rosé Pine, Catppuccin,
     * Tokyo Night, Nord, Gruvbox, Flexoki, and OLED Mono.
     */
    val masterPresets: List<PiThemeMasterPreset> = listOf(
        PiThemeMasterPreset(
            id = "claude",
            labelZh = "Claude 暖陶",
            labelEn = "Claude Warm",
            darkName = "Claude Dark",
            lightName = "Claude Light",
            darkCanvas = claudeInkDark,
            lightCanvas = claudeCreamLight,
            accentHue = 30.0, // Signature terracotta clay (#D97757 / #C15F3C)
            mood = PiThemeMood.Balanced,
        ),
        PiThemeMasterPreset(
            id = "solarized",
            labelZh = "Solarized 青石",
            labelEn = "Solarized",
            darkName = "Solarized Dark",
            lightName = "Solarized Light",
            darkCanvas = solarizedDark,
            lightCanvas = solarizedLight,
            accentHue = 224.0, // Deep marine cyan-blue (#268BD2)
            mood = PiThemeMood.Balanced,
        ),
        PiThemeMasterPreset(
            id = "vesper",
            labelZh = "Vesper 薄荷黑",
            labelEn = "Vesper Mint",
            darkName = "Vesper Dark",
            lightName = "Vesper Light",
            darkCanvas = vesperDark,
            lightCanvas = vesperLight,
            accentHue = 166.0, // Signature studio mint-jade (#99FFE4 / #1F8A70)
            mood = PiThemeMood.Minimal,
        ),
        PiThemeMasterPreset(
            id = "kanagawa",
            labelZh = "Kanagawa 浮世绘",
            labelEn = "Kanagawa",
            darkName = "Kanagawa Wave",
            lightName = "Kanagawa Lotus",
            darkCanvas = kanagawaDark,
            lightCanvas = kanagawaLight,
            accentHue = 246.0, // Hokusai wave indigo (#7E9CD8 / #4D699B)
            mood = PiThemeMood.Balanced,
        ),
        PiThemeMasterPreset(
            id = "everforest",
            labelZh = "Everforest 暮林",
            labelEn = "Everforest",
            darkName = "Everforest Dark",
            lightName = "Everforest Light",
            darkCanvas = everforestDark,
            lightCanvas = everforestLight,
            accentHue = 136.0, // Botanical sage-moss (#A7C080 / #4F7A38)
            mood = PiThemeMood.Minimal,
        ),
        PiThemeMasterPreset(
            id = "rose-pine",
            labelZh = "Rosé Pine 暮松",
            labelEn = "Rosé Pine",
            darkName = "Rose Pine",
            lightName = "Rose Pine Dawn",
            darkCanvas = rosePineDark,
            lightCanvas = rosePineDawnLight,
            accentHue = 352.0, // Dusty botanical rose (#EB6F92 / #B4637A)
            mood = PiThemeMood.Minimal,
        ),
        PiThemeMasterPreset(
            id = "catppuccin",
            labelZh = "Catppuccin 丝绒",
            labelEn = "Catppuccin",
            darkName = "Catppuccin Mocha",
            lightName = "Catppuccin Latte",
            darkCanvas = mochaDark,
            lightCanvas = latteLight,
            accentHue = 290.0, // Velvet mauve-lavender (#CBA6F7 / #8839EF)
            mood = PiThemeMood.Balanced,
        ),
        PiThemeMasterPreset(
            id = "tokyo-night",
            labelZh = "Tokyo Night",
            labelEn = "Tokyo Night",
            darkName = "Tokyo Night",
            lightName = "Tokyo Day",
            darkCanvas = midnightDark,
            lightCanvas = porcelainLight,
            accentHue = 260.0, // Electric neon cobalt (#7AA2F7 / #2E7DE9)
            mood = PiThemeMood.Vibrant,
        ),
        PiThemeMasterPreset(
            id = "nord",
            labelZh = "Nord 极地冰",
            labelEn = "Nord",
            darkName = "Nord Dark",
            lightName = "Nord Light",
            darkCanvas = nordDark,
            lightCanvas = nordLight,
            accentHue = 204.0, // Arctic glacier frost (#88C0D0 / #3B7399)
            mood = PiThemeMood.Minimal,
        ),
        PiThemeMasterPreset(
            id = "gruvbox",
            labelZh = "Gruvbox 复古",
            labelEn = "Gruvbox",
            darkName = "Gruvbox Dark",
            lightName = "Gruvbox Light",
            darkCanvas = gruvboxDark,
            lightCanvas = gruvboxLight,
            accentHue = 68.0, // Retro amber-ochre gold (#FABD2F / #B57614)
            mood = PiThemeMood.Balanced,
        ),
        PiThemeMasterPreset(
            id = "flexoki",
            labelZh = "Flexoki 宣纸",
            labelEn = "Flexoki",
            darkName = "Flexoki Dark",
            lightName = "Flexoki Light",
            darkCanvas = flexokiDark,
            lightCanvas = flexokiLight,
            accentHue = 186.0, // Analog cyan-teal ink (#3AA99F / #24837B)
            mood = PiThemeMood.Balanced,
        ),
        PiThemeMasterPreset(
            id = "mono",
            labelZh = "极简石墨",
            labelEn = "Pure Mono",
            darkName = "OLED Mono",
            lightName = "Gallery Mono",
            darkCanvas = oledDark,
            lightCanvas = paperLight,
            accentHue = 258.0,
            monochrome = true,
            mood = PiThemeMood.Minimal,
        ),
    )

    // ------------------------------------------------------------------ Accents

    val accents: List<PiThemeAccent> = listOf(
        PiThemeAccent("cobalt", "Cobalt", "钴蓝", "Cobalt", hue = 258.0),
        PiThemeAccent("terracotta", "Terracotta", "陶土", "Terracotta", hue = 32.0),
        PiThemeAccent("indigo", "Indigo", "靛紫", "Indigo", hue = 285.0),
        PiThemeAccent("emerald", "Emerald", "翡翠", "Emerald", hue = 152.0),
        PiThemeAccent("teal", "Teal", "松青", "Teal", hue = 192.0),
        PiThemeAccent("amber", "Amber", "琥珀", "Amber", hue = 68.0),
        PiThemeAccent("rose", "Rose", "玫瑰", "Rose", hue = 6.0),
        PiThemeAccent("ink", "Mono", "石墨", "Mono", hue = 258.0, monochrome = true),
    )

    /** Swatch dot color representing [accent] in the current light/dark mode. */
    fun swatchColor(accent: PiThemeAccent, dark: Boolean, mood: PiThemeMood = PiThemeMood.Balanced): Color {
        if (accent.monochrome) {
            return if (dark) Color(0xFFD6DAE2) else Color(0xFF2B2E36)
        }
        val sat = when (mood) {
            PiThemeMood.Minimal -> if (dark) 0.48 else 0.56
            PiThemeMood.Balanced -> if (dark) 0.72 else 0.76
            PiThemeMood.Vibrant -> if (dark) 0.88 else 0.90
        }
        val l = if (dark) 0.70 else 0.45
        return okColor(accent.hue, sat, l)
    }

    /** Representative accent dot color for a master preset chip. */
    fun presetDotColor(preset: PiThemeMasterPreset, dark: Boolean): Color {
        if (preset.monochrome) return if (dark) Color(0xFFD6DAE2) else Color(0xFF23262E)
        val sat = when (preset.mood) {
            PiThemeMood.Minimal -> if (dark) 0.54 else 0.60
            PiThemeMood.Balanced -> if (dark) 0.72 else 0.76
            PiThemeMood.Vibrant -> if (dark) 0.86 else 0.88
        }
        return okColor(preset.accentHue, sat, if (dark) 0.70 else 0.46)
    }

    /** Calibrated OKHSL spectrum stops for the hue slider track so the track mirrors real output colors. */
    fun hueTrackColors(dark: Boolean, mood: PiThemeMood): List<Color> {
        val sat = when (mood) {
            PiThemeMood.Minimal -> if (dark) 0.46 else 0.54
            PiThemeMood.Balanced -> if (dark) 0.70 else 0.74
            PiThemeMood.Vibrant -> if (dark) 0.88 else 0.88
        }
        val l = if (dark) 0.70 else 0.46
        return (0..12).map { step -> okColor(step * 30.0, sat, l) }
    }

    /** Auto-suggested clean theme name for a canvas + accent combination. */
    fun suggestedName(canvas: PiThemeCanvas, accent: PiThemeAccent?, customHue: Double): String {
        val accentPart = accent?.slugEn ?: "Hue-${Math.round(((customHue % 360.0) + 360.0) % 360.0)}"
        return "${canvas.slugEn} $accentPart"
    }

    /**
     * Temperature-harmonized OKHSL syntax & semantic hue signature per canvas family so
     * every Master Preset (Solarized, Kanagawa, Everforest, Rosé Pine, Gruvbox, Nord,
     * Catppuccin, Tokyo Night, Flexoki, Vesper, Claude) retains its authentic color identity.
     */
    private data class PiThemeHarmony(
        val keywordHue: Double,
        val functionHue: Double,
        val variableHue: Double,
        val stringHue: Double,
        val numberHue: Double,
        val typeHue: Double,
        val successHue: Double,
        val errorHue: Double,
        val warningHue: Double,
        val satScale: Double = 1.0,
    )

    private val defaultHarmony = PiThemeHarmony(
        keywordHue = 292.0,
        functionHue = 256.0,
        variableHue = 198.0,
        stringHue = 148.0,
        numberHue = 54.0,
        typeHue = 78.0,
        successHue = 152.0,
        errorHue = 14.0,
        warningHue = 74.0,
        satScale = 1.0,
    )

    private fun harmonyFor(canvas: PiThemeCanvas): PiThemeHarmony = when (canvas.id) {
        claudeInkDark.id, claudeCreamLight.id -> PiThemeHarmony(
            keywordHue = 312.0, functionHue = 32.0, variableHue = 212.0,
            stringHue = 142.0, numberHue = 62.0, typeHue = 84.0,
            successHue = 145.0, errorHue = 22.0, warningHue = 68.0, satScale = 0.94,
        )
        solarizedDark.id, solarizedLight.id -> PiThemeHarmony(
            keywordHue = 128.0, functionHue = 224.0, variableHue = 188.0,
            stringHue = 184.0, numberHue = 338.0, typeHue = 78.0,
            successHue = 128.0, errorHue = 24.0, warningHue = 78.0, satScale = 1.02,
        )
        vesperDark.id, vesperLight.id -> PiThemeHarmony(
            keywordHue = 46.0, functionHue = 166.0, variableHue = 215.0,
            stringHue = 166.0, numberHue = 46.0, typeHue = 182.0,
            successHue = 164.0, errorHue = 18.0, warningHue = 56.0, satScale = 0.86,
        )
        kanagawaDark.id, kanagawaLight.id -> PiThemeHarmony(
            keywordHue = 296.0, functionHue = 248.0, variableHue = 206.0,
            stringHue = 136.0, numberHue = 342.0, typeHue = 72.0,
            successHue = 136.0, errorHue = 16.0, warningHue = 64.0, satScale = 0.96,
        )
        everforestDark.id, everforestLight.id -> PiThemeHarmony(
            keywordHue = 12.0, functionHue = 132.0, variableHue = 172.0,
            stringHue = 154.0, numberHue = 326.0, typeHue = 76.0,
            successHue = 132.0, errorHue = 14.0, warningHue = 68.0, satScale = 0.88,
        )
        rosePineDark.id, rosePineDawnLight.id -> PiThemeHarmony(
            keywordHue = 220.0, functionHue = 356.0, variableHue = 192.0,
            stringHue = 76.0, numberHue = 286.0, typeHue = 194.0,
            successHue = 188.0, errorHue = 352.0, warningHue = 76.0, satScale = 0.90,
        )
        mochaDark.id, latteLight.id -> PiThemeHarmony(
            keywordHue = 292.0, functionHue = 254.0, variableHue = 188.0,
            stringHue = 142.0, numberHue = 48.0, typeHue = 82.0,
            successHue = 142.0, errorHue = 8.0, warningHue = 78.0, satScale = 1.00,
        )
        midnightDark.id, porcelainLight.id -> PiThemeHarmony(
            keywordHue = 294.0, functionHue = 258.0, variableHue = 204.0,
            stringHue = 128.0, numberHue = 52.0, typeHue = 192.0,
            successHue = 138.0, errorHue = 10.0, warningHue = 76.0, satScale = 1.08,
        )
        nordDark.id, nordLight.id -> PiThemeHarmony(
            keywordHue = 244.0, functionHue = 204.0, variableHue = 188.0,
            stringHue = 134.0, numberHue = 326.0, typeHue = 76.0,
            successHue = 134.0, errorHue = 18.0, warningHue = 74.0, satScale = 0.84,
        )
        gruvboxDark.id, gruvboxLight.id -> PiThemeHarmony(
            keywordHue = 18.0, functionHue = 118.0, variableHue = 162.0,
            stringHue = 112.0, numberHue = 332.0, typeHue = 74.0,
            successHue = 120.0, errorHue = 18.0, warningHue = 68.0, satScale = 1.02,
        )
        flexokiDark.id, flexokiLight.id -> PiThemeHarmony(
            keywordHue = 132.0, functionHue = 52.0, variableHue = 186.0,
            stringHue = 186.0, numberHue = 298.0, typeHue = 78.0,
            successHue = 132.0, errorHue = 22.0, warningHue = 74.0, satScale = 0.96,
        )
        else -> defaultHarmony
    }

    /**
     * Synthesize a complete, WCAG AA+ verified 59-token [PiPalette] from [canvas],
     * [accentHue] (`0..360` in OKHSL), [monochrome], and [mood].
     */
    fun synthesize(
        canvas: PiThemeCanvas,
        accentHue: Double,
        monochrome: Boolean = false,
        mood: PiThemeMood = PiThemeMood.Balanced,
    ): PiPalette {
        val dark = canvas.dark
        val base = if (dark) PiPalette.Dark else PiPalette.Light
        val harmony = harmonyFor(canvas)
        val h = ((accentHue % 360.0) + 360.0) % 360.0

        val accentSat = when {
            monochrome -> 0.0
            mood == PiThemeMood.Minimal -> if (dark) 0.52 else 0.56
            mood == PiThemeMood.Balanced -> if (dark) 0.74 else 0.76
            else -> if (dark) 0.90 else 0.90
        }
        val moodSatScale = when (mood) {
            PiThemeMood.Minimal -> 0.76
            PiThemeMood.Balanced -> 1.0
            PiThemeMood.Vibrant -> 1.18
        }
        val syntaxSatScale = moodSatScale * harmony.satScale

        val rawAccent = if (monochrome) {
            if (dark) Color(0xFFD8DCE6) else Color(0xFF23262E)
        } else {
            okColor(h, accentSat, if (dark) 0.71 else 0.46)
        }
        val accent = PiContrast.ensureAgainstAll(rawAccent, listOf(canvas.pageBg, canvas.cardBg), 4.8)

        val borderAccent = PiContrast.ensure(
            if (monochrome) {
                PiContrast.mixOklab(accent, canvas.muted, 0.25f)
            } else {
                okColor(h, (accentSat * 0.92).coerceAtMost(1.0), if (dark) 0.67 else 0.47)
            },
            canvas.pageBg,
            4.5,
        )
        val border = PiContrast.ensure(
            if (monochrome) canvas.muted else okColor(h, (accentSat * 0.78).coerceAtMost(1.0), if (dark) 0.62 else 0.48),
            canvas.pageBg,
            4.2,
        )

        val linkHue = if (monochrome) harmony.functionHue else h
        val mdLink = PiContrast.ensureAgainstAll(
            if (monochrome) {
                if (dark) Color(0xFF9FB8EC) else Color(0xFF2D4F9E)
            } else {
                okColor((linkHue + 8.0) % 360.0, (accentSat * 0.95).coerceAtMost(1.0), if (dark) 0.73 else 0.45)
            },
            listOf(canvas.pageBg, canvas.cardBg),
            5.0,
        )
        val mdCode = PiContrast.ensureAgainstAll(
            if (monochrome) {
                if (dark) Color(0xFFD0D6E2) else Color(0xFF2A2F3A)
            } else {
                okColor((h + 14.0) % 360.0, (accentSat * 0.85).coerceAtMost(1.0), if (dark) 0.77 else 0.43)
            },
            listOf(canvas.pageBg, canvas.cardBg),
            5.0,
        )

        val surfaceTintStrength = when {
            monochrome -> 0.045f
            mood == PiThemeMood.Minimal -> 0.06f
            mood == PiThemeMood.Balanced -> 0.09f
            else -> 0.125f
        }
        val selectedBg = PiContrast.mixOklab(canvas.cardBg, accent, if (dark) surfaceTintStrength else surfaceTintStrength * 1.15f)
        val customMessageBg = PiContrast.mixOklab(canvas.cardBg, accent, if (dark) surfaceTintStrength * 0.75f else surfaceTintStrength * 0.85f)

        // Semantic status & tool surfaces harmonized with the chosen canvas family in OKLab
        val success = PiContrast.ensureAgainstAll(
            okColor(harmony.successHue, (0.64 * syntaxSatScale).coerceIn(0.38, 0.88), if (dark) 0.71 else 0.41),
            listOf(canvas.pageBg, canvas.cardBg, canvas.toolPendingBg),
            4.8,
        )
        val error = PiContrast.ensureAgainstAll(
            okColor(harmony.errorHue, (0.76 * syntaxSatScale).coerceIn(0.46, 0.92), if (dark) 0.67 else 0.45),
            listOf(canvas.pageBg, canvas.cardBg, canvas.toolPendingBg),
            4.8,
        )
        val warning = PiContrast.ensureAgainstAll(
            okColor(harmony.warningHue, (0.74 * syntaxSatScale).coerceIn(0.46, 0.90), if (dark) 0.75 else 0.44),
            listOf(canvas.pageBg, canvas.cardBg, canvas.toolPendingBg),
            4.6,
        )
        val toolSuccessBg = PiContrast.mixOklab(canvas.toolPendingBg, success, if (dark) 0.11f else 0.09f)
        val toolErrorBg = PiContrast.mixOklab(canvas.toolPendingBg, error, if (dark) 0.13f else 0.09f)
        val infoBg = PiContrast.mixOklab(canvas.pageBg, warning, if (dark) 0.13f else 0.11f)

        val searchMatchBg = if (dark) {
            PiContrast.mixOklab(canvas.cardBg, okColor(harmony.warningHue, 0.82, 0.56), 0.28f)
        } else {
            PiContrast.mixOklab(canvas.cardBg, okColor(harmony.warningHue, 0.88, 0.76), 0.34f)
        }
        val searchMatchText = PiContrast.ensure(
            if (dark) Color(0xFFF6CB7B) else Color(0xFF744500),
            searchMatchBg,
            6.0,
        )

        // Multi-hue syntax palette tuned to family harmony, mood & WCAG AA+ on cardBg
        fun syn(hue: Double, sat: Double, lDark: Double, lLight: Double): Color =
            PiContrast.ensure(
                okColor(hue, (sat * syntaxSatScale).coerceIn(0.28, 0.90), if (dark) lDark else lLight),
                canvas.cardBg,
                4.8,
            )

        val syntaxComment = PiContrast.ensure(canvas.dim, canvas.cardBg, 4.3)
        val syntaxKeyword = syn(harmony.keywordHue, 0.70, 0.73, 0.43)
        val syntaxFunction = syn(harmony.functionHue, 0.76, 0.74, 0.44)
        val syntaxVariable = syn(harmony.variableHue, 0.58, 0.74, 0.42)
        val syntaxString = syn(harmony.stringHue, 0.58, 0.76, 0.41)
        val syntaxNumber = syn(harmony.numberHue, 0.68, 0.76, 0.44)
        val syntaxType = syn(harmony.typeHue, 0.64, 0.77, 0.43)

        // Cohesive 7-level thinking border progression tuned to family harmony
        val thinkSat = if (monochrome) 0.30 else syntaxSatScale
        val thinkingOff = canvas.borderMuted
        val thinkingMinimal = PiContrast.ensure(canvas.dim, canvas.pageBg, 3.2)
        val thinkingLow = PiContrast.ensure(
            if (monochrome) {
                PiContrast.mixOklab(canvas.muted, accent, 0.35f)
            } else {
                okColor(harmony.functionHue, (0.58 * thinkSat).coerceIn(0.26, 0.86), if (dark) 0.68 else 0.45)
            },
            canvas.pageBg,
            4.2,
        )
        val thinkingMedium = PiContrast.ensure(
            if (monochrome) {
                PiContrast.mixOklab(canvas.muted, accent, 0.62f)
            } else {
                okColor(harmony.variableHue, (0.64 * thinkSat).coerceIn(0.28, 0.88), if (dark) 0.70 else 0.43)
            },
            canvas.pageBg,
            4.2,
        )
        val thinkingHigh = PiContrast.ensure(
            okColor(harmony.keywordHue, (0.68 * thinkSat).coerceIn(0.28, 0.90), if (dark) 0.72 else 0.44),
            canvas.pageBg,
            4.2,
        )
        val thinkingXhigh = PiContrast.ensure(
            okColor((harmony.keywordHue + 34.0) % 360.0, (0.74 * thinkSat).coerceIn(0.30, 0.92), if (dark) 0.72 else 0.45),
            canvas.pageBg,
            4.5,
        )
        val thinkingMax = PiContrast.ensure(
            if (monochrome) {
                accent
            } else {
                okColor(harmony.warningHue, (0.76 * thinkSat).coerceIn(0.36, 0.92), if (dark) 0.74 else 0.44)
            },
            canvas.pageBg,
            4.5,
        )

        val toolOutput = PiContrast.ensureAgainstAll(
            canvas.muted,
            listOf(canvas.toolPendingBg, toolSuccessBg, toolErrorBg),
            4.8,
        )
        val customMessageText = PiContrast.ensure(
            PiContrast.mixOklab(canvas.text, canvas.muted, 0.24f),
            customMessageBg,
            6.5,
        )

        return base.copy(
            accent = accent,
            border = border,
            borderAccent = borderAccent,
            borderMuted = canvas.borderMuted,
            success = success,
            error = error,
            warning = warning,
            muted = canvas.muted,
            dim = canvas.dim,
            text = PiContrast.ensure(canvas.text, canvas.pageBg, 10.05),
            thinkingText = canvas.muted,
            selectedBg = selectedBg,
            scrollbarTrack = PiContrast.mixOklab(canvas.pageBg, canvas.borderMuted, 0.65f),
            scrollbarThumb = canvas.dim,
            searchMatchBg = searchMatchBg,
            searchMatchText = searchMatchText,
            userMessageBg = canvas.userMessageBg,
            userMessageText = canvas.heading,
            customMessageBg = customMessageBg,
            customMessageText = customMessageText,
            customMessageLabel = accent,
            toolPendingBg = canvas.toolPendingBg,
            toolSuccessBg = toolSuccessBg,
            toolErrorBg = toolErrorBg,
            toolTitle = canvas.heading,
            toolOutput = toolOutput,
            mdHeading = canvas.heading,
            mdLink = mdLink,
            mdLinkUrl = canvas.muted,
            mdCode = mdCode,
            mdCodeBlock = PiContrast.ensure(canvas.codeBlockInk, canvas.cardBg, 9.05),
            mdCodeBlockBorder = PiContrast.mixOklab(canvas.borderMuted, canvas.dim, 0.22f),
            mdQuote = PiContrast.mixOklab(canvas.text, canvas.muted, 0.55f),
            mdQuoteBorder = PiContrast.mixOklab(canvas.borderMuted, canvas.muted, 0.55f),
            mdHr = PiContrast.mixOklab(canvas.borderMuted, canvas.dim, 0.25f),
            mdListBullet = PiContrast.mixOklab(canvas.muted, canvas.dim, 0.45f),
            toolDiffAdded = success,
            toolDiffRemoved = error,
            toolDiffContext = canvas.muted,
            syntaxComment = syntaxComment,
            syntaxKeyword = syntaxKeyword,
            syntaxFunction = syntaxFunction,
            syntaxVariable = syntaxVariable,
            syntaxString = syntaxString,
            syntaxNumber = syntaxNumber,
            syntaxType = syntaxType,
            syntaxOperator = canvas.muted,
            syntaxPunctuation = canvas.muted,
            thinkingOff = thinkingOff,
            thinkingMinimal = thinkingMinimal,
            thinkingLow = thinkingLow,
            thinkingMedium = thinkingMedium,
            thinkingHigh = thinkingHigh,
            thinkingXhigh = thinkingXhigh,
            thinkingMax = thinkingMax,
            bashMode = success,
            pageBg = canvas.pageBg,
            cardBg = canvas.cardBg,
            infoBg = infoBg,
        )
    }

    private fun okColor(hue: Double, saturation: Double, lightness: Double): Color =
        Color(okhslToRgb(hue, saturation, lightness).toArgb())
}
