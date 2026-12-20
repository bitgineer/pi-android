package app.pi.ui.theme

import androidx.compose.ui.graphics.Color
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Perceptual OKLab / OKLCH color operations and WCAG 2.x contrast mathematics.
 *
 * All surface elevation, tinting, and contrast-lifting in Pi Android runs through
 * Björn Ottosson's OKLab space ([PiOkhsl]) rather than raw sRGB `lerp`, so:
 *  - dark colored canvases (Solarized teal, Rosé Pine plum, Nord glacier, Claude warm ink)
 *    lift smoothly along their own hue instead of turning muddy grey;
 *  - warm paper light canvases (Flexoki, Solarized Light, Gruvbox, Kanagawa Lotus) preserve
 *    their paper warmth instead of bleaching into cold `#FFFFFF`;
 *  - contrast lifting ([PiContrast.ensure]) adjusts perceptual lightness at constant hue
 *    instead of twisting reds into pink or blues into purple.
 */
object PiContrast {

    /** Convert an opaque Compose [Color] into 8-bit [Rgb]. */
    fun toRgb(color: Color): Rgb = Rgb(
        r = Math.round(color.red.coerceIn(0f, 1f) * 255f),
        g = Math.round(color.green.coerceIn(0f, 1f) * 255f),
        b = Math.round(color.blue.coerceIn(0f, 1f) * 255f),
    )

    /** Convert 8-bit [Rgb] into a Compose [Color] with optional [alpha]. */
    fun toColor(rgb: Rgb, alpha: Float = 1f): Color = Color(
        red = rgb.r / 255f,
        green = rgb.g / 255f,
        blue = rgb.b / 255f,
        alpha = alpha.coerceIn(0f, 1f),
    )

    /**
     * Perceptually uniform blend between [from] and [to] in OKLab space.
     * Avoids muddy desaturated intermediates and hue drift that sRGB `lerp` produces.
     */
    fun mixOklab(from: Color, to: Color, fraction: Float): Color {
        val t = fraction.coerceIn(0f, 1f).toDouble()
        if (t <= 0.0) return from
        if (t >= 1.0) return to
        val a = rgbToOklab(toRgb(from))
        val b = rgbToOklab(toRgb(to))
        val mixed = OkLab(
            l = a.l + (b.l - a.l) * t,
            a = a.a + (b.a - a.a) * t,
            b = a.b + (b.b - a.b) * t,
        )
        val outAlpha = from.alpha + (to.alpha - from.alpha) * fraction.coerceIn(0f, 1f)
        val c = hypot(mixed.a, mixed.b)
        val rgb = if (c < 1e-6) {
            linearSrgbToRgb(oklabToLinearSrgb(OkLab(mixed.l.coerceIn(0.0, 1.0), 0.0, 0.0)))
        } else {
            val hue = (atan2(mixed.b, mixed.a) * 180.0 / PI + 360.0) % 360.0
            oklchToRgb(mixed.l.coerceIn(0.0, 1.0), c, hue)
        }
        return toColor(rgb, outAlpha)
    }

    /**
     * Shift the perceptual OKLab lightness of [color] by [deltaL] (positive = brighter,
     * negative = deeper) while scaling chroma by [chromaScale] and gamut-mapping cleanly
     * at constant hue via [oklchToRgb].
     */
    fun shiftOklabLightness(
        color: Color,
        deltaL: Double,
        chromaScale: Double = 1.0,
    ): Color {
        val lab = rgbToOklab(toRgb(color))
        val targetL = (lab.l + deltaL).coerceIn(0.0, 1.0)
        val chroma = hypot(lab.a, lab.b) * chromaScale.coerceAtLeast(0.0)
        val rgb = if (chroma < 1e-6 || targetL <= 0.0 || targetL >= 1.0) {
            linearSrgbToRgb(oklabToLinearSrgb(OkLab(targetL, 0.0, 0.0)))
        } else {
            val hue = (atan2(lab.b, lab.a) * 180.0 / PI + 360.0) % 360.0
            oklchToRgb(targetL, chroma, hue)
        }
        return toColor(rgb, color.alpha)
    }

    /** Perceptual OKLab lightness `0.0 .. 1.0` of [color]. */
    fun oklabLightness(color: Color): Double = rgbToOklab(toRgb(color)).l

    /** WCAG 2.x relative luminance of [color]. */
    fun luminance(color: Color): Double {
        fun channel(value: Float): Double {
            val c = value.toDouble()
            return if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * channel(color.red) + 0.7152 * channel(color.green) + 0.0722 * channel(color.blue)
    }

    /** WCAG 2.x contrast ratio between two opaque colours; 1.0 … 21.0. */
    fun ratio(foreground: Color, background: Color): Double {
        val a = luminance(foreground)
        val b = luminance(background)
        val (hi, lo) = if (a >= b) a to b else b to a
        return (hi + 0.05) / (lo + 0.05)
    }

    /**
     * Lift [foreground] in OKLCH space at constant hue until WCAG contrast against [background]
     * reaches [minimum].
     *
     * Returns [foreground] byte-for-byte untouched whenever it already satisfies [minimum].
     * When lifting is required, binary-searches OKLab lightness toward light (on dark surfaces)
     * or dark (on light surfaces) via gamut-safe [oklchToRgb] so semantic and warm-ink hues
     * stay faithful without desaturating or drifting in hue.
     */
    fun ensure(foreground: Color, background: Color, minimum: Double): Color {
        if (ratio(foreground, background) >= minimum) return foreground

        val goLighter = ratio(Color.White, background) >= ratio(Color.Black, background)
        val lab = rgbToOklab(toRgb(foreground))
        val chroma = hypot(lab.a, lab.b)
        val hue = if (chroma < 1e-6) 0.0 else (atan2(lab.b, lab.a) * 180.0 / PI + 360.0) % 360.0

        fun sample(lightness: Double): Color {
            val l = lightness.coerceIn(0.0, 1.0)
            val rgb = if (chroma < 1e-6 || l <= 0.0 || l >= 1.0) {
                linearSrgbToRgb(oklabToLinearSrgb(OkLab(l, 0.0, 0.0)))
            } else {
                oklchToRgb(l, chroma, hue)
            }
            return toColor(rgb, 1f)
        }

        // First check whether the extreme endpoint at this hue reaches the floor.
        val extremeL = if (goLighter) 1.0 else 0.0
        val extreme = sample(extremeL)
        if (ratio(extreme, background) < minimum) {
            return extreme
        }

        // Binary search the minimal OKLab lightness move that meets [minimum].
        var lo = if (goLighter) lab.l else 0.0
        var hi = if (goLighter) 1.0 else lab.l
        var best = extreme
        for (step in 0 until 18) {
            val mid = (lo + hi) * 0.5
            val candidate = sample(mid)
            if (ratio(candidate, background) >= minimum) {
                best = candidate
                if (goLighter) hi = mid else lo = mid
            } else {
                if (goLighter) lo = mid else hi = mid
            }
        }
        return best
    }

    /**
     * The lift that satisfies [minimum] against **every** surface in [backgrounds]
     * — the tool card has three state backgrounds, and one text token has to be
     * legible on all of them.
     */
    fun ensureAgainstAll(foreground: Color, backgrounds: List<Color>, minimum: Double): Color {
        var result = foreground
        for (background in backgrounds) {
            result = ensure(result, background, minimum)
        }
        return result
    }
}
