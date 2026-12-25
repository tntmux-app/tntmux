package com.tntmux.core.workspace

import com.tntmux.core.input.ExtraKey
import com.tntmux.core.input.ModifierLatch
import com.tntmux.core.input.TerminalModifier
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.TileRect
import com.tntmux.core.model.TileTextSize
import com.tntmux.core.model.connectionFingerprint
import com.tntmux.core.model.withTileBounds
import com.tntmux.core.testing.CollectionFixture
import com.tntmux.core.testing.FakeConnection
import com.tntmux.core.testing.FakeTerminalEngine
import com.tntmux.core.testing.FakeTerminalService
import com.tntmux.core.testing.FakeTileOwner
import com.tntmux.core.testing.NoTileEnergy
import com.tntmux.core.testing.host
import com.tntmux.core.testing.identity
import com.tntmux.core.testing.snapshot
import com.tntmux.core.testing.tileTarget
import com.tntmux.core.testing.twoTileCollection
import com.tntmux.ffi.PaneCommand as CorePaneCommand
import com.tntmux.ffi.RetryClass
import com.tntmux.ffi.StructureEvent
import com.tntmux.ffi.StructureKind
import com.tntmux.ffi.TntmuxException
import com.tntmux.ffi.WindowGrid
import com.tntmux.programs.Neovim
import com.tntmux.programs.Pagers
import com.tntmux.programs.ProgramChoice
import com.tntmux.programs.Programs
import com.tntmux.programs.TmuxModes
import com.tntmux.programs.Vim
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WindowSwitchTest {
    @Test
    fun switchingPersistsBeforeRemoteChangesAndRetainsTileGeometryGridAndSharedOwner() = runTest {
        val f = fixture(this)
        f.owner.foregroundEntry()
        runCurrent()
        val controller = f.owner.controller("a")!!
        val old = f.repo.saved.tiles.single()
        val connection = f.raw.connections.single()
        val frame = controller.frame.value
        f.repo.writeGate = CompletableDeferred()
        f.repo.gateOnWrite = f.repo.writes + 1
        val switch = f.owner.switchWindow("a", 3u)
        runCurrent()
        assertTrue(switch.await())
        assertTrue(controller.windowSwitch.value.pending)
        assertEquals(old, f.repo.saved.tiles.single())
        assertSame(frame, controller.frame.value)
        assertEquals(TerminalBinding(2u, 7u), controller.binding.value)
        assertEquals(1, connection.windowSizes.size)
        assertEquals(PasteRequestResult.NOT_LIVE, controller.paste("blocked"))
        assertEquals(
            PasteRequestResult.NOT_LIVE,
            controller.pasteFromClipboard { error("Do not read while switching") },
        )
        controller.toggleModifier(TerminalModifier.CTRL, lock = false)
        controller.pressExtraKey(ExtraKey.ESCAPE)
        controller.toggleModifier(TerminalModifier.SHIFT, lock = false)
        assertEquals(ModifierLatch(), controller.engine.modifierLatch.value)
        assertTrue((controller.engine as FakeTerminalEngine).dispatched.isEmpty())
        val generation = controller.engine.mouseScrollState.generation
        assertFalse(controller.dispatchMouseInput(7u, generation, byteArrayOf(1), false))
        assertTrue(controller.dispatchMouseInput(7u, generation, byteArrayOf(2), true))
        controller.retryGrid()
        controller.stepText(true)
        controller.focusPane(7u)
        controller.setPaneEditMode(PaneEditMode.RESIZE)
        // (A bound action's split or zoom would edit the window being left.)
        controller.splitPane(beside = true)
        controller.zoomPane()
        assertFalse(controller.selectWindow(2u))
        runCurrent()
        assertEquals(1, connection.windowSizes.size)
        assertEquals(7uL, connection.inputs.single().first)
        assertTrue(connection.swaps.edits.isEmpty())
        f.repo.writeGate!!.complete(Unit)
        runCurrent()
        assertEquals(old.copy(windowId = 3u, paneId = 8u), f.repo.saved.tiles.single())
        assertSame(controller, f.owner.controller("a"))
        assertEquals(TerminalBinding(3u, 8u), controller.binding.value)
        assertEquals(old.grid, controller.frame.value!!.grid)
        assertEquals(GridUpdateState(), controller.windowSwitch.value)
        assertEquals(listOf(2uL, 2uL, 3uL), connection.windowSizes.map { it.first })
        assertEquals(listOf(true, false, true), connection.windowSizes.map { it.third })
        assertNull(connection.windowSizes[1].second)
        assertEquals(1, f.raw.openCalls)
        assertEquals(0, connection.detaches)
        assertEquals(PasteRequestResult.QUEUED, controller.paste("destination"))
        runCurrent()
        assertEquals(8uL, connection.pastes.single().paneId)
        f.owner.switchWindow("a", 2u)
        runCurrent()
        assertEquals(old, f.repo.saved.tiles.single())
        assertEquals(1, f.raw.openCalls)
        f.finish()
    }

    @Test
    fun alreadyOwnedLinkedWindowFocusesItsTileWithoutDeletingOrRebindingTheSource() = runTest {
        // A middle tile separates a and b in fullscreen swipe order so moving fullscreen from a to
        // b drops a from the fullscreen presentation set.
        val base = twoTileCollection().withTileBounds()
        val middle =
            base.tiles
                .first()
                .copy(
                    id = "m",
                    hostId = "other",
                    sessionId = 44u,
                    windowId = 4u,
                    paneId = 9u,
                    bounds = TileRect(16f, 0f, 640f, 480f),
                )
        val f = fixture(this, base.copy(tiles = base.tiles + middle))
        f.owner.foregroundEntry()
        runCurrent()
        val tiles = f.repo.saved.tiles
        val source = f.owner.controller("a")!!
        val target = f.owner.controller("b")!!
        val switch = f.owner.switchWindow("a", 3u)
        runCurrent()
        assertTrue(switch.await())
        assertEquals("b", f.repo.saved.focusedTileId)
        assertEquals(tiles.toSet(), f.repo.saved.tiles.toSet())
        assertSame(source, f.owner.controller("a"))
        assertSame(target, f.owner.controller("b"))
        assertEquals(TerminalBinding(2u, 7u), source.binding.value)
        assertEquals(listOf(1, 1), f.raw.connections.map { it.windowSizes.size })
        assertEquals(2, f.raw.openCalls)
        // Admission runs again in the controller, so concurrent selectors cannot pin duplicates.
        assertTrue(source.selectWindow(3u))
        runCurrent()
        assertEquals(GridUpdateState(), source.windowSwitch.value)
        assertEquals(tiles.toSet(), f.repo.saved.tiles.toSet())
        assertEquals(TerminalBinding(2u, 7u), source.binding.value)
        assertEquals(listOf(1, 1), f.raw.connections.map { it.windowSizes.size })
        assertNull(f.repo.saved.fullscreenTileId)
        // In fullscreen, the same choice moves fullscreen to that tile and returns the source's
        // saved grid: the source's fit is never sent, and it shows the grid it showed before.
        val shown = source.frame.value!!.grid
        f.owner.fullscreen("a")
        runCurrent()
        source.presentGrid(TerminalGrid(100, 30))
        assertTrue(f.owner.switchWindow("a", 3u).also { runCurrent() }.await())
        assertEquals("b", f.repo.saved.fullscreenTileId)
        assertEquals("b", f.repo.saved.focusedTileId)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(listOf(1, 1), f.raw.connections.map { it.windowSizes.size })
        assertEquals(shown, source.frame.value!!.grid)
        f.finish()
    }

    @Test
    fun switchingWindowsInFullscreenPinsTheFitOnTheNewWindowAndKeepsTheSavedGrid() = runTest {
        val f = fixture(this)
        f.owner.foregroundEntry()
        runCurrent()
        val controller = f.owner.controller("a")!!
        val connection = f.raw.connections.single()
        val saved = f.repo.saved.tiles.single().grid!!
        f.owner.fullscreen("a")
        runCurrent()
        controller.presentGrid(TerminalGrid(100, 30))
        advanceTimeBy(500)
        runCurrent()
        assertEquals(Triple(2uL, WindowGrid(100u, 30u), false), connection.windowSizes.last())
        assertTrue(f.owner.switchWindow("a", 3u).also { runCurrent() }.await())
        runCurrent()
        assertEquals(Triple(3uL, WindowGrid(100u, 30u), true), connection.windowSizes.last())
        assertEquals(saved, f.repo.saved.tiles.single().grid)
        assertEquals("a", f.repo.saved.fullscreenTileId)
        f.owner.fullscreen(null)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(
            Triple(3uL, WindowGrid(saved.columns.toUShort(), saved.rows.toUShort()), false),
            connection.windowSizes.last(),
        )
        f.finish()
    }

    @Test
    fun failedSaveMissingWindowAndInvalidAdmissionLeaveTheOriginalTerminalUsable() = runTest {
        for (failure in 0..2) {
            val f = fixture(this)
            assertFalse(f.owner.switchWindow("a", 3u).also { runCurrent() }.await())
            f.owner.foregroundEntry()
            runCurrent()
            val controller = f.owner.controller("a")!!
            val old = f.repo.saved.tiles.single()
            val connection = f.raw.connections.single()
            assertFalse(controller.selectWindow(99u))
            assertTrue(controller.selectWindow(2u))
            assertFalse(f.owner.switchWindow("a", 99u).also { runCurrent() }.await())
            if (failure == 2) {
                val screen = connection.snapshots.single()
                connection.snapshots.clear()
                connection.snapshots.add(screen.copy(windows = screen.windows.take(1)))
            } else
                f.repo.writeFailure =
                    if (failure == 0) IllegalStateException("disk full")
                    else IllegalStateException()
            f.owner.switchWindow("a", 3u)
            runCurrent()
            assertNotNull(controller.windowSwitch.value.error)
            assertFalse(controller.windowSwitch.value.pending)
            assertEquals(old, f.repo.saved.tiles.single())
            assertEquals(TerminalBinding(2u, 7u), controller.binding.value)
            assertTrue(controller.state.value is TerminalUiState.Live)
            assertEquals(PasteRequestResult.QUEUED, controller.paste("original"))
            runCurrent()
            assertEquals(7uL, connection.pastes.single().paneId)
            assertEquals(1, connection.windowSizes.size)
            f.repo.writeFailure = null
            f.finish()
        }
    }

    @Test
    fun switchingIsRejectedDuringDisconnectedGridPaneAndSnapshotTransitions() = runTest {
        val f =
            fixture(
                this,
                twoTileCollection()
                    .copy(
                        autoResume = false,
                        tiles = twoTileCollection().tiles.take(1),
                        focusedTileId = "a",
                    ),
            )
        val seed = f.seed
        f.seed = { id ->
            seed(id).let { screen ->
                screen.copy(
                    windows =
                        screen.windows.map { window ->
                            if (window.id != 2uL) window
                            else
                                window.copy(
                                    panes =
                                        listOf(
                                            window.panes.single().copy(width = 39u),
                                            window.panes
                                                .single()
                                                .copy(id = 9u, x = 40u, width = 40u),
                                        ),
                                )
                        },
                )
            }
        }
        f.owner.foregroundEntry(deliberate = false)
        runCurrent()
        f.owner.foregroundEntry(deliberate = false)
        runCurrent()
        assertEquals(
            "Passive restoration never connects or starts window selection",
            0,
            f.raw.openCalls,
        )
        assertFalse(f.owner.switchWindow("a", 3u).also { runCurrent() }.await())
        assertEquals("Connect this tile before choosing a window.", f.owner.state.value.error)
        f.owner.resume()
        runCurrent()
        val controller = f.owner.controller("a")!!
        val connection = f.raw.connections.single()
        controller.applySavedGridIntent(TerminalGrid(100, 30))
        assertFalse(f.owner.switchWindow("a", 3u).also { runCurrent() }.await())
        assertEquals(
            "Finish the current terminal edit before choosing a window.",
            f.owner.state.value.error,
        )
        advanceTimeBy(500)
        runCurrent()
        controller.setPaneEditMode(PaneEditMode.REARRANGE)
        assertEquals(PaneEditMode.REARRANGE, controller.paneEditMode.value)
        assertFalse(controller.selectWindow(3u))
        connection.swaps.gate = CompletableDeferred()
        controller.swapPanes(controller.frame.value!!, 7u, 9u)
        runCurrent()
        controller.setPaneEditMode(PaneEditMode.NONE)
        assertTrue(controller.paneEditUpdate.value.pending)
        assertFalse(controller.selectWindow(3u))
        connection.swaps.gate!!.complete(Unit)
        runCurrent()
        connection.snapshotGate = CompletableDeferred()
        f.raw.listeners.single().onResyncRequired()
        runCurrent()
        assertFalse(controller.selectWindow(3u))
        connection.snapshotGate!!.complete(Unit)
        runCurrent()
        controller.closeRoute()
        runCurrent()
        assertFalse(controller.selectWindow(3u))
        assertFalse(f.owner.switchWindow("a", 3u).also { runCurrent() }.await())
        assertEquals(TerminalBinding(2u, 7u), controller.binding.value)
        assertTrue(connection.windowSizes.none { it.first == 3uL })
        controller.close()
        runCurrent()
        assertFalse(f.owner.switchWindow("a", 3u).also { runCurrent() }.await())
        assertEquals("Refresh the window catalog first.", f.owner.state.value.error)
        f.finish()
    }

    @Test
    fun switchingDoesNotAliasAnotherHostOrServerGeneration() = runTest {
        for (difference in 0..3) {
            val initial =
                twoTileCollection()
                    .copy(
                        tiles =
                            twoTileCollection().tiles.map { tile ->
                                if (tile.id != "b") tile
                                else
                                    when (difference) {
                                        0 ->
                                            tile.copy(
                                                hostFingerprint =
                                                    host()
                                                        .copy(address = "other-host")
                                                        .connectionFingerprint(),
                                            )
                                        1 ->
                                            tile.copy(
                                                identity =
                                                    tile.identity.copy(
                                                        serverPid = tile.identity.serverPid + 1u,
                                                    ),
                                            )
                                        2 ->
                                            tile.copy(
                                                identity =
                                                    tile.identity.copy(
                                                        serverStarted =
                                                            tile.identity.serverStarted + 1u,
                                                    ),
                                            )
                                        else ->
                                            tile.copy(
                                                windowId = null,
                                                paneId = null,
                                                hostFingerprint =
                                                    host()
                                                        .copy(address = "unresolved-host")
                                                        .connectionFingerprint(),
                                            )
                                    }
                            },
                    )
            val f = fixture(this, initial)
            f.owner.foregroundEntry()
            runCurrent()
            val other = f.repo.saved.tiles.first { it.id == "b" }
            assertTrue(f.owner.switchWindow("a", 3u).also { runCurrent() }.await())
            assertEquals(2, f.repo.saved.tiles.size)
            assertEquals(other, f.repo.saved.tiles.first { it.id == "b" })
            assertEquals(TerminalBinding(3u, 8u), f.owner.controller("a")!!.binding.value)
            assertEquals(3uL, f.repo.saved.tiles.first { it.id == "a" }.windowId)
            f.finish()
        }
    }

    @Test
    fun resizeSavedWhileItsHostIsRemovedCannotResizeARetiredController() = runTest {
        val f = fixture(this)
        f.owner.foregroundEntry()
        runCurrent()
        val connection = f.raw.connections.single()
        val original = f.repo.saved.tiles.single()
        val bounds = original.bounds!!
        val next = bounds.copy(width = bounds.width + 100f)
        val grid = TerminalGrid(100, 24)
        f.repo.writeGate = CompletableDeferred()
        f.repo.gateOnWrite = f.repo.writes + 1
        val resized =
            f.owner.resizeTile("a", bounds, next, TileGridResize(next, grid, 8f), original.grid)
        runCurrent()
        assertFalse(resized.isCompleted)
        f.catalog.value = HostCatalog()
        runCurrent()
        assertNull(f.owner.controller("a"))
        assertFalse(f.owner.state.value.exiting)
        f.repo.writeGate!!.complete(Unit)
        runCurrent()
        assertTrue(resized.await())
        val saved = f.repo.saved.tiles.single()
        assertEquals(next, saved.bounds)
        assertEquals(grid, saved.grid)
        assertEquals(TileTextSize(8f, grid), saved.textSize)
        assertEquals(1, connection.detaches)
        assertEquals(1, f.raw.openCalls)
        assertTrue(
            "A completed save retains intent but never sends sizing to the retired owner",
            connection.windowSizes.none { it.second?.columns == 100u.toUShort() },
        )
        f.finish()
    }

    @Test
    fun queuedAndLateSelectionResultsCannotReopenAClosedRoute() = runTest {
        for (stage in 0..2) {
            val f = fixture(this)
            f.owner.foregroundEntry()
            runCurrent()
            val controller = f.owner.controller("a")!!
            val connection = f.raw.connections.single()
            val frame = controller.frame.value
            val snapshots = connection.snapshotCalls
            val gate = CompletableDeferred<Unit>()
            if (stage > 0) connection.snapshotGate = gate
            assertTrue(controller.selectWindow(3u))
            if (stage > 0) runCurrent()
            if (stage == 1) {
                val tile = f.repo.saved.tiles.single()
                val bounds = tile.bounds!!
                val next = bounds.copy(width = bounds.width + 80f)
                val resized =
                    f.owner.resizeTile(
                        "a",
                        bounds,
                        next,
                        TileGridResize(next, TerminalGrid(100, 24), 8f),
                        tile.grid,
                    )
                runCurrent()
                assertFalse(resized.await())
                assertEquals(tile, f.repo.saved.tiles.single())
            }
            controller.closeRoute()
            runCurrent()
            if (stage == 2)
                connection.snapshotFailure = IllegalStateException("late dead connection")
            gate.complete(Unit)
            runCurrent()
            assertSame(frame, controller.frame.value)
            assertEquals(TerminalBinding(2u, 7u), controller.binding.value)
            assertEquals(GridUpdateState(), controller.windowSwitch.value)
            assertEquals(PasteRequestResult.NOT_LIVE, controller.paste("closed"))
            assertTrue(connection.windowSizes.none { it.first == 3uL })
            if (stage == 0) assertEquals(snapshots, connection.snapshotCalls)
            f.finish()
        }
    }

    @Test
    fun aControllerSwitchesWindowsWithoutReopening() = runTest {
        val service = FakeTerminalService()
        val screen =
            snapshot().let {
                it.copy(
                    windows =
                        it.windows +
                            it.windows
                                .single()
                                .copy(
                                    id = 3u,
                                    panes =
                                        it.windows.single().panes.map { pane ->
                                            pane.copy(id = 8u)
                                        },
                                ),
                )
            }
        val connection = FakeConnection(screen).also { service.connections += it }
        val owner = FakeTileOwner(backgroundScope)
        val controller =
            TerminalController(
                host(),
                42u,
                tileTarget(2u, 7u, TerminalGrid(80, 24)),
                owner,
                NoTileEnergy,
                service,
                TerminalEngineFactory { FakeTerminalEngine() },
                Programs.all,
                backgroundScope,
                StandardTestDispatcher(testScheduler),
                detachDispatcher = StandardTestDispatcher(testScheduler),
                freshLiveReporter = {},
            )
        owner.controller = controller
        assertFalse(controller.selectWindow(3u))
        controller.start()
        runCurrent()
        assertTrue(controller.selectWindow(3u))
        runCurrent()
        assertTrue(controller.state.value is TerminalUiState.Live)
        assertEquals(TerminalBinding(3u, 8u), controller.binding.value)
        assertEquals(1, service.openCalls)
        assertEquals(listOf(2uL, 2uL, 3uL), connection.windowSizes.map { it.first })
        controller.close()
        runCurrent()
    }

    @Test
    fun temporarySnapshotFailureRecoversOriginalTargetAndCancelledSelectionsDoNotPublish() =
        runTest {
            for (failure in 0..3) {
                val f = fixture(this)
                f.owner.foregroundEntry()
                runCurrent()
                val controller = f.owner.controller("a")!!
                val connection = f.raw.connections.single()
                if (failure == 0)
                    connection.snapshotFailure =
                        TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
                else if (failure == 1)
                    connection.snapshotFailure = CancellationException("snapshot cancelled")
                else if (failure == 2)
                    connection.sizeFailure = CancellationException("release cancelled")
                else connection.snapshotFailure = TntmuxException.Protocol(RetryClass.TRANSIENT)
                f.owner.switchWindow("a", 3u)
                runCurrent()
                assertFalse(controller.windowSwitch.value.pending)
                assertTrue(f.raw.connections.all { it.inputs.isEmpty() && it.pastes.isEmpty() })
                if (failure == 2) {
                    assertEquals(3uL, f.repo.saved.tiles.single().windowId)
                    assertFalse(controller.state.value is TerminalUiState.Live)
                    controller.retry()
                    runCurrent()
                    assertEquals(TerminalBinding(3u, 8u), controller.binding.value)
                } else {
                    assertEquals(2uL, f.repo.saved.tiles.single().windowId)
                    assertEquals(TerminalBinding(2u, 7u), controller.binding.value)
                    assertEquals(if (failure == 0) 2 else 1, f.raw.openCalls)
                }
                assertTrue(controller.state.value is TerminalUiState.Live)
                f.finish()
            }
        }

    @Test
    fun failedLeaseTransitionKeepsDurableDestinationAndRetriesItWithoutReplayingInput() = runTest {
        for (acquiring in listOf(false, true)) {
            val f = fixture(this)
            f.owner.foregroundEntry()
            runCurrent()
            val controller = f.owner.controller("a")!!
            val connection = f.raw.connections.single()
            if (acquiring)
                connection.onWindowSize = {
                    connection.sizeFailure = IllegalStateException("acquire failed")
                }
            else connection.sizeFailure = IllegalStateException("release failed")
            // The tile retries by itself; its host check waits here, so input meets it not Live.
            f.checkGate = CompletableDeferred()
            f.owner.switchWindow("a", 3u)
            runCurrent()
            assertEquals(3uL, f.repo.saved.tiles.single().windowId)
            assertFalse(controller.state.value is TerminalUiState.Live)
            assertFalse(controller.windowSwitch.value.pending)
            assertEquals(PasteRequestResult.NOT_LIVE, controller.paste("must not replay"))
            assertEquals(1, connection.detaches)
            f.checkGate!!.complete(Unit)
            runCurrent()
            assertTrue(controller.state.value is TerminalUiState.Live)
            assertEquals(TerminalBinding(3u, 8u), controller.binding.value)
            assertTrue(f.raw.connections.all { it.pastes.isEmpty() && it.inputs.isEmpty() })
            f.finish()
        }
    }

    @Test
    fun connectionFailureDuringBindingSaveRecoversTheDurableChoiceWithoutRestoringTheOldWindow() =
        runTest {
            val f = fixture(this)
            f.owner.foregroundEntry()
            runCurrent()
            val controller = f.owner.controller("a")!!
            val connection = f.raw.connections.single()
            connection.sendGate = CompletableDeferred()
            connection.pasteFailure = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
            assertEquals(PasteRequestResult.QUEUED, controller.paste("preceding input"))
            runCurrent()
            assertEquals(PasteRequestResult.QUEUED, controller.paste("queued old-window input"))
            f.repo.writeGate = CompletableDeferred()
            f.repo.gateOnWrite = f.repo.writes + 1
            f.owner.switchWindow("a", 3u)
            runCurrent()
            assertTrue(controller.windowSwitch.value.pending)
            connection.sendGate!!.complete(Unit)
            runCurrent()
            assertFalse(controller.state.value is TerminalUiState.Live)
            f.repo.writeGate!!.complete(Unit)
            runCurrent()
            assertTrue(controller.state.value is TerminalUiState.Live)
            assertEquals(TerminalBinding(3u, 8u), controller.binding.value)
            assertEquals(3uL, f.repo.saved.tiles.single().windowId)
            assertEquals(3uL, controller.frame.value!!.id)
            assertEquals(2, f.raw.openCalls)
            assertTrue(f.raw.connections.all { it.inputs.isEmpty() && it.pastes.isEmpty() })
            assertEquals(listOf(3uL), f.raw.connections.last().windowSizes.map { it.first })
            f.finish()
        }

    @Test
    fun closeDuringSnapshotOrReleaseCannotPublishLateWindowOrAcquireAfterClose() = runTest {
        for (releasing in listOf(false, true)) {
            val f = fixture(this)
            f.owner.foregroundEntry()
            runCurrent()
            val controller = f.owner.controller("a")!!
            val connection = f.raw.connections.single()
            val gate = CompletableDeferred<Unit>()
            if (releasing) connection.sizeGate = gate else connection.snapshotGate = gate
            f.owner.switchWindow("a", 3u)
            runCurrent()
            assertTrue(controller.windowSwitch.value.pending)
            f.owner.closeTile("a")
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            assertTrue(f.repo.saved.tiles.isEmpty())
            assertNull(f.owner.controller("a"))
            assertEquals(GridUpdateState(), controller.windowSwitch.value)
            assertTrue(connection.windowSizes.none { it.first == 3uL && it.third })
            assertEquals(1, connection.detaches)
            assertTrue(controller.state.value is TerminalUiState.Closed)
            f.finish()
        }
    }

    @Test
    fun changedSessionIsNeverReboundAndUnavailablePaneKeepsTheOriginalWindow() = runTest {
        for (change in 0..2) {
            val f = fixture(this)
            f.owner.foregroundEntry()
            runCurrent()
            val controller = f.owner.controller("a")!!
            val connection = f.raw.connections.single()
            val old = f.repo.saved.tiles.single()
            val screen = connection.snapshots.single()
            connection.snapshots.clear()
            connection.snapshots.add(
                when (change) {
                    0 -> screen.copy(sessionId = 99u)
                    1 -> screen.copy(identity = screen.identity!!.copy(serverStarted = 999u))
                    else ->
                        screen.copy(
                            windows =
                                screen.windows.map { window ->
                                    if (window.id == 3uL)
                                        window.copy(
                                            panes = window.panes.map { it.copy(visible = false) },
                                        )
                                    else window
                                },
                        )
                },
            )
            f.owner.switchWindow("a", 3u)
            runCurrent()
            assertEquals(old, f.repo.saved.tiles.single())
            assertEquals(TerminalBinding(2u, 7u), controller.binding.value)
            assertEquals(change == 2, controller.state.value is TerminalUiState.Live)
            // A changed session is gone: the tile says so.
            assertEquals(
                TargetLoss.SESSION.takeIf { change < 2 },
                controller.state.value.lostTarget,
            )
            assertTrue(connection.windowSizes.none { it.first == 3uL })
            f.finish()
        }
    }

    @Test
    fun shellTitleNotificationsRefreshOnlyMetadataAndAccountForSequenceWithoutReseeding() =
        runTest {
            val f = fixture(this)
            f.owner.foregroundEntry()
            runCurrent()
            val controller = f.owner.controller("a")!!
            val connection = f.raw.connections.single()
            val frame = controller.frame.value
            val engine = controller.engine as FakeTerminalEngine
            val baselineCount = engine.replaced.size
            val snapshots = connection.snapshotCalls
            val listener = f.raw.listeners.single()
            val sequence = connection.snapshots.single().watermark
            listener.onPaneTitle(sequence + 1u, 7u, "build: café\\tools")
            listener.onPaneTitle(sequence + 2u, 8u, "logs")
            listener.onPaneTitle(
                sequence + 6u,
                999u,
                "unknown pane",
                previousSequence = sequence + 2u,
            )
            listener.onPaneDelta(7u, sequence + 7u, "continued output".encodeToByteArray())
            runCurrent()
            assertEquals(
                listOf("build: café\\tools", "logs"),
                controller.windows.value.map { it.shellTitle },
            )
            assertEquals(
                mapOf(7uL to "build: café\\tools", 8uL to "logs"),
                controller.paneTitles.value,
            )
            assertEquals(listOf("shell", "editor"), controller.windows.value.map { it.name })
            assertSame(frame, controller.frame.value)
            assertEquals(snapshots, connection.snapshotCalls)
            assertEquals(baselineCount, engine.replaced.size)
            assertEquals("continued output", engine.writes.single().decodeToString())
            listener.onPaneTitle(sequence + 1u, 7u, "stale")
            runCurrent()
            assertEquals("build: café\\tools", controller.windows.value.first().shellTitle)
            f.finish()
        }

    @Test
    fun panesProgramsComeFromSnapshotsAndNotificationsAndEachChoiceGoesWithItsCommand() = runTest {
        val f = fixture(this)
        val seed = f.seed
        // Snapshots give each pane's program as its typed metadata does.
        f.seed = { id ->
            seed(id).let { screen ->
                screen.copy(
                    windows =
                        screen.windows.map { window ->
                            window.copy(
                                panes =
                                    window.panes.map {
                                        it.copy(
                                            command =
                                                CorePaneCommand(
                                                    if (it.id == 7uL) "bash" else "",
                                                    false,
                                                ),
                                        )
                                    },
                            )
                        },
                )
            }
        }
        f.owner.foregroundEntry()
        runCurrent()
        val controller = f.owner.controller("a")!!
        val connection = f.raw.connections.single()
        val engine = controller.engine as FakeTerminalEngine
        val snapshots = connection.snapshotCalls
        val listener = f.raw.listeners.single()
        val sequence = connection.snapshots.single().watermark
        fun commands() =
            controller.programs.panes.value.facts.mapValues { (_, facts) ->
                PaneCommand(facts.command, facts.inMode)
            }
        fun choices() = controller.programs.panes.value.choices
        assertEquals(
            mapOf(7uL to PaneCommand("bash", false), 8uL to PaneCommand("", false)),
            commands(),
        )
        fun report(offset: UInt, pane: ULong, command: String, inMode: Boolean = false) =
            listener.onPaneCommand(sequence + offset, pane, PaneCommand(command, inMode))
        report(1u, 7u, "codex")
        report(2u, 8u, "less", inMode = true)
        listener.onPaneCommand(
            sequence + 6u,
            999u,
            PaneCommand("vim", false),
            previousSequence = sequence + 2u,
        )
        listener.onPaneDelta(
            7u,
            sequence + 8u,
            "continued output".encodeToByteArray(),
            previousSequence = sequence + 6u,
        )
        runCurrent()
        assertEquals(
            mapOf(7uL to PaneCommand("codex", false), 8uL to PaneCommand("less", true)),
            commands(),
        )
        assertEquals("continued output", engine.writes.single().decodeToString())
        assertEquals(snapshots, connection.snapshotCalls)
        // A choice is for the command its pane runs: one made for another, or for a pane not known,
        // is ignored.
        controller.programs.choose(7u, ProgramChoice("codex", Vim))
        controller.programs.choose(8u, ProgramChoice("vim", null))
        controller.programs.choose(99u, ProgramChoice("less", null))
        controller.programs.choose(8u, ProgramChoice("less", null))
        runCurrent()
        assertEquals(
            mapOf(7uL to ProgramChoice("codex", Vim), 8uL to ProgramChoice("less", null)),
            choices(),
        )
        // Another command in pane 7 takes its choice away, for good; pane 8 leaving tmux's mode
        // keeps its own.
        report(9u, 7u, "bash")
        report(10u, 8u, "less")
        report(11u, 7u, "codex")
        runCurrent()
        assertEquals(mapOf(8uL to ProgramChoice("less", null)), choices())
        // A command outside the safe set, or too long, is none, as from a snapshot: pane 8's choice
        // goes with its own.
        report(12u, 7u, "")
        report(13u, 8u, "")
        runCurrent()
        assertEquals(
            mapOf(7uL to PaneCommand("", false), 8uL to PaneCommand("", false)),
            commands(),
        )
        assertEquals(emptyMap<ULong, ProgramChoice>(), choices())
        report(14u, 7u, "codex")
        report(15u, 8u, "less")
        // A pane's title reaches its plugins with its program.
        listener.onPaneTitle(sequence + 16u, 7u, "GitHub Copilot")
        // A choice is checked against what the pane runs when it's made, as the dialog shows it.
        runCurrent()
        controller.programs.choose(8u, ProgramChoice("less", null))
        runCurrent()
        assertEquals(mapOf(8uL to ProgramChoice("less", null)), choices())
        assertEquals("GitHub Copilot", controller.programs.panes.value.facts.getValue(7u).title)
        // Automatic clears one.
        controller.programs.choose(8u, null)
        runCurrent()
        assertEquals(emptyMap<ULong, ProgramChoice>(), choices())
        controller.programs.choose(8u, ProgramChoice("less", Pagers))
        controller.programs.choose(7u, ProgramChoice("codex", Neovim))
        runCurrent()
        assertEquals(
            mapOf(8uL to ProgramChoice("less", Pagers), 7uL to ProgramChoice("codex", Neovim)),
            choices(),
        )
        // A dead pane has no command (the core's format gives `0 `): no plugin, and its choice
        // goes; tmux's mode over it
        // is still tmux's.
        report(17u, 7u, "")
        runCurrent()
        assertEquals(PaneCommand("", false), commands()[7uL])
        assertEquals(null, controller.programs.plugin(7u))
        assertEquals(mapOf(8uL to ProgramChoice("less", Pagers)), choices())
        report(18u, 7u, "", inMode = true)
        runCurrent()
        assertEquals(TmuxModes, controller.programs.plugin(7u))
        // A snapshot gives every pane's program afresh: pane 8 has gone with its choice, and pane 7
        // runs bash again.
        val screen = connection.snapshots.single()
        connection.snapshots.clear()
        connection.snapshots.add(screen.copy(windows = screen.windows.take(1)))
        listener.onResyncRequired(null)
        runCurrent()
        assertEquals(mapOf(7uL to PaneCommand("bash", false)), commands())
        assertEquals(emptyMap<ULong, ProgramChoice>(), choices())
        f.finish()
    }

    @Test
    fun unfocusedPaneTitlesAreRememberedAndBecomeTheFallbackOnlyWhenThatPaneIsFocused() = runTest {
        val f = fixture(this)
        val seed = f.seed
        f.seed = { id ->
            seed(id).let { screen ->
                screen.copy(
                    windows =
                        screen.windows.map { window ->
                            if (window.id != 2uL) window
                            else
                                window.copy(
                                    panes =
                                        listOf(
                                            window.panes.single().copy(width = 39u),
                                            window.panes
                                                .single()
                                                .copy(id = 9u, x = 40u, width = 40u),
                                        ),
                                )
                        },
                )
            }
        }
        f.owner.foregroundEntry()
        runCurrent()
        val controller = f.owner.controller("a")!!
        val connection = f.raw.connections.single()
        val snapshots = connection.snapshotCalls
        val sequence = connection.snapshots.single().watermark
        f.raw.listeners.single().onPaneTitle(sequence + 1u, 9u, "second pane")
        runCurrent()
        assertEquals("", controller.windows.value.first().shellTitle)
        controller.focusPane(9u)
        runCurrent()
        assertEquals("second pane", controller.windows.value.first().shellTitle)
        assertEquals(TerminalBinding(2u, 9u), controller.binding.value)
        assertEquals(snapshots, connection.snapshotCalls)
        f.finish()
    }

    @Test
    fun catalogFallbackTitlesUseVisibleTopLeftPanesRatherThanHiddenZoomedPanes() = runTest {
        val f = fixture(this)
        val seed = f.seed
        f.seed = { id ->
            seed(id).let { screen ->
                screen.copy(
                    windows =
                        screen.windows.map { window ->
                            if (window.id != 3uL) window
                            else
                                window.copy(
                                    panes =
                                        listOf(
                                            window.panes
                                                .single()
                                                .copy(id = 8u, title = "hidden", visible = false),
                                            window.panes
                                                .single()
                                                .copy(id = 9u, x = 40u, title = "right"),
                                            window.panes
                                                .single()
                                                .copy(id = 10u, title = "visible top-left"),
                                        ),
                                )
                        },
                )
            }
        }
        f.owner.foregroundEntry()
        runCurrent()
        val controller = f.owner.controller("a")!!
        assertEquals("visible top-left", controller.windows.value.last().shellTitle)
        f.owner.switchWindow("a", 3u)
        runCurrent()
        assertEquals(TerminalBinding(3u, 10u), controller.binding.value)
        assertEquals("visible top-left", controller.windows.value.last().shellTitle)
        f.finish()
    }

    @Test
    fun knownWindowRenamesOnlyChangeMetadataWhileUnknownTargetsAndSequenceGapsRefresh() = runTest {
        val f = fixture(this)
        f.owner.foregroundEntry()
        runCurrent()
        val controller = f.owner.controller("a")!!
        val connection = f.raw.connections.single()
        val frame = controller.frame.value
        val engine = controller.engine as FakeTerminalEngine
        val baselines = engine.replaced.size
        val snapshots = connection.snapshotCalls
        val listener = f.raw.listeners.single()
        val start = connection.snapshots.single().watermark
        fun rename(sequence: ULong, id: ULong?, name: String?) =
            listener.onStructure(
                sequence,
                StructureEvent(StructureKind.WINDOW_RENAMED, null, id, null, name, "renamed"),
            )
        rename(start + 1u, 3u, "build")
        runCurrent()
        assertEquals("build", controller.windows.value.last().name)
        rename(start + 2u, 2u, "")
        runCurrent()
        assertEquals("", controller.windows.value.first().name)
        assertEquals(snapshots, connection.snapshotCalls)
        assertEquals(baselines, engine.replaced.size)
        assertSame(frame, controller.frame.value)
        assertEquals(1, f.raw.openCalls)
        fun newSnapshot(sequence: ULong) {
            val screen = connection.snapshots.single()
            connection.snapshots.clear()
            connection.snapshots.add(screen.copy(watermark = sequence))
        }
        newSnapshot(start + 3u)
        rename(start + 3u, 99u, "unknown")
        runCurrent()
        assertEquals(snapshots + 1, connection.snapshotCalls)
        newSnapshot(start + 4u)
        rename(start + 4u, 2u, null)
        runCurrent()
        assertEquals(snapshots + 2, connection.snapshotCalls)
        newSnapshot(start + 6u)
        rename(start + 6u, 2u, "gap")
        runCurrent()
        assertEquals(snapshots + 3, connection.snapshotCalls)
        assertEquals("shell", controller.windows.value.first().name)
        f.finish()
    }

    private fun fixture(
        scope: TestScope,
        saved: SavedCollection =
            twoTileCollection()
                .copy(
                    tiles =
                        twoTileCollection().tiles.take(1).map {
                            it.copy(
                                bounds = TileRect(10f, 20f, 480f, 320f),
                                textSize = TileTextSize(8f, TerminalGrid(80, 24)),
                            )
                        },
                    focusedTileId = "a",
                ),
    ): CollectionFixture {
        return CollectionFixture(scope, saved).also { f ->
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
                                            id = 3u,
                                            name = "editor",
                                            active = false,
                                            panes =
                                                screen.windows.single().panes.map {
                                                    it.copy(id = 8u)
                                                },
                                        ),
                        )
                }
            }
        }
    }
}
