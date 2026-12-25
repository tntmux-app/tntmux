package com.tntmux.feature.desktop

import org.connectbot.terminal.SelectionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** Where a selection shows: its highlight, its handles, and its toolbar, at density 2. */
class SelectionGeometryTest {
    // An 80×24 pane at (100, 50), in cells 10 px wide and 20 px high, all of it showing.
    private val pane = SelectionPane(100, 50, 10f, 20f, 24, 80, 800f, 480f)
    private val desktop = PixelRect(0, 0, 1000, 1000)

    private fun selection(
        start: IntArray?,
        end: IntArray?,
        rows: List<IntArray> = emptyList(),
        mode: SelectionMode = SelectionMode.CHARACTER,
        extending: Boolean = false,
        dragging: Boolean = false,
    ) = SelectionInput(7u, rows, start, end, end, mode, extending, dragging)

    private fun shown(
        selection: SelectionInput,
        pane: SelectionPane = this.pane,
        desktop: PixelRect = this.desktop,
    ) = selectionGeometry("t", pane, selection, desktop, density = 2f)

    @Test
    fun theHighlightCoversItsRowsCellsAndTheHandlesPointToItsEnds() {
        val geometry =
            shown(
                selection(
                    intArrayOf(3, 2),
                    intArrayOf(4, 3),
                    listOf(intArrayOf(3, 2, 5), intArrayOf(4, 0, 3)),
                ),
            )
        assertSame(pane, geometry.pane)
        assertEquals(7uL, geometry.paneId)
        assertEquals(SelectionMode.CHARACTER, geometry.mode)
        assertEquals(
            listOf(PixelRect(120, 110, 40, 20), PixelRect(100, 130, 40, 20)),
            geometry.highlights,
        )
        // 24 dp handles, centered on their cells: the start's above its line, the end's below.
        assertEquals(PixelRect(101, 62, 48, 48) to PixelRect(111, 150, 48, 48), geometry.handles)
        assertEquals(true to false, geometry.handlePointsDown)
        // The toolbar sits 8 dp below the end's handle, at its column.
        assertEquals(SelectionBarAt("t", 130, 214, SelectionMode.CHARACTER), geometry.bar)
        // An end outside the view has no handle.
        assertEquals(
            null to PixelRect(111, 150, 48, 48),
            shown(selection(null, intArrayOf(4, 3))).handles,
        )
        assertEquals(
            PixelRect(101, 62, 48, 48) to null,
            shown(selection(intArrayOf(3, 2), null)).handles,
        )
    }

    @Test
    fun theToolbarStaysWithinTheDesktopAndWaitsForTheFingerThatMovesTheSelection() {
        // Without room below, it sits above the end's line, and the desktop's right edge holds it.
        val low = selection(intArrayOf(9, 0), intArrayOf(10, 70))
        assertEquals(
            SelectionBarAt("t", 580, 90, SelectionMode.CHARACTER),
            shown(low, desktop = PixelRect(0, 0, 900, 400)).bar,
        )
        // Nor does it leave the desktop's top left.
        assertEquals(
            SelectionBarAt("t", 0, 0, SelectionMode.CHARACTER),
            shown(
                    selection(intArrayOf(0, 0), intArrayOf(0, 0)),
                    desktop = PixelRect(0, 0, 200, 150),
                )
                .bar,
        )
        // A finger extending the selection hides its handles too, and one dragging a handle
        // keeps them.
        val extending = shown(selection(intArrayOf(3, 2), intArrayOf(4, 3), extending = true))
        assertEquals(null to null, extending.handles)
        assertNull(extending.bar)
        val dragging = shown(selection(intArrayOf(3, 2), intArrayOf(4, 3), dragging = true))
        assertEquals(PixelRect(101, 62, 48, 48) to PixelRect(111, 150, 48, 48), dragging.handles)
        assertNull(dragging.bar)
    }

    @Test
    fun lineModesHandlesArePillsAcrossTheMiddleOfTheirRows() {
        // 48 by 18 dp pills, at the middle of the pane's grid: side by side, 8 dp apart, on one
        // row.
        val line = SelectionMode.LINE
        assertEquals(
            PixelRect(396, 102, 96, 36) to PixelRect(508, 102, 96, 36),
            shown(selection(intArrayOf(3, 0), intArrayOf(3, 79), mode = line)).handles,
        )
        assertEquals(
            PixelRect(452, 102, 96, 36) to PixelRect(452, 142, 96, 36),
            shown(selection(intArrayOf(3, 0), intArrayOf(5, 79), mode = line)).handles,
        )
        // A pane narrower than its grid centers them on what shows.
        assertEquals(
            PixelRect(202, 102, 96, 36) to PixelRect(202, 142, 96, 36),
            shown(
                    selection(intArrayOf(3, 0), intArrayOf(5, 79), mode = line),
                    pane = pane.copy(width = 300f),
                )
                .handles,
        )
        assertEquals(
            SelectionBarAt("t", 890, 234, line),
            shown(
                    selection(intArrayOf(3, 0), intArrayOf(5, 79), mode = line),
                    desktop = PixelRect(0, 0, 1210, 1000),
                )
                .bar,
        )
    }

