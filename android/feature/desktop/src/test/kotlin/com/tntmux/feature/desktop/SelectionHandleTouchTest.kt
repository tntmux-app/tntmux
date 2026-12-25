package com.tntmux.feature.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A selection handle's grab and drag, cell by cell in its pane. */
class SelectionHandleTouchTest {
    // An 80×24 pane at (100, 50), in cells 10 px wide and 20 px high, all of it showing.
    private val pane = SelectionPane(100, 50, 10f, 20f, 24, 80, 800f, 480f)
    private val inset = 48f

    @Test
    fun aFingerGrabsTheNearestHandleWithinReach() {
        // Their middles lie at (110, 110) and (210, 110).
        val handles = PixelRect(100, 100, 20, 20) to PixelRect(200, 100, 20, 20)
        assertEquals(true, SelectionHandleTouch.nearest(handles, 112f, 110f, 40f))
        assertEquals(false, SelectionHandleTouch.nearest(handles, 205f, 120f, 40f))
        // The start's wins a tie, and beyond reach neither grabs.
        assertEquals(true, SelectionHandleTouch.nearest(handles, 160f, 110f, 60f))
        assertNull(SelectionHandleTouch.nearest(handles, 160f, 110f, 40f))
        // A handle that isn't drawn grabs nothing.
        assertEquals(false, SelectionHandleTouch.nearest(null to handles.second, 112f, 110f, 200f))
        assertNull(SelectionHandleTouch.nearest(null to null, 112f, 110f, 200f))
    }

    @Test
    fun aDraggedHandleKeepsTheCellItGrabbedAndReachesThePanesEdges() {
        // The end's cell, row 3 and column 5, has its middle at (155, 120); the finger comes down
        // 2 px right of it and 15 px below.
        val drag = SelectionHandleTouch.grab(7, 157f, 135f, pane, 3, 5, line = false)
        assertEquals(7, drag.pointer)
        assertEquals(3 to 5, drag.cell(157f, 135f, pane, finger = false, inset))
        assertEquals(3 to 5, drag.cell(157f, 135f, pane, finger = true, inset))
        // A mouse moves the end by its own travel, and no further than the pane's cells.
        assertEquals(5 to 8, drag.cell(187f, 175f, pane, finger = false, inset))
        assertEquals(23 to 79, drag.cell(5_000f, 5_000f, pane, finger = false, inset))
        assertEquals(0 to 0, drag.cell(-500f, -500f, pane, finger = false, inset))
        // A finger's travel reaches the pane's edge: at the inset above the pane's bottom, it
        // drags the end to the last row, where the mouse's offset leaves it at row 20.
        assertEquals(23 to 5, drag.cell(157f, 482f, pane, finger = true, inset))
        assertEquals(20 to 5, drag.cell(157f, 482f, pane, finger = false, inset))
        // A line handle keeps no offset across the row, so its column is the one under it.
        val line = SelectionHandleTouch.grab(7, 157f, 135f, pane, 3, 5, line = true)
        assertEquals(3 to 9, line.cell(191f, 135f, pane, finger = false, inset))
        assertEquals(3 to 8, drag.cell(191f, 135f, pane, finger = false, inset))
    }

    @Test
    fun zeroGridOrCellSizeDoesNotCrashHandleDrag() {
        val zeroGrid = SelectionPane(100, 50, 10f, 20f, 0, 0, 0f, 0f)
        val drag = SelectionHandleTouch.grab(1, 100f, 50f, zeroGrid, 0, 0, line = false)
        assertEquals(0 to 0, drag.cell(120f, 70f, zeroGrid, finger = true, inset))
        val zeroCell = SelectionPane(100, 50, 0f, 0f, 24, 80, 0f, 0f)
        assertEquals(0 to 0, drag.cell(120f, 70f, zeroCell, finger = false, inset))
    }
}
