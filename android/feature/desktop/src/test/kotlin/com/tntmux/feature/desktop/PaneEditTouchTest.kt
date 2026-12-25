package com.tntmux.feature.desktop

import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.testing.FakeTerminalEngine
import com.tntmux.core.testing.snapshot
import com.tntmux.core.workspace.PaneEditMode
import com.tntmux.core.workspace.TerminalPane
import com.tntmux.core.workspace.TerminalWindowFrame
import com.tntmux.ffi.PaneDivider
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A touch on the focused terminal while its panes are edited (docs/behavior/desktop-gestures.md,
 * "Pane divider resizing and rearranging"): a divider's drag, or a drag from one pane onto another
 * that swaps them.
 */
class PaneEditTouchTest {
    // Panes 7 (columns 0–38) and 8 (40–79) beside each other, 24 rows; divider 0 between them
    // (column 39), an
    // unavailable horizontal one across pane 7 and an available one across pane 8 (row 12). The
    // grid starts at (100, 50)
    // in 10 by 20 px cells.
    private val pane = snapshot().windows.single().panes.single()
    private val engine = FakeTerminalEngine()
    private val frame =
        TerminalWindowFrame(
            2u,
            TerminalGrid(80, 24),
            listOf(
                TerminalPane(pane.copy(width = 39u, height = 24u), engine),
                TerminalPane(pane.copy(id = 8u, x = 40u, width = 40u, height = 24u), engine),
            ),
            dividers =
                listOf(
                    PaneDivider(0u, true, 39u, 0u, 24u, true),
                    PaneDivider(1u, false, 0u, 10u, 39u, false),
                    PaneDivider(2u, false, 40u, 12u, 40u, true),
                ),
        )

    private fun touch(mode: PaneEditMode) =
        PaneEditTouch(mode, frame, 100f, 50f, 10f, 20f, 800, 480, radius = 24f, slop = 8f)

    private fun f(id: Long, x: Float, y: Float) = DesktopPointer(id, x, y)

    @Test
    fun aDividersFingerSelectsItPreviewsWholeCellsAndCommitsOnTheLift() {
        val t = touch(PaneEditMode.RESIZE)
        // On divider 0 (its center line at x 495).
        assertEquals(PaneEditTouchStep(select = 0u), t.observe(listOf(f(1, 500f, 150f))))
        assertEquals(PaneEditTouchStep(preview = 0u to 0), t.observe(listOf(f(1, 504f, 300f))))
        assertEquals(PaneEditTouchStep(preview = 0u to 3), t.observe(listOf(f(1, 531f, 160f))))
        assertEquals(PaneEditTouchStep(preview = 0u to -2), t.observe(listOf(f(1, 480f, 150f))))
        assertEquals(
            PaneEditTouchStep(previewEnds = true, resize = 0u to -2),
            t.observe(emptyList()),
        )
        assertEquals("then nothing", PaneEditTouchStep(), t.observe(emptyList()))
        // A horizontal divider moves by rows (its center line at y 300).
        val rows = touch(PaneEditMode.RESIZE)
        assertEquals(PaneEditTouchStep(select = 2u), rows.observe(listOf(f(1, 600f, 305f))))
        assertEquals(PaneEditTouchStep(preview = 2u to 2), rows.observe(listOf(f(1, 640f, 350f))))
        assertEquals(
            PaneEditTouchStep(previewEnds = true, resize = 2u to 2),
            rows.observe(emptyList()),
        )
        // Back where it started, nothing commits.
        val back = touch(PaneEditMode.RESIZE)
        back.observe(listOf(f(1, 495f, 150f)))
        back.observe(listOf(f(1, 530f, 150f)))
        back.observe(listOf(f(1, 495f, 150f)))
        assertEquals(PaneEditTouchStep(previewEnds = true), back.observe(emptyList()))
        // Off every available divider (on the unavailable one, and far away), the finger is still
        // the edit's: nothing.
        for ((x, y) in listOf(200f to 250f, 120f to 60f)) {
            val off = touch(PaneEditMode.RESIZE)
            assertEquals(PaneEditTouchStep(), off.observe(listOf(f(1, x, y))))
            assertEquals(PaneEditTouchStep(), off.observe(listOf(f(1, x + 50f, y))))
            assertEquals(PaneEditTouchStep(previewEnds = true), off.observe(emptyList()))
        }
    }

