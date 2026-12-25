package com.tntmux.feature.desktop

import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SavedTile
import com.tntmux.core.model.SessionBarColor
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.barColorChoice
import com.tntmux.core.model.barHex
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.model.connectionOnly
import com.tntmux.core.model.validBarColor
import com.tntmux.core.testing.host
import com.tntmux.core.ui.BAR_PALETTE
import com.tntmux.core.ui.barArgb
import com.tntmux.core.ui.barText
import com.tntmux.core.workspace.colorOf
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Title bar colors: the palette, how a color is read, and that every bar stays readable. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class BarColorsTest {
    @Test
    fun thePaletteStartsWithTheIconsBarsAndHoldsDistinctCanonicalColors() {
        assertEquals(listOf("#5D86CF", "#1E9E8A", "#EF5A3A"), BAR_PALETTE.take(3).map { it.hex })
        assertEquals(8, BAR_PALETTE.size)
        assertEquals(BAR_PALETTE.size, BAR_PALETTE.map { it.name }.toSet().size)
        assertEquals(BAR_PALETTE.size, BAR_PALETTE.map { it.hex }.toSet().size)
        for (swatch in BAR_PALETTE) assertEquals(swatch.hex, barHex(swatch.hex))
        assertEquals(0xFF5D86CF.toInt(), barArgb("#5D86CF"))
    }

    @Test
    fun everyColorKeepsTheTitleAndItsHostReadableFocusedAndMutedInBothThemes() {
        val steps = (0..255 step 15).toList() + 255
        val sweep = steps.flatMap { r ->
            steps.flatMap { g -> steps.map { b -> (r shl 16) or (g shl 8) or b } }
        }
        val colors =
            BAR_PALETTE.map { barArgb(it.hex) } +
                sweep +
                listOf(0xEB0023, 0xF00000, 0x777777, 0x808080)
        for (palette in listOf(DesktopPalette.LIGHT, DesktopPalette.DARK)) for (focused in
            listOf(true, false)) {
            for (color in colors) {
                val bar = barColors(color, focused, palette)
                val chip = over(bar.chip, bar.background)
                val title = contrast(bar.foreground, chip)
                val host =
                    contrast(
                        over(withAlpha(bar.foreground, DesktopChromePainter.HOST_ALPHA), chip),
                        chip,
                    )
                assertTrue(
                    "#%06X focused=$focused: title %.2f".format(color and 0xFFFFFF, title),
                    title >= 4.5,
                )
                assertTrue(
                    "#%06X focused=$focused: host %.2f".format(color and 0xFFFFFF, host),
                    host >= 4.5,
                )
            }
        }
    }

    @Test
    fun aFocusedBarShowsItsColorInFullAnUnfocusedOneMutedAndNoneKeepsTheTheme() {
        val blue = barArgb("#5D86CF")
        for (palette in listOf(DesktopPalette.LIGHT, DesktopPalette.DARK)) {
            val focused = barColors(blue, true, palette)
            assertEquals(blue, focused.background)
            // The icon's colors take black text, the chip tinted away from it: white.
            assertEquals(0xFF000000.toInt(), focused.foreground)
            assertEquals(0x33FFFFFF, focused.chip)
            // Muted: between the color and the theme's unfocused bar, in every channel.
            val muted = barColors(blue, false, palette).background
            assertNotEquals(blue, muted)
            for (shift in listOf(16, 8, 0)) {
                val (a, b, m) =
                    listOf(blue, palette.surfaceContainerHigh, muted).map { it shr shift and 0xFF }
                assertTrue(m in minOf(a, b)..maxOf(a, b))
            }
            // No color: the theme's bars, as before.
            val theme = barColors(null, true, palette)
            assertEquals(palette.primaryContainer, theme.background)
            assertEquals(palette.onPrimaryContainer, theme.foreground)
            assertEquals(
                withAlpha(palette.onPrimaryContainer, DesktopChromePainter.CHIP_ALPHA),
                theme.chip,
            )
            assertEquals(palette.surfaceContainerHigh, barColors(null, false, palette).background)
            assertEquals(palette.onSurfaceVariant, barColors(null, false, palette).foreground)
        }
        // A dark muted bar takes white text, its chip tinted black.
        val dark = barColors(blue, false, DesktopPalette.DARK)
        assertEquals(-1, dark.foreground)
        assertEquals(0x33000000, dark.chip)
        assertEquals(-1, barText(0x101010))
    }

    @Test
    fun aTilesColorIsItsCatalogHostsAndTheThemesWithoutOne() {
        val host = SavedHost("h", "Host", "host", user = "me")
        val tile = tile(host)
        fun color(stored: SavedHost) =
            tileBarColor(tile, "", emptyList(), mapOf(stored.id to stored))
        assertNull("the catalog unknown", tileBarColor(tile, "", emptyList(), null))
        assertNull("its host gone", tileBarColor(tile, "", emptyList(), emptyMap()))
        assertNull(color(host))
        assertEquals(0xFF1E9E8A.toInt(), color(host.copy(barColor = "#1E9E8A")))
        assertNull(color(host.copy(barColor = "teal")))
    }

    @Test
    fun aTilesOwnColorWinsOverItsSessionsAndASessionsOverItsConnections() {
        val host = SavedHost("h", "Host", "host", user = "me", barColor = "#1E9E8A")
        val hosts = mapOf(host.id to host)
        val sessions =
            listOf(
                SessionBarColor("h", "dev", "#EF5A3A"),
                SessionBarColor("other", "ops", "#9A6FD0"),
            )
        val tile = tile(host.connectionOnly())
        assertEquals(
            "its own",
            0xFF5D86CF.toInt(),
            tileBarColor(tile.copy(barColor = "#5D86CF"), "dev", sessions, hosts),
        )
        assertEquals(
            "its session's, by the name it shows",
            0xFFEF5A3A.toInt(),
            tileBarColor(tile, " dev ", sessions, hosts),
        )
        assertEquals(
            "another session's",
            0xFF1E9E8A.toInt(),
            tileBarColor(tile, "ops", sessions, hosts),
        )
        assertEquals("no name known", 0xFF1E9E8A.toInt(), tileBarColor(tile, "", sessions, hosts))
        assertEquals(
            "its host removed, its session's stays",
            0xFFEF5A3A.toInt(),
            tileBarColor(tile, "dev", sessions, emptyMap()),
        )
        assertNull(tileBarColor(tile, "ops", sessions, emptyMap()))
        assertEquals("#EF5A3A", sessions.colorOf("h", "dev"))
        assertNull(sessions.colorOf("h", "\u0007"))
    }

    @Test
    fun aColorIsChosenNamedAndCheckedAsSaved() {
        assertNull(barColorChoice(" "))
        assertEquals("#5D86CF", barColorChoice("5d86cf"))
        assertEquals(
            "Use a color like #5D86CF",
            assertThrows(IllegalArgumentException::class.java) { barColorChoice("blue") }.message,
        )
        assertTrue(validBarColor("#ABCDEF"))
        assertFalse(validBarColor("#abcdef"))
        assertFalse(validBarColor("ABCDEF"))
    }

    private fun tile(host: SavedHost) =
        SavedTile(
            "t",
            host.id,
            host.connectionFingerprint(),
            1u,
            SessionTargetIdentity(1u, 1u, 1u),
        )

    private fun withAlpha(color: Int, alpha: Float) =
        (Math.round(alpha * 255) shl 24) or (color and 0xFFFFFF)

    /** [color], with its alpha, over the opaque [under]. */
    private fun over(color: Int, under: Int): Int {
        val alpha = (color ushr 24) / 255.0
        fun channel(shift: Int) =
            Math.round(
                    (color shr shift and 0xFF) * alpha + (under shr shift and 0xFF) * (1 - alpha),
                )
                .toInt()
        return (0xFF shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    private fun contrast(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + .05) / (minOf(la, lb) + .05)
    }

    private fun luminance(color: Int): Double {
        fun channel(shift: Int): Double {
            val c = (color shr shift and 0xFF) / 255.0
            return if (c <= .03928) c / 12.92 else ((c + .055) / 1.055).pow(2.4)
        }
        return .2126 * channel(16) + .7152 * channel(8) + .0722 * channel(0)
    }
}
