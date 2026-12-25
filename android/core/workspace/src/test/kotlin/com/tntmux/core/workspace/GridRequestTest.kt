package com.tntmux.core.workspace

import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.testing.FakeConnection
import com.tntmux.core.testing.snapshot
import com.tntmux.ffi.WindowGrid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A [WindowSizing]'s grid requests, without its tile: which ones it refuses, how it saves a grid
 * before it asks tmux for it, and how it clamps a presentation. [WindowSizingTest] sizes whole
 * tiles.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GridRequestTest {
    @Test
    fun aRequestWhileNotLiveEditingPanesOrSwitchingWindowsCreatesNoWork() = runTest {
        for (refusal in listOf("not Live", "editing panes", "switching windows")) {
            val f = GridRequestFixture(this)
            f.pin()
            fun refuse(refused: Boolean) {
                when (refusal) {
                    "not Live" -> f.tile.live = !refused
                    "editing panes" -> f.tile.editingPanes = refused
                    else -> f.tile.switchingWindow = refused
                }
            }
            refuse(true)
            f.sizing.requestGrid(TerminalGrid(100, 30))
            assertEquals(refusal, GridUpdateState(), f.sizing.gridUpdate.value)
            advanceTimeBy(1000)
            runCurrent()
            assertEquals(refusal, 1, f.connection.windowSizes.size)
            assertEquals(refusal, listOf(TerminalGrid(80, 24)), f.tile.saved)
            // The same request, once nothing refuses it, is saved and sent.
            refuse(false)
            f.sizing.requestGrid(TerminalGrid(100, 30))
            advanceTimeBy(1000)
            runCurrent()
            assertEquals(refusal, WindowGrid(100u, 30u), f.connection.windowSizes.last().second)
            assertEquals(refusal, TerminalGrid(100, 30), f.tile.saved.last())
        }
    }

    @Test
    fun persistenceFailureSendsNoCommandAndRetryKeepsRequestedGrid() = runTest {
        val f = GridRequestFixture(this)
        f.pin()
        f.tile.saveFailure = IllegalStateException("disk full")
        f.sizing.requestGrid(TerminalGrid(100, 30))
        advanceTimeBy(500)
        runCurrent()
        assertEquals(1, f.connection.windowSizes.size)
        assertTrue(f.sizing.gridUpdate.value.pending)
        assertEquals("disk full", f.sizing.gridUpdate.value.error)
        f.tile.saveFailure = null
        f.sizing.retryGrid()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(WindowGrid(100u, 30u), f.connection.windowSizes.last().second)
        assertNull(f.sizing.gridUpdate.value.error)
    }

    @Test
    fun suspendedGridCommitResumesBeforeRemoteEffectAndLatestPendingWins() = runTest {
        val f = GridRequestFixture(this)
        f.pin()
        val gate = CompletableDeferred<Unit>()
        f.tile.saveGate = gate
        f.sizing.requestGrid(TerminalGrid(100, 30))
        advanceTimeBy(500)
        runCurrent()
        assertEquals(1, f.connection.windowSizes.size)
        f.sizing.requestGrid(TerminalGrid(120, 40))
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(
            listOf(TerminalGrid(80, 24), TerminalGrid(100, 30), TerminalGrid(120, 40)),
            f.tile.saved,
        )
        assertEquals(
            listOf(80, 100, 120),
            f.connection.windowSizes.map { it.second!!.columns.toInt() },
        )
        assertEquals(TerminalGrid(120, 40), f.tile.frameGrid)
        assertEquals(GridUpdateState(), f.sizing.gridUpdate.value)
    }

    @Test
    fun aPresentationBeyondTmuxsLargestGridIsSentClampedAndNeverSaved() = runTest {
        val f = GridRequestFixture(this)
        f.pin()
        f.sizing.presentGrid(TerminalGrid(1000, 300))
        assertTrue(f.sizing.gridUpdate.value.pending)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(WindowGrid(512u, 256u), f.connection.windowSizes.last().second)
        assertEquals(listOf(TerminalGrid(80, 24)), f.tile.saved)
    }
}

/** A [WindowSizing] for a Live tile that shows [connection]'s one window, at 80×24. */
private class GridRequestFixture(scope: TestScope) {
    val connection = FakeConnection(snapshot())
    val tile = SizedTile(connection)
    val sizing = WindowSizing(null, scope.backgroundScope, tile)

    /** Pins the window at its own grid, as the tile's first snapshot does. */
    suspend fun pin() {
        val window = connection.snapshot().windows.single()
        checkNotNull(sizing.pinWindow(tile.generation, connection, window))
        tile.frameGrid = checkNotNull(sizing.confirmPendingPin(connection.snapshot())).grid()
    }
}

/**
 * The tile that a [GridRequestFixture] sizes, on the [fake] connection: each test sets its state,
 * and a reseed shows the grid that tmux then has.
 */
private class SizedTile(private val fake: FakeConnection) : WindowSizing.Tile {
    override var live = true
    override val snapshotInstalled = true
    override var editingPanes = false
    override var switchingWindow = false
    override val generation = 1L
    override val connection: TerminalConnection = fake
    override val routeClosed = false
    override val outputWanted = true
    override val presentationForeground = true
    override val boundWindowId: ULong? = null
    override val canAcquirePin = true
    override var frameGrid: TerminalGrid? = null
    override var snapshotInstalls = 0L

    /** The grids saved, in order. */
    val saved = mutableListOf<TerminalGrid>()
    var saveGate: CompletableDeferred<Unit>? = null
    var saveFailure: Exception? = null

    override suspend fun commitGrid(grid: TerminalGrid) {
        saveGate?.await()
        saveFailure?.let { throw it }
        saved += grid
    }

    override fun isCurrentConnection(generation: Long, connection: TerminalConnection) =
        generation == this.generation && connection === this.connection

    override suspend fun reseed(generation: Long, needed: () -> Boolean) {
        if (!needed()) return
        snapshotInstalls++
        frameGrid = fake.snapshots.last().windows.single().grid()
    }

    override fun fail(
        generation: Long,
        connection: TerminalConnection,
        message: String,
        retryable: Boolean,
        gone: TargetLoss?,
    ) = error("Sizing failed the connection: $message")
}
