package com.tntmux.feature.desktop

import com.tntmux.core.testing.DesktopComposeHostTest
import com.tntmux.terminal.termlib.TerminalCursorContext
import com.tntmux.terminal.termlib.TerminalFollowCell
import com.tntmux.terminal.termlib.TerminalGlShaperForTesting
import com.tntmux.terminal.termlib.cursorContextForTesting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class DesktopCursorContextTest : DesktopComposeHostTest() {
    private fun context(text: String, col: Int) =
        cursorContextForTesting(listOf(text.map { it.toString() }), 0, col)

    @Test
    fun wordIncludesItsStartEvenWhenCursorIsVisible() {
        val c = context("  extraordinary rest", 15)
        assertEquals(PixelRect(2, 0, 14, 1), c.target(20, 5))
        val area = gridPanArea(30, 5, 10f, 20f, 200, 100)
        assertEquals(
            GridPan(2, 0),
            GridPan(12, 0)
                .following(PixelRect(15, 0, 1, 1), c.target(20, 5), area, CursorFollowMode.MINIMAL),
        )
        assertNull(
            GridPan(2, 0)
                .following(PixelRect(15, 0, 1, 1), c.target(20, 5), area, CursorFollowMode.MINIMAL),
        )
        assertEquals(PixelRect(10, 0, 6, 1), c.target(6, 5))
        assertEquals(PixelRect(16, 0, 1, 1), context("  extraordinary  rest", 16).target(20, 5))
    }

    @Test
    fun softWrapKeepsWordWhileHardBreakDoesNot() {
        val rows = listOf("extraord", "inary   ").map { s -> s.map { it.toString() } }
        val c = cursorContextForTesting(rows, 1, 5, setOf(0))
        assertEquals(PixelRect(0, 0, 8, 2), c.target(10, 3))
        assertEquals(PixelRect(0, 1, 6, 1), c.target(6, 3))
        assertEquals(PixelRect(0, 1, 6, 1), cursorContextForTesting(rows, 1, 5).target(10, 3))
    }

    @Test
    fun dictionaryLanguagesDoNotBecomeOneSpaceDelimitedSentence() {
        for (text in listOf("中华人民共和国欢迎你", "日本語の文章を入力します", "ภาษาไทยเป็นภาษาที่สวยงาม")) {
            val c = context(text, text.length / 2)
            val cells = c.graphemes.flatten()
            assertTrue(text, cells.isNotEmpty())
            assertTrue(text, cells.distinct().size < text.length)
            assertTrue(c.target(6, 2).width <= 6)
        }
    }

    @Test
    fun graphemesAndWideCellsStayWholeAndBidiUsesRenderedColumns() {
        val clusters = listOf("e\u0301", "界", "👩‍💻", " ")
        val c = cursorContextForTesting(listOf(clusters), 0, 3, wide = setOf("界", "👩‍💻"))
        assertEquals(listOf(listOf(TerminalFollowCell(0, 1, 2))), c.graphemes)
        assertEquals(TerminalFollowCell(0, 3, 2), c.cursor)
        assertEquals(
            TerminalFollowCell(0, 3, 2),
            cursorContextForTesting(listOf(clusters), 0, 4, wide = setOf("界", "👩‍💻")).cursor,
        )
        val combining = cursorContextForTesting(listOf(listOf("e\u0301", "x", " ")), 0, 2)
        assertEquals(
            listOf(listOf(TerminalFollowCell(0, 0)), listOf(TerminalFollowCell(0, 1))),
            combining.graphemes,
        )
        // A grapheme represented across a soft wrap must never be reduced to half its cells.
        val split =
            TerminalCursorContext(
                1,
                TerminalFollowCell(1, 0),
                listOf(listOf(TerminalFollowCell(0, 8), TerminalFollowCell(1, 0))),
                1,
                1 to 0,
            )
        assertEquals(PixelRect(0, 1, 1, 1), split.target(4, 1))
        val rtl = "abc שלום xyz"
        val mapped = TerminalGlShaperForTesting().frame(emptyList(), listOf(rtl)).single()!!
        val word = context(rtl, 6)
        assertEquals(mapped[6], word.cursor.column)
        assertEquals(
            (4..7).map { mapped[it] }.sorted(),
            word.graphemes.flatten().map { it.column }.sorted(),
        )
        assertEquals(word.target(20, 5), context(rtl, 6).target(20, 5))
    }
}
