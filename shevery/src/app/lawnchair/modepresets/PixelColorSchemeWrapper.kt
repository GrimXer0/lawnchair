package app.lawnchair.modepresets

import androidx.core.graphics.ColorUtils
import app.lawnchair.theme.color.AndroidColor
import app.lawnchair.theme.toAndroidColor
import dev.kdrag0n.colorkt.Color
import dev.kdrag0n.monet.theme.ColorScheme
import dev.kdrag0n.monet.theme.ColorSwatch

/**
 * Wraps a Monet [ColorScheme] to produce deeper, richer, more saturated Material You surfaces
 * and accents closer to Android 16 Pixel Launcher:
 * - Dark neutral shades (500–900) are deepened and subtly tinted toward `accent1`'s hue.
 * - Accent shades receive a gentle saturation boost so pills, badges, and icons pop cleanly.
 */
class PixelRichColorScheme(private val delegate: ColorScheme) : ColorScheme() {

    private val accentSeed: Int = delegate.accent1[500]?.toAndroidColor() ?: 0xFF4285F4.toInt()

    override val accent1: ColorSwatch by lazy {
        transformSwatch(delegate.accent1, satBoost = 1.22f, darkScale = 0.92f, tintRatio = 0f)
    }

    override val accent2: ColorSwatch by lazy {
        transformSwatch(delegate.accent2, satBoost = 1.20f, darkScale = 0.90f, tintRatio = 0.12f)
    }

    override val accent3: ColorSwatch by lazy {
        transformSwatch(delegate.accent3, satBoost = 1.18f, darkScale = 0.92f, tintRatio = 0f)
    }

    override val neutral1: ColorSwatch by lazy {
        transformSwatch(delegate.neutral1, satBoost = 1.35f, darkScale = 0.78f, tintRatio = 0.22f)
    }

    override val neutral2: ColorSwatch by lazy {
        transformSwatch(delegate.neutral2, satBoost = 1.35f, darkScale = 0.76f, tintRatio = 0.26f)
    }

    private fun transformSwatch(
        source: ColorSwatch,
        satBoost: Float,
        darkScale: Float,
        tintRatio: Float,
    ): ColorSwatch {
        val accentHsl = FloatArray(3)
        ColorUtils.colorToHSL(accentSeed, accentHsl)

        val out = HashMap<Int, Color>(source.size)
        for ((shade, color) in source) {
            val argb = color.toAndroidColor()
            val hsl = FloatArray(3)
            ColorUtils.colorToHSL(argb, hsl)

            // Pull neutral hues gently toward accent1 so dark surfaces carry warm/rich wallpaper tint.
            if (tintRatio > 0f && shade >= 400) {
                hsl[0] = accentHsl[0]
                hsl[1] = (hsl[1] * satBoost + accentHsl[1] * tintRatio * 0.45f).coerceIn(0f, 0.72f)
            } else {
                hsl[1] = (hsl[1] * satBoost).coerceIn(0f, 0.95f)
            }

            // Deepen mid-to-dark shades (500–900) for richer Pixel-style dark surfaces.
            if (shade >= 500) {
                hsl[2] = (hsl[2] * darkScale).coerceIn(0.02f, 0.98f)
            }

            val transformed = ColorUtils.HSLToColor(hsl)
            out[shade] = AndroidColor(ColorUtils.setAlphaComponent(transformed, android.graphics.Color.alpha(argb)))
        }
        return out
    }
}