    @Test
    fun edgeRowAndEdgeColumnHandlesFlipAndClampInsideVisibleContent() {
        // Row 0 col 0..4 ("hello"): start flips below row 0 (pointing up), clamps inside left,
        // and overlapping handles separate cleanly without overlapping.
        val topLeft = shown(selection(intArrayOf(0, 0), intArrayOf(0, 4)))
        assertEquals(PixelRect(100, 70, 48, 48), topLeft.handles.first)
        assertEquals(PixelRect(148, 70, 48, 48), topLeft.handles.second)
        assertEquals(false to false, topLeft.handlePointsDown)

        // Short words on row 0 and last row separate cleanly without overlapping.
        val shortTop = shown(selection(intArrayOf(0, 0), intArrayOf(0, 2)))
        assertEquals(PixelRect(100, 70, 48, 48) to PixelRect(148, 70, 48, 48), shortTop.handles)
        val shortMid = shown(selection(intArrayOf(0, 10), intArrayOf(0, 11)))
        assertEquals(PixelRect(162, 70, 48, 48) to PixelRect(210, 70, 48, 48), shortMid.handles)
        val shortBottomRight = shown(selection(intArrayOf(23, 77), intArrayOf(23, 79)))
        assertEquals(
            PixelRect(804, 462, 48, 48) to PixelRect(852, 462, 48, 48),
            shortBottomRight.handles,
        )

        // Last row col 75..79: end flips above its row (pointing down) and clamps inside right.
        val bottomRight = shown(selection(intArrayOf(23, 75), intArrayOf(23, 79)))
        assertEquals(PixelRect(852, 462, 48, 48), bottomRight.handles.second)
        assertEquals(true to true, bottomRight.handlePointsDown)

        // Two-row wrapped selections where endCol < startCol do NOT teleport non-overlapping
        // handles, while vertically+horizontally overlapping pairs preserve left/right order.
        val wrappedTop = shown(selection(intArrayOf(0, 70), intArrayOf(1, 0)))
        assertEquals(PixelRect(781, 70, 48, 48) to PixelRect(100, 90, 48, 48), wrappedTop.handles)
        val wrappedBottom = shown(selection(intArrayOf(22, 70), intArrayOf(23, 0)))
        assertEquals(
            PixelRect(781, 442, 48, 48) to PixelRect(100, 462, 48, 48),
            wrappedBottom.handles,
        )
        val wrappedOverlap = shown(selection(intArrayOf(0, 10), intArrayOf(1, 9)))
        assertEquals(
            PixelRect(200, 70, 48, 48) to PixelRect(152, 90, 48, 48),
            wrappedOverlap.handles,
        )

        // Single-cell selection on row 0 col 0 separates coinciding flipped handles cleanly.
        val singleTopLeft = shown(selection(intArrayOf(0, 0), intArrayOf(0, 0)))
        assertEquals(PixelRect(100, 70, 48, 48), singleTopLeft.handles.first)
        assertEquals(PixelRect(148, 70, 48, 48), singleTopLeft.handles.second)

        // Single-cell selection at bottom-right corner pulls start left so both stay inside right.
        val singleBottomRight = shown(selection(intArrayOf(23, 79), intArrayOf(23, 79)))
        assertEquals(PixelRect(804, 462, 48, 48), singleBottomRight.handles.first)
        assertEquals(PixelRect(852, 462, 48, 48), singleBottomRight.handles.second)

        // Narrow panes (< 2*size and < size) clamp without exceeding bounds.
        val narrowPane = SelectionPane(100, 50, 10f, 20f, 24, 7, 70f, 480f)
        val narrow = shown(selection(intArrayOf(0, 0), intArrayOf(0, 0)), pane = narrowPane)
        assertEquals(PixelRect(100, 70, 48, 48) to PixelRect(122, 70, 48, 48), narrow.handles)
        val ultraNarrowPane = SelectionPane(100, 50, 10f, 20f, 24, 3, 30f, 480f)
        val ultraNarrow =
            shown(selection(intArrayOf(0, 0), intArrayOf(0, 0)), pane = ultraNarrowPane)
        assertEquals(PixelRect(100, 70, 48, 48) to PixelRect(100, 70, 48, 48), ultraNarrow.handles)

        // Short 2-, 3-, and 4-row panes keep start.top <= end.top (never inverted) with accurate
        // stem direction toward each cell center.
        val tinyPane = SelectionPane(100, 50, 10f, 20f, 2, 10, 100f, 40f)
        val tiny = shown(selection(intArrayOf(0, 0), intArrayOf(1, 9)), pane = tinyPane)
        assertEquals(PixelRect(100, 50, 48, 48), tiny.handles.first)
        assertEquals(PixelRect(152, 50, 48, 48), tiny.handles.second)

        val threeRowPane = SelectionPane(100, 50, 10f, 20f, 3, 20, 200f, 60f)
        val threeRow = shown(selection(intArrayOf(0, 0), intArrayOf(2, 5)), pane = threeRowPane)
        assertEquals(PixelRect(100, 50, 48, 48), threeRow.handles.first)
        assertEquals(PixelRect(148, 62, 48, 48), threeRow.handles.second)
        assertEquals(false to true, threeRow.handlePointsDown)

        val fourRowPane = SelectionPane(100, 50, 10f, 20f, 4, 20, 200f, 80f)
        val fourRow = shown(selection(intArrayOf(1, 2), intArrayOf(2, 5)), pane = fourRowPane)
        assertEquals(PixelRect(100, 50, 48, 48), fourRow.handles.first)
        assertEquals(PixelRect(148, 82, 48, 48), fourRow.handles.second)
        assertEquals(true to false, fourRow.handlePointsDown)

        // Off-screen content falls back to content bounds without crashing.
        val offscreen =
            selectionGeometry(
                "t",
                pane,
                selection(intArrayOf(3, 2), intArrayOf(4, 3)),
                PixelRect(0, 0, 50, 40),
                density = 2f,
            )
        assertEquals(PixelRect(101, 62, 48, 48), offscreen.handles.first)
    }

