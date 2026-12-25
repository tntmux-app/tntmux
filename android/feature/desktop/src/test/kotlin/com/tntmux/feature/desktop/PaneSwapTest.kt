package com.tntmux.feature.desktop

import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.testing.FakeTerminalEngine
import com.tntmux.core.testing.snapshot
import com.tntmux.core.workspace.TerminalPane
import com.tntmux.core.workspace.TerminalWindowFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PaneSwapTest {
    @Test
    fun paneSwapHitTestingUsesVisibleHalfOpenRectsAndClipsEveryEdge() {
        val pane = snapshot().windows.single().panes.single()
        val engine = FakeTerminalEngine()
        val frame =
            TerminalWindowFrame(
                2u,
                TerminalGrid(80, 24),
                listOf(
                    TerminalPane(
                        pane.copy(id = 99u, visible = false, width = 80u, height = 24u),
                        engine,
                    ),
                    TerminalPane(pane.copy(width = 39u, height = 10u), engine),
                    TerminalPane(
                        pane.copy(id = 8u, x = 40u, y = 11u, width = 40u, height = 13u),
                        engine,
                    ),
                ),
            )
        fun hit(x: Float, y: Float) = swapPaneAt(frame, x, y, 2f, 3f, 140, 60)
        assertEquals(7uL, hit(0f, 0f))
        assertEquals(7uL, hit(77f, 29f))
        assertEquals(8uL, hit(80f, 33f))
        assertEquals(8uL, hit(139f, 59f))
        for ((x, y) in
            listOf(
                -1f to 0f,
                0f to -1f,
                140f to 40f,
                90f to 60f,
                78f to 0f,
                0f to 30f,
                80f to 32f,
                79f to 33f,
                Float.NaN to 0f,
                0f to Float.NaN,
            )) {
            assertNull("Hit at $x,$y", hit(x, y))
        }
        assertNull(swapPaneAt(frame.copy(panes = emptyList()), 1f, 1f, 2f, 3f, 140, 60))
    }
}
