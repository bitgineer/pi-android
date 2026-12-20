package app.pi.ui.theme

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PiThemeLoaderTest {

    @Test
    fun defaultThemeFollowsSystemDarkWithStudioPalettes() {
        val dir = createTempDirectory("pi-theme-default").toFile()
        try {
            assertEquals("light/dark", PiThemeLoader.defaultSetting(systemDark = true))
            assertEquals("light/dark", PiThemeLoader.defaultSetting(systemDark = false))

            val darkResolved = PiThemeLoader.load(dir, dir, emptyList(), setting = null, systemDark = true)
            assertEquals("dark", darkResolved.name)
            assertTrue(darkResolved.dark)
            assertEquals(PiPalette.Dark, darkResolved.palette)
            assertNull(darkResolved.error)

            val lightResolved = PiThemeLoader.load(dir, dir, emptyList(), setting = "", systemDark = false)
            assertEquals("light", lightResolved.name)
            assertFalse(lightResolved.dark)
            assertEquals(PiPalette.Light, lightResolved.palette)
            assertNull(lightResolved.error)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun systemThemeFollowsSystemDarkAndHasNoVerboseNotes() {
        val dir = createTempDirectory("pi-theme-sys").toFile()
        try {
            val darkSys = PiThemeLoader.load(dir, dir, emptyList(), setting = "system", systemDark = true)
            assertEquals("system", darkSys.name)
            assertTrue("system theme should be dark when systemDark=true", darkSys.dark)
            assertTrue("system theme should have no verbose notes", darkSys.notes.isEmpty())
            assertNull(darkSys.error)

            val lightSys = PiThemeLoader.load(dir, dir, emptyList(), setting = "system", systemDark = false)
            assertEquals("system", lightSys.name)
            assertFalse("system theme should be light when systemDark=false", lightSys.dark)
            assertTrue("system theme should have no verbose notes", lightSys.notes.isEmpty())
            assertNull(lightSys.error)
            assertTrue(
                "light system pageBg should be brighter than dark system pageBg",
                lightSys.palette.pageBg.red > darkSys.palette.pageBg.red,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun parsesBomCommunityThemeWithCssAndOkColorsSilently() {
        val dir = createTempDirectory("pi-theme-community").toFile()
        try {
            val themesDir = File(dir, "themes").apply { mkdirs() }
            val raw = "\uFEFF" + """
                {
                  "name": "catppuccin-test",
                  "author": "community",
                  "description": "extra top-level metadata that should be ignored silently",
                  "vars": {
                    "brand": " #89b4faFF ",
                    "green": "rgb(166, 227, 161)",
                    "yellow": "hsl(41, 86%, 83%)",
                    "oklchWhite": "oklch(100% 0.3 150)",
                    "okhslAccent": "okhsl(220 80% 65%)"
                  },
                  "colors": {
                    "accent": "brand",
                    "borderAccent": "okhslAccent",
                    "mdHeading": "oklchWhite",
                    "success": "green",
                    "warning": "yellow",
                    "text": "#cdd6f4",
                    "userMessageBg": "",
                    "selectedBg": "#313244",
                    "toolPendingBg": "#1e1e2e",
                    "error": 196,
                    "muted": "245",
                    "unknownCustomToken": "#ff00ff"
                  },
                  "export": {
                    "pageBg": "#11111b",
                    "extraExportKey": "#000000"
                  }
                }
            """.trimIndent()
            File(themesDir, "catppuccin-test.json").writeText(raw, Charsets.UTF_8)

            val resolved = PiThemeLoader.load(
                agentDir = dir,
                workspace = dir,
                configured = emptyList(),
                setting = "catppuccin-test",
                systemDark = false, // theme is dark; official detectAppearance should detect dark!
            )
            assertNull(resolved.error)
            assertTrue("third-party theme should produce zero verbose notes", resolved.notes.isEmpty())
            assertTrue("official detectAppearance should detect dark theme even when userMessageBg is empty", resolved.dark)
            assertEquals(0xFF89B4FA.toInt(), resolved.palette.accent.let { c ->
                val r = Math.round(c.red * 255f)
                val g = Math.round(c.green * 255f)
                val b = Math.round(c.blue * 255f)
                (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            })
            assertEquals(255, Math.round(resolved.palette.mdHeading.red * 255f))
            assertEquals(255, Math.round(resolved.palette.mdHeading.green * 255f))
            assertEquals(255, Math.round(resolved.palette.mdHeading.blue * 255f))
            assertEquals(166, Math.round(resolved.palette.success.red * 255f))
            assertEquals(227, Math.round(resolved.palette.success.green * 255f))
            assertEquals(161, Math.round(resolved.palette.success.blue * 255f))
            // Unified PiOkhsl.okhslToRgb round-trip matches resolved borderAccent
            val expectedBorder = okhslToRgb(220.0, 0.80, 0.65)
            assertEquals(expectedBorder.r, Math.round(resolved.palette.borderAccent.red * 255f))
            assertEquals(expectedBorder.g, Math.round(resolved.palette.borderAccent.green * 255f))
            assertEquals(expectedBorder.b, Math.round(resolved.palette.borderAccent.blue * 255f))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun importThemeJsonNormalizesToStrictOfficialSchema() {
        val dir = createTempDirectory("pi-theme-import").toFile()
        try {
            val raw = """
                {
                  "name": "Ocean / Breeze",
                  "extraTop": "ignored",
                  "colors": {
                    "accent": "rgb(56, 189, 248)",
                    "text": "#0f172a",
                    "userMessageBg": "#e2e8f0",
                    "selectedBg": "#cbd5e1",
                    "notAnOfficialToken": "#123456"
                  },
                  "export": {
                    "pageBg": "#f8fafc",
                    "extraExport": "#ffffff"
                  }
                }
            """.trimIndent()
            val result = PiThemeLoader.importThemeJson(raw, dir, overrideName = null, systemDark = true)
            assertTrue(result.isSuccess)
            val imported = result.getOrThrow()
            assertEquals("Ocean - Breeze", imported.name)
            assertFalse("light theme should be detected as light", imported.dark)
            assertTrue(imported.file.isFile)

            val parsed = Json.parseToJsonElement(imported.file.readText()) as JsonObject
            val allowedTop = setOf("\$schema", "name", "appearance", "colors", "export")
            assertEquals(allowedTop, parsed.keys)
            assertEquals("light", (parsed["appearance"] as JsonPrimitive).content)

            val colors = parsed["colors"] as JsonObject
            assertEquals(56, colors.size)
            assertFalse(colors.containsKey("notAnOfficialToken"))
            assertEquals("#38bdf8", (colors["accent"] as JsonPrimitive).content)

            val export = parsed["export"] as JsonObject
            assertEquals(setOf("pageBg", "cardBg", "infoBg"), export.keys)
            assertEquals("#f8fafc", (export["pageBg"] as JsonPrimitive).content)

            val discovered = PiThemeLoader.discover(dir, dir)
            assertEquals(listOf("dark", "light", "system"), discovered.take(3).map { it.name })
            val customEntry = discovered.firstOrNull { it.name == "Ocean - Breeze" }
            assertNotNull(customEntry)
            assertEquals(PiThemeScope.AgentDir, customEntry!!.scope)
            assertTrue(PiThemeLoader.deleteCustomTheme(customEntry))
            assertFalse(imported.file.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun terminalPaletteDerivesAnsiFromActiveTheme() {
        val base = app.pi.ui.terminal.TerminalPalette.of(PiPalette.Dark)
        val custom = app.pi.ui.terminal.TerminalPalette.of(
            PiPalette.Dark.copy(
                error = androidx.compose.ui.graphics.Color(0xFFFF5555),
                success = androidx.compose.ui.graphics.Color(0xFF50FA7B),
                mdLink = androidx.compose.ui.graphics.Color(0xFF8BE9FD),
            ),
        )
        assertEquals(16, custom.ansi16.size)
        assertFalse(
            "custom theme ANSI red should differ from default dark red",
            base.ansi16[1] == custom.ansi16[1],
        )
        assertFalse(
            "custom theme ANSI green should differ from default dark green",
            base.ansi16[2] == custom.ansi16[2],
        )
        assertFalse(
            "custom theme ANSI blue should differ from default dark blue",
            base.ansi16[4] == custom.ansi16[4],
        )
    }

    @Test
    fun themeStudioSynthesizesWcagCompliantThemesAndSavesOfficialJson() {
        val dir = createTempDirectory("pi-theme-studio").toFile()
        try {
            fun contrastOf(a: androidx.compose.ui.graphics.Color, b: androidx.compose.ui.graphics.Color): Double {
                fun toRgb(c: androidx.compose.ui.graphics.Color) = Rgb(
                    r = Math.round(c.red * 255f),
                    g = Math.round(c.green * 255f),
                    b = Math.round(c.blue * 255f),
                )
                return wcagContrast(toRgb(a), toRgb(b))
            }

            // Sweep every curated canvas × curated accent × mood + full 0..360° hue wheel
            for (canvas in PiThemeStudio.allCanvases) {
                for (mood in PiThemeMood.entries) {
                    for (accent in PiThemeStudio.accents) {
                        val p = PiThemeStudio.synthesize(canvas, accent.hue, accent.monochrome, mood)
                        assertTrue("text on pageBg >= 10:1", contrastOf(p.text, p.pageBg) >= 10.0)
                        assertTrue("accent on pageBg >= 4.5:1", contrastOf(p.accent, p.pageBg) >= 4.5)
                        assertTrue("accent on cardBg >= 4.5:1", contrastOf(p.accent, p.cardBg) >= 4.5)
                        assertTrue("toolDiffAdded on toolPendingBg >= 4.5:1", contrastOf(p.toolDiffAdded, p.toolPendingBg) >= 4.5)
                        assertTrue("toolDiffRemoved on toolPendingBg >= 4.5:1", contrastOf(p.toolDiffRemoved, p.toolPendingBg) >= 4.5)
                        assertTrue("searchMatchText on searchMatchBg >= 4.5:1", contrastOf(p.searchMatchText, p.searchMatchBg) >= 4.5)
                        assertTrue("mdCodeBlock on cardBg >= 9:1", contrastOf(p.mdCodeBlock, p.cardBg) >= 9.0)
                    }
                    for (deg in 0 until 360 step 45) {
                        val p = PiThemeStudio.synthesize(canvas, deg.toDouble(), false, mood)
                        assertTrue("hue $deg accent on pageBg >= 4.5:1", contrastOf(p.accent, p.pageBg) >= 4.5)
                    }
                }
            }

            // Verify all 6 dual-mode iconic master presets (Claude, Flexoki, Rosé Pine, Catppuccin, Tokyo Night, Pure Mono)
            for (preset in PiThemeStudio.masterPresets) {
                for (dark in listOf(true, false)) {
                    val c = preset.canvasFor(dark)
                    val p = PiThemeStudio.synthesize(c, preset.accentHue, preset.monochrome, preset.mood)
                    assertTrue("${preset.nameFor(dark)} text >= 10:1", contrastOf(p.text, p.pageBg) >= 10.0)
                    assertTrue("${preset.nameFor(dark)} accent >= 4.5:1", contrastOf(p.accent, p.pageBg) >= 4.5)
                    assertTrue("${preset.nameFor(dark)} diffAdded >= 4.5:1", contrastOf(p.toolDiffAdded, p.toolPendingBg) >= 4.5)
                    assertTrue("${preset.nameFor(dark)} mdCodeBlock >= 9:1", contrastOf(p.mdCodeBlock, p.cardBg) >= 9.0)
                }
            }

            // Persist Claude Light preset and verify strict official Pi 1.6.0 schema round-trip
            val claude = PiThemeStudio.masterPresets.first { it.id == "claude" }
            val palette = PiThemeStudio.synthesize(claude.lightCanvas, claude.accentHue, claude.monochrome, claude.mood)
            val saved = PiThemeLoader.saveCustomTheme(claude.lightName, dark = false, palette = palette, agentDir = dir).getOrThrow()
            assertTrue(saved.file.isFile)
            val parsed = Json.parseToJsonElement(saved.file.readText()) as JsonObject
            assertEquals("light", (parsed["appearance"] as JsonPrimitive).content)
            assertEquals(56, (parsed["colors"] as JsonObject).size)
            assertEquals(setOf("pageBg", "cardBg", "infoBg"), (parsed["export"] as JsonObject).keys)

            val reloaded = PiThemeLoader.load(dir, dir, emptyList(), setting = claude.lightName, systemDark = true)
            assertNull(reloaded.error)
            assertEquals(claude.lightName, reloaded.name)
            assertFalse("Claude Light studio theme should reload as light", reloaded.dark)
            assertEquals(palette.accent, reloaded.palette.accent)
            assertEquals(palette.pageBg, reloaded.palette.pageBg)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `chinese theme names and dual pairs produce distinct files and reject reserved built-ins case-insensitively`() {
        val dir = createTempDirectory("pi-theme-cjk").toFile()
        try {
            val ink = PiThemeLoader.saveCustomTheme("水墨", dark = true, palette = PiPalette.Dark, agentDir = dir).getOrThrow()
            val celadon = PiThemeLoader.saveCustomTheme("青瓷", dark = true, palette = PiPalette.Dark, agentDir = dir).getOrThrow()
            assertTrue("Distinct Chinese names must not share a file", ink.file.name != celadon.file.name)
            assertTrue(ink.file.isFile && celadon.file.isFile)

            val inkLight = PiThemeLoader.saveCustomTheme("水墨 Light", dark = false, palette = PiPalette.Light, agentDir = dir).getOrThrow()
            val celadonLight = PiThemeLoader.saveCustomTheme("青瓷 Light", dark = false, palette = PiPalette.Light, agentDir = dir).getOrThrow()
            assertTrue("Distinct Chinese Light pairs must not overwrite each other", inkLight.file.name != celadonLight.file.name)
            assertTrue("Must not collide with built-in light.json", inkLight.file.name != "light.json")

            val discoveredNames = PiThemeLoader.discover(dir, dir, emptyList()).map { it.name }.toSet()
            assertTrue("水墨" in discoveredNames)
            assertTrue("青瓷" in discoveredNames)
            assertTrue("水墨 Light" in discoveredNames)
            assertTrue("青瓷 Light" in discoveredNames)

            assertTrue(PiThemeLoader.saveCustomTheme("Dark", true, PiPalette.Dark, dir).isFailure)
            assertTrue(PiThemeLoader.saveCustomTheme("LIGHT", false, PiPalette.Light, dir).isFailure)
            assertTrue(PiThemeLoader.saveCustomTheme("System", true, PiPalette.Dark, dir).isFailure)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `dark themes preserve authored pageBg verbatim with strictly monotonic OKLab surface ladder`() {
        val palettes = listOf(
            "PiPalette.Dark" to PiPalette.Dark,
            "Solarized Dark" to PiThemeStudio.masterPresets.first { it.id == "solarized" }.let {
                PiThemeStudio.synthesize(it.darkCanvas, it.accentHue, it.monochrome, it.mood)
            },
            "Claude Dark" to PiThemeStudio.masterPresets.first { it.id == "claude" }.let {
                PiThemeStudio.synthesize(it.darkCanvas, it.accentHue, it.monochrome, it.mood)
            },
            "OLED Mono" to PiThemeStudio.masterPresets.first { it.id == "mono" }.let {
                PiThemeStudio.synthesize(it.darkCanvas, it.accentHue, it.monochrome, it.mood)
            },
        )
        for ((name, palette) in palettes) {
            val scheme = palette.toColorScheme()
            assertEquals("$name background must equal authored pageBg without dark dimming", palette.pageBg, scheme.background)
            assertEquals("$name surface must equal authored pageBg", palette.pageBg, scheme.surface)

            val term = app.pi.ui.terminal.TerminalPalette.of(palette)
            assertEquals("$name terminal background must equal authored pageBg", palette.pageBg, term.background)

            val lLowest = PiContrast.oklabLightness(scheme.surfaceContainerLowest)
            val lPage = PiContrast.oklabLightness(scheme.background)
            val lLow = PiContrast.oklabLightness(scheme.surfaceContainerLow)
            val lMid = PiContrast.oklabLightness(scheme.surfaceContainer)
            val lHigh = PiContrast.oklabLightness(scheme.surfaceContainerHigh)
            val lHighest = PiContrast.oklabLightness(scheme.surfaceContainerHighest)
            val lBright = PiContrast.oklabLightness(scheme.surfaceBright)

            assertTrue("$name Lowest <= pageBg", lLowest <= lPage + 1e-4)
            assertTrue("$name pageBg < Low", lPage < lLow)
            assertTrue("$name Low < Container", lLow < lMid)
            assertTrue("$name Container < High", lMid < lHigh)
            assertTrue("$name High < Highest", lHigh < lHighest)
            assertTrue("$name Highest < Bright", lHighest < lBright)
        }
    }

    @Test
    fun `light warm paper themes preserve pageBg cardBg and warm chroma without white bleaching`() {
        val warmIds = listOf("flexoki", "solarized", "gruvbox", "kanagawa", "claude")
        for (id in warmIds) {
            val preset = PiThemeStudio.masterPresets.first { it.id == id }
            val palette = PiThemeStudio.synthesize(preset.lightCanvas, preset.accentHue, preset.monochrome, preset.mood)
            val scheme = palette.toColorScheme()

            assertEquals("$id light background == pageBg", palette.pageBg, scheme.background)
            assertEquals("$id light surface == pageBg", palette.pageBg, scheme.surface)
            assertEquals("$id light surfaceContainerLow == cardBg", palette.cardBg, scheme.surfaceContainerLow)

            // Recessed tactile slots must step cleanly deeper than pageBg for switches/tracks/skeletons
            val lPage = PiContrast.oklabLightness(scheme.background)
            val lMid = PiContrast.oklabLightness(scheme.surfaceContainer)
            val lDim = PiContrast.oklabLightness(scheme.surfaceDim)
            val lHighest = PiContrast.oklabLightness(scheme.surfaceContainerHighest)
            assertTrue("$id light surfaceContainer < pageBg", lMid < lPage)
            assertTrue("$id light surfaceDim < surfaceContainer", lDim < lMid)
            assertTrue("$id light surfaceContainerHighest < surfaceDim", lHighest < lDim)
        }

        // Strongly warm parchment (Gruvbox Light / Kanagawa Lotus) must not bleach surfaceContainerHigh to cold #FFFFFF
        val gruvbox = PiThemeStudio.masterPresets.first { it.id == "gruvbox" }
        val gruvScheme = PiThemeStudio.synthesize(gruvbox.lightCanvas, gruvbox.accentHue, false, gruvbox.mood).toColorScheme()
        assertFalse(
            "Gruvbox Light surfaceContainerHigh should keep warm ivory tone rather than pure white",
            gruvScheme.surfaceContainerHigh == androidx.compose.ui.graphics.Color.White,
        )
    }

    @Test
    fun `contrastOn picks mathematically higher WCAG ink on tricky mid-luminance accents`() {
        val trickyAccents = listOf(
            androidx.compose.ui.graphics.Color(0xFFFABD2F), // Gruvbox gold
            androidx.compose.ui.graphics.Color(0xFF99FFE4), // Vesper mint
            androidx.compose.ui.graphics.Color(0xFFD97757), // Claude terracotta
            androidx.compose.ui.graphics.Color(0xFF268BD2), // Solarized blue
            androidx.compose.ui.graphics.Color(0xFF88C0D0), // Nord frost
        )
        for (palette in listOf(PiPalette.Dark, PiPalette.Light)) {
            for (bg in trickyAccents) {
                val ink = palette.contrastOn(bg)
                val ratio = PiContrast.ratio(ink, bg)
                assertTrue("contrastOn($bg) must achieve >= 4.5:1 (was $ratio)", ratio >= 4.5)
            }
        }
    }

    @Test
    fun `master presets produce distinct family-harmonized syntax and thinking palettes`() {
        fun synth(id: String): PiPalette {
            val preset = PiThemeStudio.masterPresets.first { it.id == id }
            return PiThemeStudio.synthesize(preset.darkCanvas, preset.accentHue, preset.monochrome, preset.mood)
        }
        val solarized = synth("solarized")
        val rosePine = synth("rose-pine")
        val gruvbox = synth("gruvbox")
        val tokyo = synth("tokyo-night")

        assertTrue(
            "Solarized, Rosé Pine, Gruvbox, and Tokyo Night must have distinct syntaxKeyword colors",
            setOf(solarized.syntaxKeyword, rosePine.syntaxKeyword, gruvbox.syntaxKeyword, tokyo.syntaxKeyword).size == 4,
        )
        assertTrue(
            "Solarized, Rosé Pine, Gruvbox, and Tokyo Night must have distinct syntaxString colors",
            setOf(solarized.syntaxString, rosePine.syntaxString, gruvbox.syntaxString, tokyo.syntaxString).size == 4,
        )
        assertTrue(
            "Master presets must synthesize family-specific thinking tokens instead of copying PiPalette.Dark",
            solarized.thinkingHigh != PiPalette.Dark.thinkingHigh &&
                gruvbox.thinkingHigh != PiPalette.Dark.thinkingHigh &&
                solarized.thinkingHigh != gruvbox.thinkingHigh,
        )
    }

    @Test
    fun `oklch contrast ensure preserves already-compliant colors and lifts non-compliant at constant hue`() {
        val bg = androidx.compose.ui.graphics.Color(0xFF141413)
        val alreadyGood = androidx.compose.ui.graphics.Color(0xFFD97757)
        assertTrue(PiContrast.ratio(alreadyGood, bg) >= 4.5)
        assertEquals("Already-compliant color must be returned untouched", alreadyGood, PiContrast.ensure(alreadyGood, bg, 4.5))

        val tooDarkCoral = androidx.compose.ui.graphics.Color(0xFF6E2E1D)
        val lifted = PiContrast.ensure(tooDarkCoral, bg, 5.0)
        assertTrue("Lifted color must satisfy WCAG target", PiContrast.ratio(lifted, bg) >= 5.0)
        assertTrue("Lifted coral must retain warm red dominance (not grey)", lifted.red > lifted.blue + 0.15f)
    }
}