    @Test
    fun aSecondFingerOrTheDesktopCancelsADividersDrag() {
        val second = touch(PaneEditMode.RESIZE)
        second.observe(listOf(f(1, 495f, 150f)))
        second.observe(listOf(f(1, 525f, 150f)))
        assertEquals(
            PaneEditTouchStep(previewEnds = true),
            second.observe(listOf(f(1, 525f, 150f), f(2, 300f, 300f))),
        )
        assertEquals(PaneEditTouchStep(), second.observe(listOf(f(2, 300f, 300f))))
        assertEquals(PaneEditTouchStep(), second.observe(emptyList()))
        val taken = touch(PaneEditMode.RESIZE)
        taken.observe(listOf(f(1, 495f, 150f)))
        taken.observe(listOf(f(1, 525f, 150f)))
        assertEquals(PaneEditTouchStep(previewEnds = true), taken.drain())
        assertEquals(PaneEditTouchStep(), taken.drain())
        val cancelled = touch(PaneEditMode.RESIZE)
        cancelled.observe(listOf(f(1, 495f, 150f)))
        assertEquals(
            PaneEditTouchStep(previewEnds = true),
            cancelled.observe(emptyList(), cancelled = true),
        )
        // Its finger gone while another stays: cancelled.
        val swapped = touch(PaneEditMode.RESIZE)
        swapped.observe(listOf(f(1, 495f, 150f)))
        assertEquals(
            PaneEditTouchStep(previewEnds = true),
            swapped.observe(listOf(f(2, 300f, 300f))),
        )
        assertEquals("no touch yet", PaneEditTouchStep(), touch(PaneEditMode.RESIZE).drain())
        val two = touch(PaneEditMode.RESIZE)
        assertEquals(
            "two fingers at once are nothing",
            PaneEditTouchStep(),
            two.observe(listOf(f(1, 495f, 150f), f(2, 300f, 300f))),
        )
        assertEquals(
            "nor anything after",
            PaneEditTouchStep(),
            two.observe(listOf(f(1, 495f, 150f))),
        )
    }

    @Test
    fun aDragFromOnePaneOntoAnotherPicksThemAndSwapsThemOnTheLift() {
        val t = touch(PaneEditMode.REARRANGE)
        assertEquals(PaneEditTouchStep(), t.observe(listOf(f(1, 150f, 150f))))
        assertEquals("within the slop", PaneEditTouchStep(), t.observe(listOf(f(1, 155f, 155f))))
        assertEquals(PaneEditTouchStep(choose = 7uL to null), t.observe(listOf(f(1, 170f, 150f))))
        assertEquals(
            "off every pane",
            PaneEditTouchStep(choose = 7uL to null),
            t.observe(listOf(f(1, 50f, 150f))),
        )
        assertEquals(PaneEditTouchStep(choose = 7uL to 8uL), t.observe(listOf(f(1, 600f, 150f))))
        assertEquals(
            PaneEditTouchStep(choose = null to null, swap = 7uL to 8uL),
            t.observe(emptyList()),
        )
        // Back onto its own pane: no swap.
        val back = touch(PaneEditMode.REARRANGE)
        back.observe(listOf(f(1, 150f, 150f)))
        back.observe(listOf(f(1, 600f, 150f)))
        assertEquals(
            PaneEditTouchStep(choose = 7uL to null),
            back.observe(listOf(f(1, 160f, 150f))),
        )
        assertEquals(PaneEditTouchStep(choose = null to null), back.observe(emptyList()))
        // From outside every pane (the divider's column), only a destination: no swap.
        val outside = touch(PaneEditMode.REARRANGE)
        outside.observe(listOf(f(1, 495f, 150f)))
        assertEquals(
            PaneEditTouchStep(choose = null to 8uL),
            outside.observe(listOf(f(1, 600f, 150f))),
        )
        assertEquals(PaneEditTouchStep(choose = null to null), outside.observe(emptyList()))
        // A tap only clears the picks.
        val tap = touch(PaneEditMode.REARRANGE)
        tap.observe(listOf(f(1, 150f, 150f)))
        assertEquals(PaneEditTouchStep(choose = null to null), tap.observe(emptyList()))
        // A second finger, or the desktop taking it, cancels: picks cleared, no swap.
        val second = touch(PaneEditMode.REARRANGE)
        second.observe(listOf(f(1, 150f, 150f)))
        second.observe(listOf(f(1, 600f, 150f)))
        assertEquals(
            PaneEditTouchStep(choose = null to null),
            second.observe(listOf(f(1, 600f, 150f), f(2, 300f, 300f))),
        )
        val taken = touch(PaneEditMode.REARRANGE)
        taken.observe(listOf(f(1, 150f, 150f)))
        taken.observe(listOf(f(1, 600f, 150f)))
        assertEquals(PaneEditTouchStep(choose = null to null), taken.drain())
    }
}
