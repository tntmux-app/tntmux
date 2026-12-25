package com.tntmux.feature.desktop

import androidx.compose.ui.graphics.toArgb
import com.tntmux.core.ui.APP_DARK_COLORS
import com.tntmux.core.ui.APP_LIGHT_COLORS
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The desktop chrome's light and dark palettes: the menus' schemes, every text readable. */
class DesktopPaletteTest {
    @Test
    fun eachPaletteIsItsThemesSchemeAsTheMenusGetIt() {
        assertEquals(
            APP_LIGHT_COLORS.primaryContainer.toArgb(),
            DesktopPalette.LIGHT.primaryContainer,
        )
        assertEquals(APP_LIGHT_COLORS.surface.toArgb(), DesktopPalette.LIGHT.surface)
        assertEquals(
            APP_DARK_COLORS.primaryContainer.toArgb(),
            DesktopPalette.DARK.primaryContainer,
        )
        assertEquals(
            APP_DARK_COLORS.surfaceContainerHigh.toArgb(),
            DesktopPalette.DARK.surfaceContainerHigh,
        )
        assertEquals(APP_DARK_COLORS.onPrimary.toArgb(), DesktopPalette.DARK.onPrimary)
        // Dark means dark: the tile's surface and both bars, darker than their text.
        for (fill in
            listOf(
                DesktopPalette.DARK.surface,
                DesktopPalette.DARK.primaryContainer,
                DesktopPalette.DARK.surfaceContainerHigh,
            )) {
            assertTrue(Integer.toHexString(fill), luminance(fill) < .1)
        }
        assertNotEquals(DesktopPalette.LIGHT.surface, DesktopPalette.DARK.surface)
    }

    /**
     * WCAG AA for normal text (4.5:1), for every text the chrome draws on its own fill, in both
     * palettes.
     */
    @Test
    fun everyTextTheChromeDrawsIsReadableInBothThemes() {
        for ((name, palette) in
            listOf("light" to DesktopPalette.LIGHT, "dark" to DesktopPalette.DARK)) {
            fun check(what: String, text: Int, fill: Int) {
                val ratio = contrast(over(text, fill), fill)
                assertTrue("$name $what: ${"%.2f".format(ratio)}:1", ratio >= 4.5)
            }
            for ((bar, title) in
                listOf(
                    palette.primaryContainer to palette.onPrimaryContainer,
                    palette.surfaceContainerHigh to palette.onSurfaceVariant,
                )) {
                // The title and, dimmer, its host, on the chip's tint over the bar.
                val chip = over(alpha(title, DesktopChromePainter.CHIP_ALPHA), bar)
                check("title", title, chip)
                check("host", alpha(title, DesktopChromePainter.HOST_ALPHA), chip)
            }
            check("a body's text", palette.onSurface, palette.surface)
            check("a body's alert title", palette.error, palette.surface)
            check("a text button", palette.primary, palette.surface)
            check("a filled button", palette.onPrimary, palette.primary)
            check("a workspace error", palette.onErrorContainer, palette.errorContainer)
            check("a grip's notice", palette.inverseOnSurface, palette.inverseSurface)
            check("the keyboard pull", palette.onSecondaryContainer, palette.secondaryContainer)
            check("an extra key", palette.onSurface, palette.surfaceContainerHigh)
            check("a latched modifier", palette.onSecondaryContainer, palette.secondaryContainer)
            check("a locked modifier", palette.onPrimary, palette.primary)
        }
    }

    private fun alpha(color: Int, alpha: Float): Int =
        ((alpha * 255).roundToInt() shl 24) or (color and 0xFFFFFF)

    /** [color] composited over the opaque [fill]. */
    private fun over(color: Int, fill: Int): Int {
        val a = (color ushr 24) / 255.0
        fun channel(shift: Int) =
            (((color shr shift) and 0xFF) * a + ((fill shr shift) and 0xFF) * (1 - a)).roundToInt()
        return (0xFF shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    private fun luminance(color: Int): Double {
        fun linear(shift: Int): Double {
            val c = ((color shr shift) and 0xFF) / 255.0
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * linear(16) + 0.7152 * linear(8) + 0.0722 * linear(0)
    }

    private fun contrast(a: Int, b: Int): Double {
        val (x, y) = luminance(a) to luminance(b)
        return (max(x, y) + 0.05) / (min(x, y) + 0.05)
    }
}