    @Test
    fun gestureExclusionRectsCoverEdgeHandlesMergeOverlapsAndRespectBudget() {
        // Middle-of-screen handles produce no exclusion rects.
        assertEquals(
            emptyList<PixelRect>(),
            selectionGestureExclusionRects(
                PixelRect(300, 200, 48, 48) to PixelRect(400, 200, 48, 48),
                paddingLeft = 0,
                paddingTop = 0,
                viewWidth = 800,
                viewHeight = 1200,
                density = 2f,
            ),
        )
        // Null handles, empty view, and off-screen handles (vertically or horizontally) produce no
        // exclusion rects.
        assertEquals(
            emptyList<PixelRect>(),
            selectionGestureExclusionRects(null to null, 0, 0, 800, 1200, 2f),
        )
        assertEquals(
            emptyList<PixelRect>(),
            selectionGestureExclusionRects(
                PixelRect(0, 100, 48, 48) to null,
                0,
                0,
                0,
                1200,
                2f,
            ),
        )
        assertEquals(
            emptyList<PixelRect>(),
            selectionGestureExclusionRects(
                PixelRect(0, 100, 48, 48) to null,
                0,
                0,
                800,
                0,
                2f,
            ),
        )
        assertEquals(
            emptyList<PixelRect>(),
            selectionGestureExclusionRects(
                PixelRect(0, 1400, 48, 48) to PixelRect(-200, 100, 48, 48),
                0,
                0,
                800,
                1200,
                2f,
            ),
        )
        assertEquals(
            emptyList<PixelRect>(),
            selectionGestureExclusionRects(
                PixelRect(1000, 100, 48, 48) to null,
                0,
                0,
                800,
                1200,
                2f,
            ),
        )
        // Two overlapping left-edge handles merge into one rect (respecting
        // paddingLeft/paddingTop);
        // overlapping right-edge handles also merge taking the wider left reach.
        val merged =
            selectionGestureExclusionRects(
                PixelRect(0, 100, 48, 48) to PixelRect(24, 120, 48, 48),
                paddingLeft = 10,
                paddingTop = 10,
                viewWidth = 800,
                viewHeight = 1200,
                density = 2f,
            )
        assertEquals(listOf(PixelRect(0, 62, 130, 164)), merged)

        val mergedRight =
            selectionGestureExclusionRects(
                PixelRect(752, 100, 48, 48) to PixelRect(730, 120, 48, 48),
                paddingLeft = 0,
                paddingTop = 0,
                viewWidth = 800,
                viewHeight = 1200,
                density = 2f,
            )
        assertEquals(listOf(PixelRect(682, 52, 118, 164)), mergedRight)

        val bothEdges =
            selectionGestureExclusionRects(
                PixelRect(0, 100, 48, 48) to PixelRect(752, 500, 48, 48),
                paddingLeft = 0,
                paddingTop = 0,
                viewWidth = 800,
                viewHeight = 1200,
                density = 2f,
            )
        assertEquals(
            listOf(PixelRect(0, 52, 96, 144), PixelRect(704, 452, 96, 144)),
            bothEdges,
        )

        // Separate left-edge handles stay capped to 200 dp (400 px at density 2) total height:
        // partially truncates the second span when budget remains, and drops spans once exhausted.
        val partialBudget =
            selectionGestureExclusionRects(
                PixelRect(0, 50, 48, 220) to PixelRect(0, 600, 48, 220),
                paddingLeft = 0,
                paddingTop = 0,
                viewWidth = 800,
                viewHeight = 1200,
                density = 2f,
            )
        assertEquals(2, partialBudget.size)
        assertEquals(400, partialBudget.sumOf { it.height })

        val exhaustedBudget =
            selectionGestureExclusionRects(
                PixelRect(0, 50, 48, 340) to PixelRect(0, 700, 48, 100),
                paddingLeft = 0,
                paddingTop = 0,
                viewWidth = 800,
                viewHeight = 1200,
                density = 2f,
            )
        assertEquals(1, exhaustedBudget.size)
        assertEquals(400, exhaustedBudget.sumOf { it.height })
    }
}
