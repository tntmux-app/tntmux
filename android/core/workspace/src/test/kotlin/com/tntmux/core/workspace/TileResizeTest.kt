package com.tntmux.core.workspace

import com.tntmux.core.connections.toCore
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.TileTextSize
import com.tntmux.core.testing.CollectionFixture
import com.tntmux.core.testing.identity
import com.tntmux.core.testing.snapshot
import com.tntmux.core.testing.twoTileCollection
import com.tntmux.ffi.CloseReason
import com.tntmux.ffi.WindowGrid
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TileResizeTest {
    private val start = TileRect(width = 480f, height = 320f)
    private val startingGrid = TerminalGrid(80, 24)
    private val resized =
        TileGridResize(
            bounds = start.copy(width = 600f),
            grid = TerminalGrid(100, 24),
            fontDp = 12f,
        )

    private fun collection() =
        twoTileCollection().copy(tiles = twoTileCollection().tiles.map { it.copy(bounds = start) })

    @Test
    fun addingAWindowNeverCopiesAnotherWindowsFontAnchorOrGrid() = runTest {
        val f =
            CollectionFixture(
                this,
                collection().let {
                    it.copy(
                        tiles =
                            it.tiles.map { tile ->
                                tile.copy(textSize = TileTextSize(12f, startingGrid))
                            },
                    )
                },
            )
        val seed = f.seed
        f.seed = { id ->
            seed(id).let { screen ->
                if (id != 42uL) screen
                else
                    screen.copy(
                        windows =
                            screen.windows +
                                screen.windows
                                    .single()
                                    .copy(
                                        id = 4u,
                                        active = false,
                                        panes =
                                            screen.windows.single().panes.map { it.copy(id = 9u) },
                                    ),
                    )
            }
        }
        f.owner.foregroundEntry()
        runCurrent()
        val source = f.repo.saved.tiles.first()
        val added = f.owner.addWindow("a", 4u)
        runCurrent()
        assertTrue(added.await())
        val tile = f.repo.saved.tiles.single { it.id != "a" && it.id != "b" }
        assertNull(tile.textSize)
        assertEquals(startingGrid, tile.grid)
        assertEquals(source, f.repo.saved.tiles.first())
        assertEquals(3, f.raw.openCalls)
        f.finish()
    }

    @Test
    fun recoveryAndActiveOrFinishingPaneEditsRejectCompetingHandleRequests() = runTest {
        val f = CollectionFixture(this, collection())
        f.seed = { id ->
            snapshot()
                .copy(
                    sessionId = id,
                    identity = identity.toCore(),
                    windows =
                        snapshot().windows.map { w ->
                            val pane = w.panes.single().copy(width = 39u)
                            if (id == 43uL) w.copy(id = 3u, panes = listOf(pane.copy(id = 8u)))
                            else
                                w.copy(
                                    panes = listOf(pane, pane.copy(id = 9u, x = 40u, width = 40u)),
                                )
                        },
                )
        }
        f.owner.foregroundEntry()
        runCurrent()
        val target = f.owner.controller("a")!!
        suspend fun rejected() {
            val edit = f.owner.resizeTile("a", start, resized.bounds, resized, startingGrid)
            runCurrent()
            assertFalse(edit.await())
            assertEquals(start, f.repo.saved.tiles.first().bounds)
        }
        target.setPaneEditMode(PaneEditMode.REARRANGE)
        assertEquals(PaneEditMode.REARRANGE, target.paneEditMode.value)
        rejected()
        val gate = CompletableDeferred<Unit>()
        f.raw.connections.first().swaps.gate = gate
        target.swapPanes(target.frame.value!!, 7u, 9u)
        runCurrent()
        assertTrue(target.paneEditUpdate.value.pending)
        target.setPaneEditMode(PaneEditMode.NONE)
        rejected()
        gate.complete(Unit)
        runCurrent()
        f.checkGate = CompletableDeferred()
        f.raw.listeners.first().onClosed(CloseReason.TRANSPORT_LOST)
        runCurrent()
        assertTrue(target.state.value is TerminalUiState.Reconnecting)
        rejected()
        f.checkGate!!.complete(Unit)
        runCurrent()
        assertTrue(target.state.value is TerminalUiState.Live)
        assertTrue(
            f.raw.connections.all { c ->
                c.windowSizes.filter { it.second != null }.all { it.second == WindowGrid(80u, 24u) }
            },
        )
        f.finish()
    }

    @Test
    fun completeHandleIntentIsDurableBeforeOneRemoteEditAndLaterTextStepChangesTextSize() =
        runTest {
            val f = CollectionFixture(this, collection())
            f.owner.foregroundEntry()
            runCurrent()
            val target = f.owner.controller("a")!!
            f.repo.gateOnWrite = f.repo.writes + 1
            f.repo.writeGate = CompletableDeferred()
            val edit = f.owner.resizeTile("a", start, resized.bounds, resized, startingGrid)
            runCurrent()
            assertEquals(start, f.repo.saved.tiles.first().bounds)
            assertNull(f.repo.saved.tiles.first().fontDp())
            assertEquals(1, f.raw.connections.first().windowSizes.size)
            f.repo.writeGate!!.complete(Unit)
            runCurrent()
            assertTrue(edit.await())
            assertEquals(resized.grid, f.repo.saved.tiles.first().grid)
            assertEquals(12f, f.repo.saved.tiles.first().fontDp()!!, 0f)
            assertEquals(1, f.raw.connections.first().windowSizes.size)
            advanceTimeBy(500)
            runCurrent()
            assertEquals(
                listOf(WindowGrid(80u, 24u), WindowGrid(100u, 24u)),
                f.raw.connections.first().windowSizes.map { it.second },
            )
            assertEquals(resized.grid, target.frame.value!!.grid)
            assertEquals(1, f.raw.connections.last().windowSizes.size)
            target.stepText(true)
            advanceTimeBy(500)
            runCurrent()
            assertEquals(TerminalGrid(91, 22), target.frame.value!!.grid)
            assertEquals(12f * 24f / 22f, f.repo.saved.tiles.first().fontDp()!!, 1e-4f)
            assertEquals(resized.bounds, f.repo.saved.tiles.first().bounds)
            val tiles = f.repo.saved.tiles
            val preference = f.owner.settings.update { it.copy(scaleTilesOnResize = true) }
            runCurrent()
            assertTrue(preference.await())
            assertTrue(f.preferences.saved.scaleTilesOnResize)
            assertEquals(tiles, f.repo.saved.tiles)
            assertEquals(3, f.raw.connections.first().windowSizes.size)
            // The battery-saver frame cap is presentation-only too.
            val cap = f.owner.settings.update { it.copy(limitOutputFrameRate = true) }
            runCurrent()
            assertTrue(cap.await())
            assertTrue(f.preferences.saved.limitOutputFrameRate)
            assertEquals(tiles, f.repo.saved.tiles)
            // So is terminal text for every accessibility service.
            val text = f.owner.settings.update { it.copy(terminalTextForAllAccessibility = true) }
            runCurrent()
            assertTrue(text.await())
            assertTrue(f.preferences.saved.terminalTextForAllAccessibility)
            assertEquals(tiles, f.repo.saved.tiles)
            val marks = f.owner.settings.update { it.copy(showFrameRateClasses = true) }
            runCurrent()
            assertTrue(marks.await())
            assertTrue(f.preferences.saved.showFrameRateClasses)
            assertEquals(tiles, f.repo.saved.tiles)
            // Whole-pixel rows snap only the drawn text: grids and saved sizes stay as they are.
            val whole = f.owner.settings.update { it.copy(wholePixelRows = true) }
            runCurrent()
            assertTrue(whole.await())
            assertTrue(f.preferences.saved.wholePixelRows)
            assertEquals(tiles, f.repo.saved.tiles)
            assertEquals(3, f.raw.connections.first().windowSizes.size)
            f.finish()
        }

    @Test
    fun failedStalePendingAndClosedHandleEditsNeverMutateTheRemoteGrid() = runTest {
        val f = CollectionFixture(this, collection())
        f.owner.foregroundEntry()
        runCurrent()
        suspend fun rejected(
            expectedBounds: TileRect = start,
            expectedGrid: TerminalGrid = startingGrid,
        ) {
            val result =
                f.owner.resizeTile("a", expectedBounds, resized.bounds, resized, expectedGrid)
            runCurrent()
            assertFalse(result.await())
        }
        f.repo.writeFailure = IOException("disk full")
        rejected()
        assertEquals(start, f.repo.saved.tiles.first().bounds)
        assertNull(f.repo.saved.tiles.first().fontDp())
        f.repo.writeFailure = null
        rejected(expectedBounds = start.moved(10f, 0f))
        rejected(expectedGrid = TerminalGrid(100, 24))
        val target = f.owner.controller("a")!!
        target.applySavedGridIntent(TerminalGrid(90, 24))
        runCurrent()
        rejected()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(2, f.raw.connections.first().windowSizes.size)
        f.owner.closeTile("a")
        runCurrent()
        rejected()
        assertEquals(listOf("b"), f.repo.saved.tiles.map { it.id })
        assertEquals(Triple(2uL, null, false), f.raw.connections.first().windowSizes.last())
        val closedRequests = f.raw.connections.first().windowSizes.toList()
        val closed = f.owner.resizeTile("a", start, start, null, null)
        runCurrent()
        assertFalse(closed.await())
        target.applySavedGridIntent(resized.grid)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(closedRequests, f.raw.connections.first().windowSizes)
        f.finish()
    }

    @Test
    fun scaleHandleWorksOfflineClearsFontAnchorAndNeverReconnectsOrChangesGrid() = runTest {
        val initial =
            collection()
                .copy(
                    autoResume = false,
                    tiles =
                        collection().tiles.map {
                            it.copy(textSize = TileTextSize(12f, TerminalGrid(80, 24)))
                        },
                )
        val f = CollectionFixture(this, initial)
        // Offline: a navigation-only entry keeps an exited workspace disconnected.
        f.owner.foregroundEntry(deliberate = false)
        runCurrent()
        val rejected = f.owner.resizeTile("a", start, resized.bounds, resized, startingGrid)
        runCurrent()
        assertFalse(rejected.await())
        assertEquals(initial.tiles, f.repo.saved.tiles)
        val changed = f.owner.resizeTile("a", start, resized.bounds, null, null)
        runCurrent()
        assertTrue(changed.await())
        assertEquals(startingGrid, f.repo.saved.tiles.first().grid)
        assertNull(f.repo.saved.tiles.first().fontDp())
        assertEquals(resized.bounds, f.repo.saved.tiles.first().bounds)
        assertEquals(initial.tiles.last(), f.repo.saved.tiles.last())
        assertEquals(0, f.raw.openCalls)
        f.finish()
    }

    @Test
    fun recoveryWaitingOnHandleSaveAcquiresOnlyTheNewDurableGridWithoutRescalingItsFont() =
        runTest {
            val f = CollectionFixture(this, collection())
            f.owner.foregroundEntry()
            runCurrent()
            val target = f.owner.controller("a")!!
            f.repo.gateOnWrite = f.repo.writes + 1
            f.repo.writeGate = CompletableDeferred()
            val edit = f.owner.resizeTile("a", start, resized.bounds, resized, startingGrid)
            runCurrent()
            f.raw.listeners.first().onClosed(CloseReason.TRANSPORT_LOST)
            runCurrent()
            assertTrue(target.state.value is TerminalUiState.Reconnecting)
            assertEquals(
                3,
                f.raw.openCalls,
            ) // Replacement reaches binding, then waits for the collection mutex.
            assertTrue(f.raw.connections.last().windowSizes.isEmpty())
            f.repo.writeGate!!.complete(Unit)
            runCurrent()
            assertTrue(edit.await())
            advanceTimeBy(500)
            runCurrent()
            assertSame(target, f.owner.controller("a"))
            assertTrue(target.state.value is TerminalUiState.Live)
            assertEquals(resized.grid, target.frame.value!!.grid)
            assertEquals(
                listOf(Triple(2uL, resized.grid.toCore(), true)),
                f.raw.connections.last().windowSizes,
            )
            assertEquals(12f, f.repo.saved.tiles.first().fontDp()!!, 0f)
            assertEquals(resized.bounds, f.repo.saved.tiles.first().bounds)
            assertEquals(1, f.raw.connections[1].windowSizes.size)
            f.finish()
        }

    @Test
    fun sameConnectionRefreshDuringSaveCannotStrandTheCommittedHandleIntent() = runTest {
        val f = CollectionFixture(this, collection())
        f.owner.foregroundEntry()
        runCurrent()
        val target = f.owner.controller("a")!!
        f.repo.gateOnWrite = f.repo.writes + 1
        f.repo.writeGate = CompletableDeferred()
        val edit = f.owner.resizeTile("a", start, resized.bounds, resized, startingGrid)
        runCurrent()
        val snapshot = CompletableDeferred<Unit>()
        f.raw.connections.first().snapshotGate = snapshot
        f.raw.listeners.first().onResyncRequired()
        runCurrent()
        f.repo.writeGate!!.complete(Unit)
        runCurrent()
        assertTrue(edit.await())
        assertEquals(1, f.raw.connections.first().windowSizes.size)
        snapshot.complete(Unit)
        runCurrent()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(resized.grid, target.frame.value!!.grid)
        assertFalse(target.gridUpdate.value.pending)
        assertEquals(
            listOf(WindowGrid(80u, 24u), WindowGrid(100u, 24u)),
            f.raw.connections.first().windowSizes.map { it.second },
        )
        assertEquals(12f, f.repo.saved.tiles.first().fontDp()!!, 0f)
        assertEquals(2, f.raw.openCalls)
        f.finish()
    }

    @Test
    fun exitDuringHandleWriteKeepsLayoutButNeverSendsItsLateGridCommand() = runTest {
        val f = CollectionFixture(this, collection())
        f.owner.foregroundEntry()
        runCurrent()
        f.repo.gateOnWrite = f.repo.writes + 1
        f.repo.writeGate = CompletableDeferred()
        val edit = f.owner.resizeTile("a", start, resized.bounds, resized, startingGrid)
        runCurrent()
        f.owner.exit()
        runCurrent()
        f.repo.writeGate!!.complete(Unit)
        runCurrent()
        assertFalse(edit.await())
        advanceTimeBy(500)
        runCurrent()
        assertFalse(f.repo.saved.autoResume)
        assertEquals(resized.bounds, f.repo.saved.tiles.first().bounds)
        assertEquals(resized.grid, f.repo.saved.tiles.first().grid)
        assertEquals(12f, f.repo.saved.tiles.first().fontDp()!!, 0f)
        assertTrue(f.workspace.state.value.sessions.isEmpty())
        assertEquals(
            listOf(1, 1),
            f.raw.connections.map { connection ->
                connection.windowSizes.count { it.second != null }
            },
        )
        assertEquals(
            listOf(Triple(2uL, null, false), Triple(3uL, null, false)),
            f.raw.connections.map { it.windowSizes.last() },
        )
    }
}
