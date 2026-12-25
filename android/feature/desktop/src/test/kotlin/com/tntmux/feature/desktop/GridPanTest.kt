package com.tntmux.feature.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A clipped grid's local pan: its reach, a mark's drag and tap, and the marks' fingers. */
class GridPanTest {
    // An 80 by 24 grid of 10 by 20 px cells in a 455 by 301 px terminal area: 800 by 480 px, so 345
    // px across and 179 px down are cut off.
    private val area = gridPanArea(80, 24, 10f, 20f, 455, 301)

    @Test
    fun aWordTargetOutOfViewIsCentredOrJustRevealedByTheFollowMode() {
        // The keyboard's word target in grid cells (here the cursor's cell alone), off the right of
        // the 45 columns shown:
        // centred, the pan stops at its limit of 35; minimal, the cell just shows at the right
        // edge. In view, nothing moves.
        val cell = PixelRect(60, 5, 1, 1)
        assertEquals(
            GridPan(35, 0),
            GridPan.NONE.following(cell, cell, area, CursorFollowMode.CENTER),
        )
        assertEquals(
            GridPan(16, 0),
            GridPan.NONE.following(cell, cell, area, CursorFollowMode.MINIMAL),
        )
        val shown = PixelRect(10, 5, 1, 1)
        assertNull(GridPan.NONE.following(shown, shown, area, CursorFollowMode.CENTER))
    }

    @Test
    fun lineReturnsMoveMinimallyWhileRightwardTypingKeepsContext() {
        val direction = CursorFollowDirection()
        // The mode the direction last gave, as the desktop pans by it.
        var mode = CursorFollowMode.CENTER
        fun observe(cursor: Pair<Int, Int>) = direction.observe(cursor).also { mode = it }
        // The pan to the cursor at [column], [row], with the context the desktop gives its cell.
        fun GridPan.toCursor(column: Int, row: Int, within: GridPanArea = area): GridPan? {
            val cursor = PixelRect(column, row, 1, 1)
            val target = cursor.withHorizontalContext(within.shown.columns, 80)
            return following(cursor, target, within, mode)
        }
        direction.reset(20 to 50)
        assertEquals(CursorFollowMode.CENTER, observe(20 to 51))
        assertEquals(CursorFollowMode.MINIMAL, observe(21 to 5))
        assertEquals(CursorFollowMode.MINIMAL, observe(21 to 5)) // Pan/layout retry.
        // Two columns of context before the cursor show.
        assertEquals(GridPan(3, 7), GridPan(30, 0).toCursor(5, 21))
        assertEquals(CursorFollowMode.CENTER, observe(21 to 79))
        assertEquals(
            CursorFollowMode.MINIMAL,
            observe(21 to 0),
        ) // Scrolled, same screen row.
        assertEquals(GridPan(0, 9), GridPan(30, 9).toCursor(0, 23))
        assertNull(GridPan(0, 9).toCursor(0, 23))
        assertEquals(GridPan(0, 0), GridPan(30, 9).toCursor(0, 0))
        val narrow = gridPanArea(80, 24, 10f, 20f, 10, 20)
        assertEquals(GridPan(5, 21), GridPan(30, 0).toCursor(5, 21, narrow))
        assertEquals(CursorFollowMode.MINIMAL, observe(22 to 5)) // Indented new line.
        assertEquals(CursorFollowMode.CENTER, observe(22 to 6))
        direction.reset(null)
        assertEquals(CursorFollowMode.MINIMAL, observe(0 to 0))
        direction.reset(0 to 0)
        assertEquals(CursorFollowMode.MINIMAL, observe(1 to 0))
    }

    @Test
    fun aGridPansAsFarAsItsLastCellsInWholeCells() {
        assertEquals(GridPan(35, 9), area.limit)
        assertEquals("whole cells show at once", GridPan(45, 15), area.shown)
        // A grid that fits doesn't pan, nor one exactly its area's size.
        assertEquals(GridPan.NONE, gridPanArea(40, 10, 10f, 20f, 455, 301).limit)
        assertEquals(GridPan.NONE, gridPanArea(40, 10, 10f, 20f, 400, 200).limit)
        // Fractional cells: the grid is as wide as it draws (31.2 px is 32), a pixel over is a
        // column.
        assertEquals(GridPan(1, 0), gridPanArea(3, 1, 10.4f, 20f, 31, 20).limit)
        assertEquals(
            "an area narrower than a cell still shows one",
            GridPan(1, 1),
            gridPanArea(80, 24, 10f, 20f, 5, 5).shown,
        )
        assertEquals(GridPan(35, 0), GridPan(50, -3).clamp(area.limit))
    }

