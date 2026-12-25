package com.tntmux.feature.desktop

import com.tntmux.core.connections.TmuxClientSize
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.TileTextSize
import com.tntmux.core.testing.CollectionFixture
import com.tntmux.core.testing.twoTileCollection
import com.tntmux.core.workspace.TileGridResize
import com.tntmux.core.workspace.fontDp
import com.tntmux.core.workspace.grid
import com.tntmux.ffi.WindowGrid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ClientSizeCycleTest {
    private val start = TileRect(width = 480f, height = 320f)
    private val metrics = WindowRenderMetrics(TerminalGrid(80, 24), 12f, 6f, 12f, 480, 288)

    private fun collection() =
        twoTileCollection().copy(tiles = twoTileCollection().tiles.map { it.copy(bounds = start) })

    @Test
    fun doubleTappedGripsCycleOtherClientSizesAndMatchThemInBothResizeModes() = runTest {
        // Default mode: exact cells at the current text size, within the handle's limits.
        val exact = cellsResize(start, TerminalGrid(120, 40), metrics, 1f)
        assertEquals(TerminalGrid(120, 40), exact.grid)
        assertEquals(12f, exact.fontDp, 0f)
        assertEquals(start.copy(width = 720f, height = 32f + 480f), exact.bounds)
        val zoomed = WindowRenderMetrics(TerminalGrid(80, 24), 24f, 12f, 24f, 960, 576)
        assertEquals(
            TileGridResize(start.copy(width = 360f, height = 272f), TerminalGrid(60, 20), 12f),
            cellsResize(start, TerminalGrid(60, 20), zoomed, 2f),
        )
        // A client smaller than the smallest tile gets the fewest whole cells that fill one.
        assertEquals(
            TileGridResize(start.copy(width = 162f, height = 128f), TerminalGrid(27, 8), 12f),
            cellsResize(start, TerminalGrid(2, 2), metrics, 1f),
        )
        assertEquals(
            TerminalGrid(512, 256),
            cellsResize(start, TerminalGrid(60_000, 60_000), metrics, 1f).grid,
        )
        // Only metrics that still describe the tile's grid can size it.
        assertEquals(exact, shownResize(start, TerminalGrid(120, 40), metrics, metrics.grid, 1f))
        assertNull(shownResize(start, TerminalGrid(120, 40), metrics, TerminalGrid(90, 30), 1f))
        assertNull(shownResize(start, TerminalGrid(120, 40), null, metrics.grid, 1f))
        // The cycle keeps its first listing's order, uses each client's latest size, wraps, and
        // only an
        // applied match moves it on.
        val laptop = TmuxClientSize("/dev/pts/1", 120, 40)
        val desk = TmuxClientSize("/dev/pts/2", 200, 50)
        val cycle = ClientSizeCycle()
        assertEquals(laptop to 0, cycle.peek("a", listOf(laptop, desk)))
        assertEquals(
            "Not applied: the same client again",
            laptop to 0,
            cycle.peek("a", listOf(laptop, desk)),
        )
        cycle.advance()
        assertEquals(
            desk.copy(columns = 210) to 1,
            cycle.peek("a", listOf(desk.copy(columns = 210), laptop)),
        )
        cycle.advance()
        assertEquals(laptop to 0, cycle.peek("a", listOf(laptop, desk)))
        assertEquals("Another tile starts over", desk to 0, cycle.peek("b", listOf(desk, laptop)))
        cycle.advance()
        assertEquals("Another set of clients starts over", desk to 0, cycle.peek("b", listOf(desk)))
        cycle.advance()
        assertEquals(desk to 0, cycle.peek("b", listOf(desk)))
        assertNull(cycle.peek("b", emptyList()))
        cycle.advance()
        assertEquals("A reset stays reset", laptop to 0, cycle.peek("b", listOf(laptop, desk)))
        cycle.advance()
        cycle.forget()
        assertEquals(laptop to 0, cycle.peek("b", listOf(laptop, desk)))
        // A grip resizes in scale mode any time; otherwise only a Live, settled terminal.
        assertTrue(
            resizeAdmitted(
                scale = true,
                live = false,
                gridPending = true,
                paneEditing = true,
                switching = false,
            ),
        )
        assertTrue(
            resizeAdmitted(
                scale = false,
                live = true,
                gridPending = false,
                paneEditing = false,
                switching = false,
            ),
        )
        for (blocked in
            listOf(
                listOf(true, true, false, false, true),
                listOf(false, false, false, false, false),
                listOf(false, true, true, false, false),
                listOf(false, true, false, true, false),
            )) assertFalse(
            blocked.toString(),
            resizeAdmitted(blocked[0], blocked[1], blocked[2], blocked[3], blocked[4]),
        )
        // Scale mode: the new grid is durable before it is sent, keeps the bounds, and drops the
        // anchor.
        val f =
            CollectionFixture(
                this,
                collection().let {
                    it.copy(
                        tiles =
                            it.tiles.map { tile ->
                                tile.copy(textSize = TileTextSize(12f, metrics.grid))
                            },
                    )
                },
            )
        f.owner.foregroundEntry()
        runCurrent()
        val target = f.owner.controller("a")!!
        f.repo.gateOnWrite = f.repo.writes + 1
        f.repo.writeGate = CompletableDeferred()
        val scaled = f.owner.scaleTileGrid("a", start, metrics.grid, TerminalGrid(120, 40))
        runCurrent()
        assertEquals(1, f.raw.connections.first().windowSizes.size)
        f.repo.writeGate!!.complete(Unit)
        runCurrent()
        assertTrue(scaled.await())
        val tile = f.repo.saved.tiles.first()
        assertEquals(TerminalGrid(120, 40), tile.grid)
        assertNull(tile.textSize)
        assertEquals(start, tile.bounds)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(WindowGrid(120u, 40u), f.raw.connections.first().windowSizes.last().second)
        assertEquals(TerminalGrid(120, 40), target.frame.value!!.grid)
        // Stale bounds or grid, or a closed tile, change nothing.
        val saved = f.repo.saved
        for ((bounds, grid) in
            listOf(start.moved(1f, 0f) to TerminalGrid(120, 40), start to metrics.grid)) {
            assertFalse(
                f.owner
                    .scaleTileGrid("a", bounds, grid, TerminalGrid(90, 30))
                    .also { runCurrent() }
                    .await(),
            )
        }
        assertEquals(saved, f.repo.saved)
        f.owner.closeTile("b")
        runCurrent()
        val closed = f.repo.saved
        assertFalse(
            f.owner
                .scaleTileGrid("b", start, metrics.grid, TerminalGrid(90, 30))
                .also { runCurrent() }
                .await(),
        )
        assertEquals(closed, f.repo.saved)
        assertEquals(TerminalGrid(120, 40), target.frame.value!!.grid)
        f.finish()
    }
}
