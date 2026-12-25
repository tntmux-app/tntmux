package com.tntmux.feature.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a step of a touch on a tile's terminal does, and in what order. */
class TerminalTouchActsTest {
    private val cell = TileCell(7u, 3, 4)
    private val asked = mutableListOf<TileCell>()

    private fun acts(
        step: TileTouchStep,
        scrollOnly: Boolean = false,
        allowsRemoteInput: Boolean = !scrollOnly,
        allowsLocalInspect: Boolean = !scrollOnly,
        selectionShown: Boolean = false,
        link: String? = null,
    ) =
        terminalTouchActs(
            step,
            allowsRemoteInput = allowsRemoteInput,
            allowsLocalInspect = allowsLocalInspect,
            selectionShown = selectionShown,
        ) {
            asked += it
            link
        }

    @Test
    fun aStepsActsComeInTheOrderTheDesktopAppliesThem() {
        val start = TileSelectStep.Start(7u, 3, 4, word = true, x = 10f, y = 20f)
        val step =
            TileTouchStep(
                scroll = 7uL to 12f,
                pinch = listOf(1f to 0, 1.5f to 1),
                swipe = 30f to 1,
                fling = 7u,
                stop = true,
                select = start,
            )
        assertEquals(
            listOf(
                TerminalTouchAct.StopFling,
                TerminalTouchAct.Scroll(7u, 12f),
                TerminalTouchAct.Pinch(1f, 0),
                TerminalTouchAct.Pinch(1.5f, 1),
                TerminalTouchAct.Swipe(30f, 1),
                TerminalTouchAct.Fling(7u),
                TerminalTouchAct.Select(start),
            ),
            acts(step),
        )
        // A tile that only scrolls, its input off, takes only the history's parts.
        assertEquals(
            listOf(
                TerminalTouchAct.StopFling,
                TerminalTouchAct.Scroll(7u, 12f),
                TerminalTouchAct.Fling(7u),
            ),
            acts(step.copy(tap = 7u, at = cell, mouse = TileMouseStep.Click), scrollOnly = true),
        )
        assertTrue("no link asked for", asked.isEmpty())
    }

    @Test
    fun aTapFocusesItsPaneOrClearsTheSelectionAndTheMouseGetsItsStep() {
        assertEquals(
            listOf(TerminalTouchAct.FocusPane(7u)),
            acts(TileTouchStep(tap = 7u, at = cell)),
        )
        assertEquals(
            listOf(TerminalTouchAct.ClearSelection),
            acts(TileTouchStep(tap = 7u, at = cell), selectionShown = true),
        )
        assertEquals(
            listOf(TerminalTouchAct.Mouse(TileMouseStep.Click)),
            acts(TileTouchStep(mouse = TileMouseStep.Click, at = cell)),
        )
        assertEquals(
            listOf(TerminalTouchAct.Mouse(TileMouseStep.Cancel)),
            acts(TileTouchStep(mouse = TileMouseStep.Cancel)),
        )
    }

    @Test
    fun aLinkTakesATapOrTheProgramsClickExceptATapOverASelection() {
        val url = "https://example.com/7"
        assertEquals(
            listOf(TerminalTouchAct.ShowLink(url)),
            acts(TileTouchStep(tap = 7u, at = cell), link = url),
        )
        assertEquals(
            "even when the program takes the mouse",
            listOf(TerminalTouchAct.ShowLink(url)),
            acts(TileTouchStep(mouse = TileMouseStep.Click, at = cell), link = url),
        )
        assertEquals(listOf(cell, cell), asked)
        asked.clear()
        assertEquals(
            "a tap over a selection still clears it",
            listOf(TerminalTouchAct.ClearSelection),
            acts(TileTouchStep(tap = 7u, at = cell), selectionShown = true, link = url),
        )
        assertTrue(asked.isEmpty())
        assertEquals(
            listOf(TerminalTouchAct.ShowLink(url)),
            acts(
                TileTouchStep(mouse = TileMouseStep.Click, at = cell),
                selectionShown = true,
                link = url,
            ),
        )
    }

    @Test
    fun localInspectAllowsScrollingSelectionAndLinksWithoutRemoteFocusOrMouse() {
        val start = TileSelectStep.Start(7u, 3, 4, word = true, x = 10f, y = 20f)
        val url = "https://example.com/stale"
        assertEquals(
            listOf(
                TerminalTouchAct.StopFling,
                TerminalTouchAct.Scroll(7u, 12f),
                TerminalTouchAct.Pinch(1.25f, 1),
                TerminalTouchAct.Swipe(24f, 1),
                TerminalTouchAct.Fling(7u),
                TerminalTouchAct.Select(start),
            ),
            acts(
                TileTouchStep(
                    scroll = 7uL to 12f,
                    pinch = listOf(1.25f to 1),
                    swipe = 24f to 1,
                    fling = 7u,
                    stop = true,
                    select = start,
                    tap = 7u,
                    mouse = TileMouseStep.Click,
                ),
                allowsRemoteInput = false,
                allowsLocalInspect = true,
            ),
        )
        assertEquals(
            "tapping a link still opens it locally while disconnected",
            listOf(TerminalTouchAct.ShowLink(url)),
            acts(
                TileTouchStep(tap = 7u, at = cell),
                allowsRemoteInput = false,
                allowsLocalInspect = true,
                link = url,
            ),
        )
        assertEquals(
            "tapping clears an active local selection while disconnected",
            listOf(TerminalTouchAct.ClearSelection),
            acts(
                TileTouchStep(tap = 7u, at = cell),
                allowsRemoteInput = false,
                allowsLocalInspect = true,
                selectionShown = true,
            ),
        )
        assertTrue(
            "tapping without a selection or link never sends FocusPane when disconnected",
            acts(
                    TileTouchStep(tap = 7u, at = cell),
                    allowsRemoteInput = false,
                    allowsLocalInspect = true,
                )
                .isEmpty(),
        )
        assertTrue(
            "mouse steps never emit when disconnected",
            acts(
                    TileTouchStep(mouse = TileMouseStep.Click, at = cell),
                    allowsRemoteInput = false,
                    allowsLocalInspect = true,
                )
                .isEmpty(),
        )
    }
}