    @Test
    fun aTapJumpsHalfAViewTowardItsMark() {
        val right = GridPan.NONE.jump(ClipEdge.RIGHT, area.shown, area.limit)
        assertEquals(GridPan(22, 0), right)
        assertEquals(
            "no further than the grid's last column",
            GridPan(35, 0),
            right
                .jump(ClipEdge.RIGHT, area.shown, area.limit)
                .jump(ClipEdge.RIGHT, area.shown, area.limit),
        )
        val down = right.jump(ClipEdge.BOTTOM, area.shown, area.limit)
        assertEquals(GridPan(22, 7), down)
        assertEquals(GridPan(0, 7), down.jump(ClipEdge.LEFT, area.shown, area.limit))
        assertEquals(GridPan(22, 0), down.jump(ClipEdge.TOP, area.shown, area.limit))
        assertEquals(
            "a view a cell across still moves a cell",
            GridPan(1, 0),
            GridPan.NONE.jump(ClipEdge.RIGHT, GridPan(1, 1), GridPan(5, 5)),
        )
    }

    @Test
    fun aTypedCursorOutOfViewPansTheGridToIt() {
        // The view follows the cursor while typing rightward, here a word of the cursor's cell
        // alone. A cell that shows moves nothing.
        fun GridPan.toCell(column: Int, row: Int, within: GridPanArea = area): GridPan? {
            val cell = PixelRect(column, row, 1, 1)
            return following(cell, cell, within, CursorFollowMode.CENTER)
        }
        assertNull(GridPan.NONE.toCell(10, 5))
        assertNull(GridPan(30, 9).toCell(30, 23))
        // Off the columns, it centres across the 45 shown; below the 15 rows, it just shows.
        assertEquals(GridPan(28, 0), GridPan.NONE.toCell(50, 5))
        assertEquals(GridPan(28, 3), GridPan(28, 0).toCell(50, 17))
        assertEquals(GridPan(28, 9), GridPan(28, 0).toCell(50, 23))
        // Left of what shows, within the grid's ends; and nothing past its last cells.
        assertEquals(GridPan(0, 9), GridPan(30, 9).toCell(5, 23))
        assertEquals(GridPan(35, 9), GridPan.NONE.toCell(79, 23))
        assertNull("no pan within the limit would change", GridPan(35, 9).toCell(100, 30))
        assertNull(
            "a grid that fits never pans",
            GridPan.NONE.toCell(60, 20, gridPanArea(40, 10, 10f, 20f, 455, 301)),
        )
    }

    @Test
    fun aMarksDragMovesTheGridWithTheFingerInWholeCellsCarryingTheRest() {
        val drag = GridPanDrag(area)
        // 25 px left: the content follows, two columns on, five pixels carried; then a column and a
        // row, 19 px carried.
        var pan = drag.move(GridPan.NONE, -25f, 0f)
        assertEquals(GridPan(2, 0), pan)
        pan = drag.move(pan, -5f, -39f)
        assertEquals(GridPan(3, 1), pan)
        pan = drag.move(pan, 0f, -1f)
        assertEquals(GridPan(3, 2), pan)
        // Past either end nothing is carried, so turning back moves it at once.
        pan = drag.move(pan, 1_000f, 0f)
        assertEquals(GridPan(0, 2), pan)
        pan = drag.move(pan, -10f, 0f)
        assertEquals(GridPan(1, 2), pan)
        pan = drag.move(pan, 0f, -10_000f)
        assertEquals(GridPan(1, 9), pan)
        assertEquals(GridPan(1, 8), drag.move(pan, 0f, 20f))
    }

    @Test
    fun marksTakeFingersOnASquareAtTheMiddleOfEachEdgeWithinTheArea() {
        val content = PixelRect(10, 50, 300, 200)
        assertEquals(PixelRect(10, 126, 48, 48), panMarkRect(content, ClipEdge.LEFT, 48))
        assertEquals(PixelRect(262, 126, 48, 48), panMarkRect(content, ClipEdge.RIGHT, 48))
        assertEquals(PixelRect(136, 50, 48, 48), panMarkRect(content, ClipEdge.TOP, 48))
        assertEquals(PixelRect(136, 202, 48, 48), panMarkRect(content, ClipEdge.BOTTOM, 48))
        assertEquals(
            "no larger than the area",
            PixelRect(10, 50, 30, 20),
            panMarkRect(PixelRect(10, 50, 30, 20), ClipEdge.RIGHT, 48),
        )
        assertEquals(
            "whole cells in pixels, as panes are placed",
            25 to 41,
            panPixels(GridPan(2, 2), 12.5f, 20.4f),
        )
    }
}
