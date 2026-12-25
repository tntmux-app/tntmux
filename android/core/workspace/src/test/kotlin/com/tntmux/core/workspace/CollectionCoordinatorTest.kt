package com.tntmux.core.workspace

import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.TmuxClientService
import com.tntmux.core.connections.TmuxClientSize
import com.tntmux.core.connections.toCore
import com.tntmux.core.data.HostRepository
import com.tntmux.core.model.CollectionCodec
import com.tntmux.core.model.CollectionDocument
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.MAX_SAVED_NAME
import com.tntmux.core.model.MAX_SESSION_COLORS
import com.tntmux.core.model.MAX_TILE_LABEL
import com.tntmux.core.model.SavedCollection
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.SessionBarColor
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.model.TEXT_STEP
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.model.matchesHost
import com.tntmux.core.model.rememberedName
import com.tntmux.core.model.withTileBounds
import com.tntmux.core.testing.CollectionFixture
import com.tntmux.core.testing.host
import com.tntmux.core.testing.identity
import com.tntmux.core.testing.session
import com.tntmux.core.testing.snapshot
import com.tntmux.core.testing.twoTileCollection
import com.tntmux.core.testing.twoTileKeys
import com.tntmux.ffi.CloseReason
import com.tntmux.ffi.SessionIdentity
import com.tntmux.programs.Codex
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CollectionCoordinatorTest {
    @Test
    fun addingWindowWhileLinkedCandidateIsUnresolvedConvergesBeforeSecondPin() = runTest {
        val initial =
            twoTileCollection().let { saved ->
                saved.copy(
                    tiles =
                        saved.tiles.map {
                            if (it.id == "b") it.copy(windowId = null, paneId = null) else it
                        },
                )
            }
        val f = CollectionFixture(this, initial)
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
                                        active = false,
                                        panes =
                                            screen.windows.single().panes.map { it.copy(id = 8u) },
                                    ),
                    )
            }
        }
        val gate = CompletableDeferred<Unit>()
        f.raw.onOpen = { _, connection ->
            connection.apply { if (snapshots.single().sessionId == 43uL) snapshotGate = gate }
        }
        f.owner.foregroundEntry()
        runCurrent()
        assertTrue(f.owner.controller("a")!!.state.value is TerminalUiState.Live)
        assertTrue(f.owner.controller("b")!!.state.value is TerminalUiState.Attaching)
        val added = f.owner.addWindow("a", 3u)
        runCurrent()
        assertTrue(added.await())
        val newOwner = f.repo.saved.focusedTileId!!
        assertNotEquals("b", newOwner)
        // Same-host recovery deliberately serializes native opens. The new
        // durable owner is queued behind b, not attached through a second lane.
        assertTrue(f.owner.controller(newOwner)!!.state.value is TerminalUiState.Attaching)
        gate.complete(Unit)
        runCurrent()
        assertTrue(f.owner.controller(newOwner)!!.state.value is TerminalUiState.Live)
        assertNull(f.owner.controller("b"))
        assertEquals(listOf("a", newOwner), f.repo.saved.tiles.map { it.id })
        assertEquals(newOwner, f.repo.saved.focusedTileId)
        assertTrue(f.raw.connections[1].windowSizes.isEmpty())
        assertEquals(1, f.raw.connections[1].detaches)
        assertEquals(1, f.raw.connections.last().windowSizes.count { it.first == 3uL && it.third })
        f.finish()
    }

    @Test
    fun paneFocusIsDurableBeforeInputMovesAndDoesNotTouchSiblingSizing() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        val seed = f.seed
        f.seed = { id ->
            seed(id).let { screen ->
                if (id != 42uL) screen
                else
                    screen.copy(
                        windows =
                            screen.windows.map { window ->
                                window.copy(
                                    width = 80u,
                                    height = 24u,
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
        f.repo.writeGate = CompletableDeferred()
        f.repo.gateOnWrite = f.repo.writes + 1
        controller.focusPane(9u)
        runCurrent()
        assertEquals(7uL, controller.binding.value!!.paneId)
        assertEquals(PasteRequestResult.QUEUED, controller.paste("before focus"))
        runCurrent()
        assertEquals(7uL, f.raw.connections.first().pastes.single().paneId)
        f.repo.writeGate!!.complete(Unit)
        runCurrent()
        assertEquals(9uL, controller.binding.value!!.paneId)
        assertEquals(9uL, f.repo.saved.tiles.first().paneId)
        assertEquals(PasteRequestResult.QUEUED, controller.paste("after focus"))
        runCurrent()
        assertEquals(9uL, f.raw.connections.first().pastes.last().paneId)
        assertTrue(f.owner.controller("b")!!.state.value is TerminalUiState.Live)
        assertEquals(listOf(1, 1), f.raw.connections.map { it.windowSizes.size })
        f.finish()
    }

    @Test
    fun addWindowCannotAliasAnOldServerGenerationOrAnotherHostsNumericWindow() = runTest {
        for (difference in 0..2) {
            val old =
                twoTileCollection().let { saved ->
                    saved.copy(
                        tiles =
                            saved.tiles.map { tile ->
                                if (tile.id != "b") tile
                                else
                                    when (difference) {
                                        0 -> tile.copy(hostId = "other-host")
                                        1 ->
                                            tile.copy(
                                                identity =
                                                    tile.identity.copy(
                                                        serverPid = tile.identity.serverPid + 1u,
                                                    ),
                                            )
                                        else ->
                                            tile.copy(
                                                identity =
                                                    tile.identity.copy(
                                                        serverStarted =
                                                            tile.identity.serverStarted + 1u,
                                                    ),
                                            )
                                    }
                            },
                    )
                }
            val f = CollectionFixture(this, old)
            f.seed = { id ->
                snapshot().let { seed ->
                    seed.copy(
                        sessionId = id,
                        identity = identity.toCore(),
                        windows =
                            listOf(
                                seed.windows.single(),
                                seed.windows
                                    .single()
                                    .copy(
                                        id = 3u,
                                        panes =
                                            seed.windows.single().panes.map { it.copy(id = 9u) },
                                    ),
                            ),
                    )
                }
            }
            f.owner.foregroundEntry()
            runCurrent()
            val added = f.owner.addWindow("a", 3u)
            runCurrent()
            assertTrue(added.await())
            assertEquals(3, f.repo.saved.tiles.size)
            assertEquals(
                old.withTileBounds().tiles.last(),
                f.repo.saved.tiles.first { it.id == "b" },
            )
            val focused = f.repo.saved.focusedTileId!!
            assertNotEquals("b", focused)
            assertEquals(42uL, f.repo.saved.tiles.first { it.id == focused }.sessionId)
            assertTrue(f.owner.controller(focused)!!.state.value is TerminalUiState.Live)
            assertEquals(
                1,
                f.raw.connections.last().windowSizes.count { it.first == 3uL && it.third },
            )
            f.finish()
        }
    }

    @Test
    fun linkedWindowSelectionFocusesExistingOwnerAcrossSessionsWithoutAnotherPin() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        f.owner.foregroundEntry()
        runCurrent()
        val first = f.owner.controller("a")
        val linked = session(44u).copy(identity = identity.copy(sessionCreated = 999u))
        val opened = f.owner.open(host(), linked, 2u)
        runCurrent()
        assertTrue(opened.await())
        assertEquals("a", f.repo.saved.focusedTileId)
        assertEquals(2, f.raw.openCalls)
        assertSame(first, f.owner.controller("a"))
        assertEquals(listOf(1, 1), f.raw.connections.map { it.windowSizes.size })
        f.finish()
    }

    @Test
    fun discoveredLinkedWindowIsRemovedBeforeItCanAcquireCompetingSizingLease() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        f.seed = { id ->
            snapshot()
                .copy(
                    sessionId = id,
                    identity = identity.toCore(),
                    windows =
                        snapshot().windows.map {
                            if (id == 43uL)
                                it.copy(
                                    id = 3u,
                                    panes = it.panes.map { pane -> pane.copy(id = 8u) },
                                )
                            else it
                        },
                )
        }
        f.owner.foregroundEntry()
        runCurrent()
        f.owner.open(host(), session(44u))
        runCurrent()
        assertEquals(listOf("b", "a"), f.repo.saved.tiles.map { it.id })
        assertEquals("a", f.repo.saved.focusedTileId)
        assertEquals(3, f.raw.openCalls)
        assertTrue(f.raw.connections.last().windowSizes.isEmpty())
        assertEquals(1, f.raw.connections.last().detaches)
        assertEquals(2, f.workspace.state.value.sessions.size)
        f.finish()
    }

    @Test
    fun restoredLinkedRecordsConvergeToOnePhysicalWindowOwner() = runTest {
        val saved =
            twoTileCollection().let {
                it.copy(tiles = it.tiles.map { tile -> tile.copy(windowId = 2u, paneId = 7u) })
            }
        val f = CollectionFixture(this, saved)
        f.seed = { id -> snapshot().copy(sessionId = id, identity = identity.toCore()) }
        f.owner.foregroundEntry()
        runCurrent()
        assertEquals(1, f.repo.saved.tiles.size)
        assertEquals(1, f.workspace.state.value.sessions.size)
        assertEquals(
            1,
            f.raw.connections.sumOf { it.windowSizes.count { request -> request.third } },
        )
        f.finish()
    }

    @Test
    fun gridIntentIsDurableBeforeRemoteEditsAndRepeatedGridDoesNotWrite() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        f.owner.foregroundEntry()
        runCurrent()
        val tile = f.owner.controller("a")!!
        // A text step's grid, which only its tile's sizing saves.
        val stepped = TerminalGrid(80, 24).stepped(bigger = true)!!
        f.repo.writeFailure = IOException("disk full")
        f.owner.stepText("a", bigger = true)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(TerminalGrid(80, 24), f.repo.saved.tiles.first().grid)
        assertEquals(1, f.raw.connections.first().windowSizes.size)
        assertNotNull(tile.gridUpdate.value.error)
        f.repo.writeFailure = null
        tile.retryGrid()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(stepped, f.repo.saved.tiles.first().grid)
        assertEquals(stepped.toCore(), f.raw.connections.first().windowSizes.last().second)
        val writes = f.repo.writes
        tile.applySavedGridIntent(stepped)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(writes, f.repo.writes)
        assertEquals(TerminalGrid(80, 24), f.repo.saved.tiles.last().grid)
        f.finish()
    }

    @Test
    fun sizingWaitsForBothCollectionMutexAndDurableWriteAcknowledgement() = runTest {
        for (holdRename in listOf(false, true)) {
            val f = CollectionFixture(this, twoTileCollection())
            f.owner.foregroundEntry()
            runCurrent()
            f.repo.writeGate = CompletableDeferred()
            f.repo.gateOnWrite = f.repo.writes + 1
            if (holdRename) {
                f.owner.setLabel("b", "Labeled")
                runCurrent()
            }
            // A text step's grid, which only its tile's sizing saves.
            val stepped = TerminalGrid(80, 24).stepped(bigger = true)!!
            f.owner.stepText("a", bigger = true)
            advanceTimeBy(500)
            runCurrent()
            assertEquals(TerminalGrid(80, 24), f.repo.saved.tiles.first().grid)
            assertEquals(1, f.raw.connections.first().windowSizes.size)
            f.repo.writeGate!!.complete(Unit)
            runCurrent()
            assertEquals(stepped, f.repo.saved.tiles.first().grid)
            assertEquals(stepped.toCore(), f.raw.connections.first().windowSizes.last().second)
            assertEquals(1, f.raw.connections.last().windowSizes.size)
            f.finish()
        }
    }

    @Test
    fun sameWindowNumberOnChangedServerGenerationIsNeverFocusedAsOldOwner() = runTest {
        for (changedPid in listOf(false, true)) {
            val f = CollectionFixture(this, twoTileCollection())
            f.owner.foregroundEntry()
            runCurrent()
            val fresh =
                if (changedPid) identity.copy(serverPid = identity.serverPid + 1u)
                else identity.copy(serverStarted = identity.serverStarted + 1u)
            f.seed = { id -> snapshot().copy(sessionId = id, identity = fresh.toCore()) }
            val opened = f.owner.open(host(), session(44u).copy(identity = fresh), 2u)
            runCurrent()
            assertTrue(opened.await())
            assertEquals(3, f.repo.saved.tiles.size)
            assertNotEquals("a", f.repo.saved.focusedTileId)
            assertEquals(3, f.raw.openCalls)
            assertEquals(1, f.raw.connections.last().windowSizes.count { it.third })
            f.finish()
        }
    }

    @Test
    fun exitInvalidatesSizingWaitingForCollectionMutexWithoutAnotherCommand() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        f.owner.foregroundEntry()
        runCurrent()
        f.repo.writeGate = CompletableDeferred()
        f.repo.gateOnWrite = f.repo.writes + 1
        f.owner.setLabel("b", "Labeled")
        runCurrent()
        f.owner.stepText("a", bigger = true)
        advanceTimeBy(500)
        runCurrent()
        f.owner.exit()
        runCurrent()
        f.repo.writeGate!!.complete(Unit)
        runCurrent()
        assertFalse(f.repo.saved.autoResume)
        assertEquals(TerminalGrid(80, 24), f.repo.saved.tiles.first().grid)
        assertEquals(1, f.raw.connections.first().windowSizes.count { it.third })
        assertTrue(f.workspace.state.value.sessions.isEmpty())
    }

    @Test
    fun serviceRestoresHiddenTargetsWithoutForegroundOrAnotherAndroidStart() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        f.startFailure = IllegalStateException("background start must not be called")
        val epochs = mutableListOf<Long>()
        val lease =
            f.workspace.bindForegroundOwner { epoch ->
                epochs += epoch
                f.workspace.serviceStarted(epoch)
            }
        f.owner.restoreFromService().join()
        runCurrent()
        assertEquals(listOf(1L), epochs)
        assertEquals(0, f.raw.openCalls)
        assertEquals(twoTileKeys(), f.workspace.state.value.sessions)
        val first = f.owner.controller("a")!!
        val second = f.owner.controller("b")!!
        assertFalse(first.wantsOutput)
        assertFalse(second.wantsOutput)
        assertEquals(0, f.repo.writes)
        advanceTimeBy(3_600_000)
        runCurrent()
        assertEquals("Restoration retains intent without background SSH work", 0, f.raw.openCalls)
        assertEquals("Hidden owners do not probe their hosts", 0, f.hostChecks)
        f.owner.restoreFromService().join()
        // Merely revealing already admitted service owners must recover them;
        // notification navigation does not grant another collection admission.
        f.owner.foregroundEntry(deliberate = false)
        runCurrent()
        assertEquals(2, f.raw.openCalls)
        assertSame(first, f.owner.controller("a"))
        assertSame(second, f.owner.controller("b"))
        assertTrue(first.state.value is TerminalUiState.Live)
        assertTrue(second.state.value is TerminalUiState.Live)
        assertEquals(listOf(1L), epochs)
        assertEquals(1, f.repo.loads)
        lease.close()
        f.finish()
    }

    @Test
    fun serviceAndActivitySharePendingLoadAndOnlyOneSetOfOwners() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        val gate = CompletableDeferred<Unit>()
        f.repo.loadGate = gate
        f.owner.foregroundEntry(deliberate = false)
        runCurrent()
        f.owner.backgrounded()
        f.owner.restoreFromService()
        runCurrent()
        f.owner.foregroundEntry()
        runCurrent()
        assertEquals(1, f.repo.loads)
        assertEquals(0, f.raw.openCalls)
        gate.complete(Unit)
        runCurrent()
        assertEquals(2, f.raw.openCalls)
        assertEquals(1, f.repo.loads)
        f.finish()
    }

    @Test
    fun servicePermitSurvivesIdlePoolCleanupUntilDeferredOwnersAreAdmitted() = runTest {
        for (suspendHost in listOf(false, true)) for (hostFailure in
            listOf(null, IOException("host read failed after drain"))) {
            val f = CollectionFixture(this, twoTileCollection())
            f.startFailure = IllegalStateException("background start must not be called")
            val lease =
                f.workspace.bindForegroundOwner { epoch -> f.workspace.serviceStarted(epoch) }
            val read = CompletableDeferred<Unit>()
            f.repo.loadGate = read
            val drain = CompletableDeferred<Unit>()
            f.raw.suspendGate = drain
            val restore = f.owner.restoreFromService()
            runCurrent()
            f.workspace.uiBackgrounded()
            runCurrent()
            read.complete(Unit)
            runCurrent()
            assertEquals(WorkspacePhase.STOPPING, f.workspace.state.value.phase)
            assertFalse(restore.isCompleted)
            assertEquals(0, f.raw.openCalls)
            val hostRead = CompletableDeferred<Unit>()
            if (suspendHost) f.hostGate = hostRead
            f.hostFailure = hostFailure
            drain.complete(Unit)
            runCurrent()
            if (suspendHost) {
                // Force the deferred worker to suspend inside connectAll, not
                // merely while awaiting cleanup. Cover resumed success/failure.
                assertFalse(restore.isCompleted)
                assertEquals(0, f.raw.openCalls)
                hostRead.complete(Unit)
                runCurrent()
            }
            assertTrue(restore.isCompleted)
            assertEquals(1, f.repo.loads)
            if (hostFailure == null) {
                assertEquals(0, f.raw.openCalls)
                assertEquals(0, f.hostChecks)
                assertEquals(WorkspacePhase.RUNNING, f.workspace.state.value.phase)
                assertEquals(twoTileKeys(), f.workspace.state.value.sessions)
                f.owner.foregroundEntry(deliberate = false)
                runCurrent()
                assertEquals(2, f.raw.openCalls)
                assertTrue(f.owner.controller("a")!!.state.value is TerminalUiState.Live)
                assertTrue(f.owner.controller("b")!!.state.value is TerminalUiState.Live)
            } else {
                assertEquals(0, f.raw.openCalls)
                assertNotNull(f.owner.state.value.error)
                assertEquals(WorkspacePhase.IDLE, f.workspace.state.value.phase)
            }
            lease.close()
            f.finish()
        }
    }

    @Test
    fun cancelledServiceCannotAdmitFromNonCancellableLateRead() = runTest {
        for ((gateHost, navigateBeforeRelease) in
            listOf(false to false, false to true, true to false, true to true)) {
            val f = CollectionFixture(this, twoTileCollection())
            val gate = CompletableDeferred<Unit>()
            if (gateHost) f.hostGate = gate else f.repo.loadGate = gate
            val restore = f.owner.restoreFromService()
            runCurrent()
            f.owner.cancelServiceRestoration(restore)
            runCurrent()
            if (navigateBeforeRelease) {
                f.owner.foregroundEntry(deliberate = false)
                runCurrent()
            }
            gate.complete(Unit)
            runCurrent()
            assertEquals(0, f.raw.openCalls)
            assertNotNull(f.owner.state.value.saved)
            if (!navigateBeforeRelease) {
                f.owner.foregroundEntry(deliberate = false)
                runCurrent()
            }
            assertEquals("navigation cannot reuse a revoked service permit", 0, f.raw.openCalls)
            // Explicit Resume from a notification-opened Activity is still allowed.
            f.owner.resume()
            runCurrent()
            assertEquals(2, f.raw.openCalls)
            f.owner.backgrounded()
            f.owner.foregroundEntry()
            runCurrent()
            assertEquals(2, f.raw.openCalls)
            f.finish()
        }
    }

    @Test
    fun replacementServiceOwnsAdmissionAfterOldRestorationIsCancelled() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        val gate = CompletableDeferred<Unit>()
        f.repo.loadGate = gate
        val old = f.owner.restoreFromService()
        runCurrent()
        val replacement = f.owner.restoreFromService()
        runCurrent()
        assertTrue(old.isCancelled)
        f.owner.cancelServiceRestoration(old)
        gate.complete(Unit)
        replacement.join()
        runCurrent()
        assertEquals(0, f.raw.openCalls)
        assertEquals(0, f.hostChecks)
        assertEquals(twoTileKeys(), f.workspace.state.value.sessions)
        assertEquals(1, f.repo.loads)
        f.owner.foregroundEntry(deliberate = false)
        runCurrent()
        assertEquals(2, f.raw.openCalls)
        assertTrue(f.owner.controller("a")!!.state.value is TerminalUiState.Live)
        assertTrue(f.owner.controller("b")!!.state.value is TerminalUiState.Live)
        assertEquals(1, f.repo.loads)
        f.finish()
    }

    @Test
    fun exitDuringServiceLoadPreventsLateAdmissionsAndPersistsDisabledIntent() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        val gate = CompletableDeferred<Unit>()
        f.repo.loadGate = gate
        f.owner.restoreFromService()
        runCurrent()
        f.owner.exit()
        runCurrent()
        f.owner.restoreFromService()
        runCurrent()
        assertEquals(0, f.raw.openCalls)
        gate.complete(Unit)
        runCurrent()
        assertFalse(f.repo.saved.autoResume)
        assertFalse(f.owner.state.value.exiting)
        assertEquals(0, f.raw.openCalls)
        f.owner.restoreFromService().join()
        runCurrent()
        assertEquals(0, f.raw.openCalls)
        f.finish()
    }

    @Test
    fun exitDuringServiceHostLookupCancelsAndNeverAdmitsLateTargets() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        val gate = CompletableDeferred<Unit>()
        f.hostGate = gate
        f.owner.restoreFromService()
        runCurrent()
        f.owner.exit()
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(0, f.raw.openCalls)
        assertFalse(f.repo.saved.autoResume)
        assertFalse(f.owner.state.value.exiting)
        f.finish()
    }

    @Test
    fun disabledEmptyAndUnreadableCollectionsDoNotConnectFromService() = runTest {
        for (initial in listOf(SavedCollection(), twoTileCollection().copy(autoResume = false))) {
            val f = CollectionFixture(this, initial)
            f.owner.restoreFromService().join()
            runCurrent()
            assertEquals(0, f.raw.openCalls)
            assertEquals(initial, f.repo.saved)
            assertEquals(0, f.repo.writes)
            f.finish()
        }
        val f = CollectionFixture(this, twoTileCollection())
        f.repo.loadFailure = IOException("unreadable")
        f.owner.restoreFromService().join()
        runCurrent()
        assertEquals(0, f.raw.openCalls)
        assertNotNull(f.owner.state.value.error)
        assertEquals(twoTileCollection(), f.repo.saved)
        f.repo.loadFailure = null
        f.owner.retryLoad()
        runCurrent()
        assertEquals(0, f.raw.openCalls)
        f.owner.foregroundEntry()
        runCurrent()
        assertEquals(2, f.raw.openCalls)
        f.finish()
    }

    @Test
    fun servicePreservesMissingChangedHostAndWindowAttentionWithoutSubstitution() = runTest {
        for (catalog in
            listOf(HostCatalog(), HostCatalog(hosts = listOf(host().copy(port = 2200))))) {
            val f = CollectionFixture(this, twoTileCollection())
            f.catalog.value = catalog
            f.owner.restoreFromService().join()
            runCurrent()
            assertEquals(0, f.raw.openCalls)
            assertEquals(setOf("a", "b"), f.owner.state.value.attention.keys)
            assertEquals(twoTileCollection(), f.repo.saved)
            f.finish()
        }
        val f = CollectionFixture(this, twoTileCollection())
        f.seed = { id ->
            snapshot()
                .copy(
                    sessionId = id,
                    identity = identity.toCore(),
                    windows = listOf(snapshot().windows.single().copy(id = 99u)),
                )
        }
        f.owner.restoreFromService().join()
        runCurrent()
        assertEquals(0, f.raw.openCalls)
        assertEquals(0, f.hostChecks)
        assertEquals(twoTileCollection(), f.repo.saved)
        f.owner.foregroundEntry(deliberate = false)
        runCurrent()
        assertTrue(f.owner.controller("a")!!.state.value is TerminalUiState.Failed)
        assertTrue(f.owner.controller("b")!!.state.value is TerminalUiState.Failed)
        assertEquals(twoTileCollection(), f.repo.saved)
        f.finish()
    }

    @Test
    fun serviceHostLookupFailureIsVisibleAndExplicitRestartCanRetry() = runTest {
        for (finishIdleCleanup in listOf(false, true)) {
            val f = CollectionFixture(this, twoTileCollection())
            f.owner.foregroundEntry(deliberate = false)
            runCurrent()
            f.owner.backgrounded()
            // Restoration can fail directly or in its deferred worker after an
            // idle-pool drain. Both must leave a visible, explicitly retryable error.
            if (finishIdleCleanup) runCurrent()
            assertEquals(
                if (finishIdleCleanup) WorkspacePhase.IDLE else WorkspacePhase.STOPPING,
                f.workspace.state.value.phase,
            )
            f.hostFailure = IOException("host store unavailable")
            f.owner.restoreFromService().join()
            runCurrent()
            assertEquals(0, f.raw.openCalls)
            assertEquals(
                if (finishIdleCleanup) "Workspace could not be restored. Open the app to retry."
                else "Workspace could not be restored. Resume to retry.",
                f.owner.state.value.error,
            )
            assertEquals(twoTileCollection(), f.repo.saved)
            assertTrue(f.workspace.state.value.sessions.isEmpty())
            f.hostFailure = null
            f.owner.restoreFromService().join()
            runCurrent()
            assertEquals(0, f.raw.openCalls)
            assertEquals(0, f.hostChecks)
            assertEquals(twoTileKeys(), f.workspace.state.value.sessions)
            f.owner.foregroundEntry(deliberate = false)
            runCurrent()
            assertEquals(2, f.raw.openCalls)
            assertTrue(f.owner.controller("a")!!.state.value is TerminalUiState.Live)
            assertTrue(f.owner.controller("b")!!.state.value is TerminalUiState.Live)
            f.finish()
        }
    }

    @Test
    fun productionDefaultIdsAreDistinctAndDurable() = runTest {
        val f = CollectionFixture(this, useDefaultIds = true)
        f.owner.foregroundEntry()
        runCurrent()
        f.owner.open(host(), session(42u), 2u).await()
        assertNull(f.owner.state.value.error)
        val first = f.repo.saved.tiles.last().id
        f.owner.open(host(), session(43u), 3u).await()
        assertNull(f.owner.state.value.error)
        val second = f.repo.saved.tiles.last().id
        assertNotEquals(first, second)
        assertEquals(first, java.util.UUID.fromString(first).toString())
        assertEquals(second, java.util.UUID.fromString(second).toString())
        assertEquals(
            f.repo.saved,
            CollectionDocument.decode(CollectionCodec.encode(f.repo.saved)).layout,
        )
        f.finish()
    }

    @Test
    fun unresolvedReselectionDuringOutageNeverAliasesAStillOwnedSibling() = runTest {
        val f = CollectionFixture(this)
        val window = snapshot().windows.single()
        f.seed = { id ->
            snapshot()
                .copy(
                    sessionId = id,
                    identity = identity.toCore(),
                    windows = listOf(window, window.copy(id = 3u)),
                )
        }
        f.owner.foregroundEntry()
        runCurrent()
        f.owner.open(host(), session())
        runCurrent()
        val first = f.repo.saved.tiles.single().id
        val firstOwner = f.owner.controller(first)!!
        f.owner.addWindow(first, 3u)
        runCurrent()
        val second = f.repo.saved.tiles.last().id
        val previousSecond = f.owner.controller(second)!!
        f.checkGate = CompletableDeferred()
        f.raw.listeners.forEach { it.onClosed(CloseReason.TRANSPORT_LOST) }
        runCurrent()
        assertFalse(firstOwner.state.value is TerminalUiState.Live)
        assertFalse(previousSecond.state.value is TerminalUiState.Live)
        assertTrue(f.owner.windowCatalog(host(), session()).isEmpty())
        f.seed = { id ->
            snapshot()
                .copy(
                    sessionId = id,
                    identity = identity.toCore(),
                    windows =
                        listOf(window.copy(active = false), window.copy(id = 4u, active = true)),
                )
        }
        f.owner.open(host(), session(), replaceTileId = second)
        runCurrent()
        assertSame(firstOwner, f.owner.controller(first))
        assertNotSame(firstOwner, f.owner.controller(second))
        assertTrue(previousSecond.state.value is TerminalUiState.Closed)
        f.checkGate!!.complete(Unit)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf(2uL, 4uL), f.repo.saved.tiles.map { it.windowId })
        assertTrue(f.owner.controller(second)!!.state.value is TerminalUiState.Live)
        assertTrue(firstOwner.state.value is TerminalUiState.Live)
        f.owner.closeTile(second)
        runCurrent()
        assertSame(firstOwner, f.owner.controller(first))
        assertTrue(firstOwner.state.value is TerminalUiState.Live)
        assertEquals(0, f.raw.suspendCalls)
        f.finish()
    }

    @Test
    fun sameNumericWindowOnDifferentHostsHasIndependentOwnershipAndHostEditsRequireReselection() =
        runTest {
            val f = CollectionFixture(this)
            val beta = host().copy(id = "other-host", address = "other-host", displayName = "Other")
            f.catalog.value = HostCatalog(hosts = listOf(host(), beta))
            val window = snapshot().windows.single()
            f.seed = { id ->
                snapshot()
                    .copy(
                        sessionId = id,
                        identity = identity.toCore(),
                        windows = listOf(window, window.copy(id = 3u)),
                    )
            }
            f.owner.foregroundEntry()
            runCurrent()
            f.owner.open(host(), session())
            runCurrent()
            val source = f.repo.saved.tiles.single().id
            f.owner.open(beta, session())
            runCurrent()
            f.owner.addWindow(source, 3u)
            runCurrent()
            assertEquals(3, f.repo.saved.tiles.size)
            assertEquals(3, f.raw.openCalls)
            assertEquals(
                listOf(host().address, beta.address, host().address),
                f.raw.requestedHosts.map { it.address },
            )
            assertEquals(listOf(2uL, 3uL), f.owner.windowCatalog(beta, session()).map { it.id })
            assertTrue(f.owner.windowCatalog(beta, session(99u)).isEmpty())
            assertTrue(
                f.owner
                    .windowCatalog(
                        beta,
                        session().copy(identity = identity.copy(sessionCreated = 999uL)),
                    )
                    .isEmpty(),
            )
            val edited = beta.copy(address = "new-address")
            f.catalog.value = HostCatalog(hosts = listOf(host(), edited))
            runCurrent()
            val rejected = f.owner.open(edited, session())
            runCurrent()
            assertFalse(rejected.await())
            assertEquals(3, f.raw.openCalls)
            val existing = f.repo.saved.tiles.first { it.hostId == beta.id }.id
            f.owner.open(edited, session(), replaceTileId = existing)
            runCurrent()
            assertTrue(f.repo.saved.tiles.first { it.id == existing }.matchesHost(edited))
            assertTrue(f.owner.controller(existing)!!.state.value is TerminalUiState.Live)
            f.owner.closeTile(source)
            runCurrent()
            assertEquals(0, f.raw.suspendCalls)
            f.finish()
        }

    @Test
    fun resumeBeforeLoadAndNullMessageFailuresStayVisibleWithoutInventingAnEmptyStore() = runTest {
        val f = CollectionFixture(this)
        f.owner.resume()
        runCurrent()
        assertNull(f.owner.state.value.saved)
        assertNotNull(f.owner.state.value.error)
        f.owner.foregroundEntry()
        runCurrent()
        f.repo.writeFailure = IOException()
        val open = f.owner.open(host(), session())
        runCurrent()
        assertFalse(open.await())
        assertEquals("Workspace could not be saved. Retry.", f.owner.state.value.error)
        f.repo.writeFailure = null
        f.startFailure = IllegalStateException()
        f.owner.open(host(), session())
        runCurrent()
        assertEquals(
            "Connection could not start. Resume to retry.",
            f.owner.state.value.attention.values.single(),
        )
        f.finish()
    }

    @Test
    fun delayedHostReadCannotStartBehindExitOrBackgroundAndFailureCanBeRetried() = runTest {
        for (exit in listOf(false, true)) {
            val f = CollectionFixture(this, twoTileCollection())
            f.hostGate = CompletableDeferred()
            f.owner.foregroundEntry()
            runCurrent()
            if (exit) f.owner.exit() else f.owner.backgrounded()
            runCurrent()
            f.hostGate!!.complete(Unit)
            runCurrent()
            assertEquals(0, f.raw.openCalls)
            if (!exit) {
                f.owner.foregroundEntry()
                runCurrent()
                assertEquals(2, f.raw.openCalls)
            }
            f.finish()
        }
        val f = CollectionFixture(this, twoTileCollection())
        f.hostFailure = IOException("host read failed")
        f.owner.foregroundEntry()
        runCurrent()
        assertNotNull(f.owner.state.value.error)
        assertEquals(0, f.raw.openCalls)
        f.hostFailure = null
        f.owner.resume()
        runCurrent()
        assertEquals(2, f.raw.openCalls)
        f.finish()
    }

    @Test
    fun pendingConnectionWaitsForOneOwnedDrainAndExitCancelsItsAdmission() = runTest {
        for (exit in listOf(false, true)) {
            val f = CollectionFixture(this)
            f.owner.foregroundEntry()
            runCurrent()
            f.owner.open(host(), session())
            runCurrent()
            f.raw.suspendGate = CompletableDeferred()
            f.owner.closeTile(f.repo.saved.tiles.single().id)
            runCurrent()
            f.owner.open(host(), session(43u))
            f.owner.resume()
            runCurrent()
            assertEquals(1, f.raw.openCalls)
            if (exit) f.owner.exit()
            f.raw.suspendGate!!.complete(Unit)
            runCurrent()
            assertEquals(if (exit) 1 else 2, f.raw.openCalls)
            assertEquals(!exit, f.repo.saved.autoResume)
            f.finish()
        }
    }

    @Test
    fun windowCatalogCannotBePromotedWithoutALiveOwnerAndDiskFailurePreservesUnresolvedBinding() =
        runTest {
            val f = CollectionFixture(this, twoTileCollection().copy(autoResume = false))
            // A loaded, disconnected desktop: only a navigation-only entry keeps an exited
            // workspace offline.
            f.owner.foregroundEntry(deliberate = false)
            runCurrent()
            assertTrue(f.owner.windowCatalog(host(), session()).isEmpty())
            val rejected = f.owner.addWindow("a", 3u)
            runCurrent()
            assertFalse(rejected.await())
            f.owner.closeTile("a")
            f.owner.closeTile("b")
            runCurrent()
            f.owner.open(host(), session())
            runCurrent()
            val id = f.repo.saved.tiles.single().id
            f.owner.closeTile(id)
            runCurrent()
            f.repo.gateOnWrite = f.repo.writes + 2
            f.repo.writeGate = CompletableDeferred()
            f.owner.open(host(), session())
            runCurrent()
            val pending = f.repo.saved.tiles.single().id
            assertNull(f.repo.saved.tiles.single().windowId)
            assertTrue(f.owner.windowCatalog(host(), session()).isEmpty())
            f.repo.writeFailure = IOException("binding write failed")
            f.repo.writeGate!!.complete(Unit)
            runCurrent()
            assertTrue(f.owner.controller(pending)!!.state.value is TerminalUiState.Failed)
            assertNull(f.repo.saved.tiles.single().windowId)
            f.repo.writeFailure = null
            advanceTimeBy(1_000)
            f.owner.controller(pending)!!.retry()
            runCurrent()
            assertEquals(2uL, f.repo.saved.tiles.single().windowId)
            f.finish()
        }

    @Test
    fun loadingInBackgroundDefersServiceStartUntilNextForegroundWithoutRepeatingIt() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        f.repo.loadGate = CompletableDeferred()
        f.owner.foregroundEntry()
        runCurrent()
        f.owner.backgrounded()
        f.workspace.uiBackgrounded()
        runCurrent()
        f.repo.loadGate!!.complete(Unit)
        runCurrent()
        assertEquals(0, f.raw.openCalls)
        f.workspace.uiForegrounded()
        f.owner.foregroundEntry()
        runCurrent()
        assertEquals(2, f.raw.openCalls)
        f.owner.foregroundEntry()
        runCurrent()
        assertEquals(2, f.raw.openCalls)
        f.finish()
    }

    @Test
    fun foregroundCommandsAcknowledgeTheirOwnCommitAndExitInvalidatesDelayedAck() = runTest {
        val f = CollectionFixture(this, twoTileCollection().copy(autoResume = false))
        // A loaded, disconnected desktop: only a navigation-only entry keeps an exited workspace
        // offline.
        f.owner.foregroundEntry(deliberate = false)
        runCurrent()
        f.repo.writeGate = CompletableDeferred()
        val focus = f.owner.focus("a")
        runCurrent()
        f.owner.exit()
        runCurrent()
        f.repo.writeGate!!.complete(Unit)
        runCurrent()
        assertFalse(focus.await())
        assertFalse(f.repo.saved.autoResume)
        val bad = f.owner.focus("missing")
        runCurrent()
        assertFalse(bad.await())
        val good = f.owner.focus("b")
        runCurrent()
        assertTrue(good.await())
        assertNotNull(f.owner.state.value.saved)
    }

    @Test
    fun hiddenHostRemovalRetainsSavedTileAndResumeRecreatesOnlyMissingRuntime() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        f.owner.foregroundEntry()
        runCurrent()
        f.catalog.value = HostCatalog()
        runCurrent()
        assertNull(f.owner.controller("a"))
        assertEquals(2, f.repo.saved.tiles.size)
        f.owner.resume()
        runCurrent()
        assertEquals(2, f.owner.state.value.attention.size)
        f.catalog.value = HostCatalog(hosts = listOf(host()))
        runCurrent()
        f.owner.resume()
        runCurrent()
        assertEquals(4, f.raw.openCalls)
        assertTrue(f.owner.state.value.attention.isEmpty())
        f.finish()
    }

    @Test
    fun explicitWindowSelectionCanRepairSiblingTileWithoutReplacingAnotherWindowOwner() = runTest {
        val f = CollectionFixture(this)
        val window = snapshot().windows.single()
        f.seed = { id ->
            snapshot()
                .copy(
                    sessionId = id,
                    identity = identity.toCore(),
                    windows = listOf(window, window.copy(id = 3u), window.copy(id = 4u)),
                )
        }
        f.owner.foregroundEntry()
        runCurrent()
        f.owner.open(host(), session())
        runCurrent()
        val first = f.repo.saved.tiles.single().id
        f.owner.addWindow(first, 3u)
        runCurrent()
        val second = f.repo.saved.tiles.last().id
        assertEquals(listOf(2uL, 3uL, 4uL), f.owner.windowCatalog(host(), session()).map { it.id })
        assertTrue(f.owner.windowCatalog(host(), session(999u)).isEmpty())
        assertTrue(f.owner.windowCatalog(host().copy(address = "other"), session()).isEmpty())
        assertTrue(
            f.owner
                .windowCatalog(host(), session().copy(identity = identity.copy(serverPid = 999u)))
                .isEmpty(),
        )
        f.owner.open(host(), session(), 4u, second)
        runCurrent()
        assertEquals(listOf(2uL, 4uL), f.repo.saved.tiles.map { it.windowId })
        assertEquals(0, f.raw.connections.first().detaches)
        val cannotDuplicate = f.owner.open(host(), session(), 2u, second)
        runCurrent()
        assertFalse(cannotDuplicate.await())
        assertEquals(4uL, f.repo.saved.tiles.last().windowId)
        f.finish()
        assertTrue(f.owner.windowCatalog(host(), session()).isEmpty())
        // With no live catalog after Exit, explicit selection resolves its
        // replacement from the checked seed, not the first sibling tile.
        f.seed = { id ->
            snapshot()
                .copy(
                    sessionId = id,
                    identity = identity.toCore(),
                    windows =
                        listOf(window.copy(active = false), window.copy(id = 5u, active = true)),
                )
        }
        f.owner.open(host(), session(), replaceTileId = second)
        runCurrent()
        assertEquals(listOf(2uL, 5uL), f.repo.saved.tiles.map { it.windowId })
        assertEquals(second, f.repo.saved.focusedTileId)
        f.finish()
        val empty = CollectionFixture(this)
        assertTrue(empty.owner.windowCatalog(host(), session()).isEmpty())
    }

    @Test
    fun interruptedSaveAndUnavailableServiceKeepTheSavedTargetAndPermitExplicitRetry() = runTest {
        val f = CollectionFixture(this)
        f.owner.foregroundEntry()
        runCurrent()
        val unchecked = f.owner.open(host(), session().copy(identity = null))
        runCurrent()
        assertFalse(unchecked.await())
        f.startFailure = IllegalStateException("Android denied foreground start")
        f.owner.open(host(), session())
        runCurrent()
        assertEquals(1, f.repo.saved.tiles.size)
        assertEquals(1, f.owner.state.value.attention.size)
        assertEquals(0, f.raw.openCalls)
        f.startFailure = null
        f.owner.resume()
        runCurrent()
        assertEquals(1, f.raw.openCalls)
        // Another server's session 42 is another target: chosen, it opens a tile of its own, and
        // the saved one keeps
        // its target.
        val saved = f.repo.saved.tiles.single()
        val restarted = identity.copy(serverPid = 999u)
        assertTrue(
            f.owner.state.value.error,
            f.owner
                .open(host(), session().copy(identity = restarted))
                .also { runCurrent() }
                .await(),
        )
        assertEquals(listOf(identity, restarted), f.repo.saved.tiles.map { it.identity })
        assertEquals(saved, f.repo.saved.tiles.first())
        // The saved tile's own session, its host's connection settings changed since: refused,
        // never re-pointed silently.
        assertFalse(
            f.owner
                .open(host().copy(address = "moved.example"), session())
                .also { runCurrent() }
                .await(),
        )
        assertEquals(
            "The saved target changed. Use Choose session to explicitly replace its binding.",
            f.owner.state.value.error,
        )
        assertEquals(saved, f.repo.saved.tiles.first())
        f.finish()
    }

    @Test
    fun stalledDurableExitHasBoundedFailureAndRetryJoinsOriginalWriteWithoutOverlap() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        f.owner.foregroundEntry()
        runCurrent()
        f.repo.writeGate = CompletableDeferred()
        val exit = f.owner.exit()
        runCurrent()
        advanceTimeBy(6_000)
        runCurrent()
        assertTrue(exit.isCompleted)
        assertEquals(WorkspacePhase.FAILED, f.workspace.state.value.phase)
        assertTrue(f.owner.state.value.exiting)
        assertNotNull(f.owner.state.value.error)
        assertEquals(1, f.repo.writes)
        f.owner.exit()
        runCurrent()
        assertEquals(1, f.repo.writes)
        f.repo.writeGate!!.complete(Unit)
        runCurrent()
        assertFalse(f.owner.state.value.exiting)
        assertFalse(f.repo.saved.autoResume)
        assertEquals(1, f.repo.writes)
        assertEquals(WorkspacePhase.IDLE, f.workspace.state.value.phase)
    }

    @Test
    fun restoreAllHiddenTilesAndStableFocusOnlyOnceOnForegroundEntry() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        f.owner.foregroundEntry()
        f.owner.foregroundEntry()
        runCurrent()
        assertEquals(2, f.raw.openCalls)
        assertEquals("b", f.owner.state.value.saved!!.focusedTileId)
        assertTrue(f.owner.controller("a")!!.state.value is TerminalUiState.Live)
        assertTrue(f.owner.controller("b")!!.state.value is TerminalUiState.Live)
        assertEquals(0, f.repo.writes)
        val initial = f.raw.connections.map { it.snapshotCalls }
        f.owner.focus("a")
        runCurrent()
        f.owner.focus("b")
        f.workspace.uiBackgrounded()
        runCurrent()
        assertEquals(2, f.raw.openCalls)
        assertEquals(initial, f.raw.connections.map { it.snapshotCalls })
        assertEquals(listOf(0, 0), f.raw.connections.map { it.detaches })
        f.finish()
    }

    // "Reopen" is a service restart, which stays disconnected; the explicit entry is now a
    // deliberate app open, which reconnects hidden pages too.
    @Test
    fun exitThenReopenStaysDisconnectedUntilExplicitResumeAndConnectsHiddenPages() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        f.owner.foregroundEntry()
        runCurrent()
        assertEquals(0L, f.owner.exits.value)
        f.owner.exit()
        runCurrent()
        assertFalse(f.repo.saved.autoResume)
        assertFalse(f.owner.state.value.exiting)
        assertEquals(WorkspacePhase.IDLE, f.workspace.state.value.phase)
        assertEquals(listOf(1, 1), f.raw.connections.map { it.detaches })
        assertEquals("a completed Exit closes the app", 1L, f.owner.exits.value)
        // Same process: the closed app's next deliberate entry reconnects.
        f.owner.backgrounded()
        f.owner.foregroundEntry()
        runCurrent()
        assertTrue(f.repo.saved.autoResume)
        assertEquals(4, f.raw.openCalls)
        f.owner.exit()
        runCurrent()
        assertEquals(2L, f.owner.exits.value)
        // A failed re-enabling write is its own visible failure, and the next entry retries it.
        f.repo.writeFailure = IOException("disk full")
        f.owner.backgrounded()
        f.owner.foregroundEntry()
        runCurrent()
        assertEquals(
            "The workspace could not resume. Reopen the app or Resume.",
            f.owner.state.value.error,
        )
        assertEquals(4, f.raw.openCalls)
        f.repo.writeFailure = null
        f.owner.backgrounded()
        f.owner.foregroundEntry()
        runCurrent()
        assertTrue(f.repo.saved.autoResume)
        assertEquals(6, f.raw.openCalls)
        f.owner.exit()
        runCurrent()
        // Cold start: a service restart keeps honouring Exit; only a deliberate entry reconnects.
        val next = CollectionFixture(this, f.repo.saved)
        val writes = next.repo.writes
        next.owner.restoreFromService().join()
        runCurrent()
        next.owner.foregroundEntry(deliberate = false)
        runCurrent()
        assertEquals(0, next.raw.openCalls)
        assertNull(next.owner.controller("a"))
        assertEquals(writes, next.repo.writes)
        next.owner.foregroundEntry()
        runCurrent()
        assertTrue(next.repo.saved.autoResume)
        assertEquals("one re-enabling write", writes + 1, next.repo.writes)
        assertEquals("hidden pages reconnect too", 2, next.raw.openCalls)
        assertTrue(next.owner.controller("a")!!.state.value is TerminalUiState.Live)
        next.finish()
    }

    @Test
    fun notificationNavigationLoadsButDoesNotBootstrapAndLaterDeliberateEntryResumesOnce() =
        runTest {
            val f = CollectionFixture(this, twoTileCollection())
            f.repo.loadGate = CompletableDeferred()
            f.owner.foregroundEntry(deliberate = false)
            runCurrent()
            f.owner.foregroundEntry()
            f.repo.loadGate!!.complete(Unit)
            runCurrent()
            assertEquals(2, f.raw.openCalls)
            f.owner.foregroundEntry()
            runCurrent()
            assertEquals(2, f.raw.openCalls)
            f.finish()
            for (suspendHost in listOf(false, true)) {
                val other = CollectionFixture(this, twoTileCollection())
                other.owner.foregroundEntry(false)
                runCurrent()
                assertEquals(0, other.raw.openCalls)
                val hostGate = if (suspendHost) CompletableDeferred<Unit>() else null
                other.hostGate = hostGate
                other.owner.foregroundEntry()
                runCurrent()
                if (hostGate != null) {
                    assertEquals(
                        "loaded notification navigation cannot attach before host lookup returns",
                        0,
                        other.raw.openCalls,
                    )
                    assertTrue(other.workspace.state.value.sessions.isEmpty())
                    hostGate.complete(Unit)
                    runCurrent()
                }
                assertEquals(2, other.raw.openCalls)
                assertTrue(other.owner.controller("a")!!.state.value is TerminalUiState.Live)
                assertTrue(other.owner.controller("b")!!.state.value is TerminalUiState.Live)
                other.owner.foregroundEntry()
                runCurrent()
                assertEquals(
                    "repeated entry must retain both existing owners",
                    2,
                    other.raw.openCalls,
                )
                assertEquals(1, other.repo.loads)
                other.finish()
            }
        }

    @Test
    fun initialSelectionCommitsResolvedWindowBeforeLiveAndDuplicateOnlyFocuses() = runTest {
        val f = CollectionFixture(this)
        f.owner.foregroundEntry()
        runCurrent()
        f.owner.open(host(), session())
        runCurrent()
        val tile = f.repo.saved.tiles.single()
        assertEquals(2uL, tile.windowId)
        assertEquals(7uL, tile.paneId)
        assertTrue(f.owner.controller(tile.id)!!.state.value is TerminalUiState.Live)
        assertEquals(3, f.repo.writes) // selection, checked binding, initial grid intent
        f.owner.open(host(), session())
        runCurrent()
        assertEquals(1, f.repo.saved.tiles.size)
        assertEquals(1, f.raw.openCalls)
        f.owner.closeTile(tile.id)
        runCurrent()
        assertTrue(f.repo.saved.tiles.isEmpty())
        assertNull(f.owner.controller(tile.id))
        assertEquals(1, f.raw.connections.single().detaches)
        assertEquals(WorkspacePhase.IDLE, f.workspace.state.value.phase)
        f.owner.closeTile(tile.id)
        runCurrent()
    }

    @Test
    fun aTileKeepsItsHostsConnectionNeverItsNameFavoriteOrTitleBarColor() = runTest {
        val f = CollectionFixture(this)
        f.owner.foregroundEntry()
        runCurrent()
        f.owner.open(
            host().copy(displayName = "Named", favorite = true, barColor = "#1E9E8A"),
            session(),
        )
        runCurrent()
        // The catalog supplies those; a tile's copy only connects.
        assertTrue(f.repo.saved.tiles.single().matchesHost(host()))
        f.owner.closeTile(f.repo.saved.tiles.single().id)
        runCurrent()
    }

    @Test
    fun pendingBindingWriteCannotPublishLiveOrUndoExitAndExitWaitsForBothDrains() = runTest {
        val f = CollectionFixture(this)
        f.owner.foregroundEntry()
        runCurrent()
        f.repo.gateOnWrite = 2
        f.repo.writeGate = CompletableDeferred()
        f.owner.open(host(), session())
        runCurrent()
        val id = f.repo.saved.tiles.single().id
        val controller = f.owner.controller(id)!!
        assertTrue(controller.state.value is TerminalUiState.Attaching)
        val exit = f.owner.exit()
        assertSame(exit, f.owner.exit())
        f.owner.open(host(), session()) // rejected even if queued behind disk
        runCurrent()
        assertFalse(exit.isCompleted)
        assertEquals(WorkspacePhase.STOPPING, f.workspace.state.value.phase)
        f.repo.writeGate!!.complete(Unit)
        runCurrent()
        assertFalse(f.repo.saved.autoResume)
        assertTrue(controller.state.value is TerminalUiState.Closed)
        assertEquals(1, f.raw.openCalls)
        assertTrue(exit.isCompleted)
        assertEquals(WorkspacePhase.IDLE, f.workspace.state.value.phase)
        assertFalse(f.owner.state.value.exiting)
    }

    @Test
    fun exitDuringLoadRetainsCollectionButCancelsPendingAutoResume() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        f.repo.loadGate = CompletableDeferred()
        f.owner.foregroundEntry()
        runCurrent()
        f.owner.retryLoad()
        f.owner.exit()
        runCurrent()
        f.repo.loadGate!!.complete(Unit)
        runCurrent()
        assertEquals(0, f.raw.openCalls)
        assertEquals(2, f.repo.saved.tiles.size)
        assertFalse(f.repo.saved.autoResume)
        assertFalse(f.owner.state.value.loading)
        // Only a later deliberate entry (the reopened app) reconnects.
        f.owner.foregroundEntry()
        runCurrent()
        assertEquals(2, f.raw.openCalls)
        assertTrue(f.repo.saved.autoResume)
        f.finish()
    }

    @Test
    fun coldExitWritesTheLayoutBeforePublishingItWithTheSavedPreferences() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        val settings = f.preferences.saved.copy(recognizePrograms = false)
        f.preferences.saved = settings
        val readingPreferences = CompletableDeferred<Unit>()
        f.preferences.loadGate = readingPreferences

        f.owner.exit()
        runCurrent()
        assertFalse(f.repo.saved.autoResume)
        assertNull(f.owner.state.value.saved)

        readingPreferences.complete(Unit)
        runCurrent()
        assertEquals(f.repo.saved, f.owner.state.value.saved)
        assertEquals(settings, f.owner.settings.state.value.preferences)
        assertEquals(1L, f.owner.exits.value)
        f.finish()
    }

    @Test
    fun coldExitDisablesAutoResumeEvenWhenPreferencesAreUnreadable() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        val settings = f.preferences.saved.copy(recognizePrograms = false)
        f.preferences.saved = settings
        f.preferences.loadFailure = IOException("preferences unavailable")

        f.owner.exit()
        runCurrent()
        assertFalse(f.repo.saved.autoResume)
        assertNull(f.owner.state.value.saved)
        assertEquals(1L, f.owner.exits.value)
        assertEquals(0, f.raw.openCalls)

        f.preferences.loadFailure = null
        f.owner.foregroundEntry()
        runCurrent()
        assertEquals(settings, f.owner.settings.state.value.preferences)
        assertEquals(2, f.raw.openCalls)
        f.finish()
    }

    @Test
    fun aTileOpenedWithRecognizeProgramsOffHasNoPluginUntilTheSwitchIsOn() = runTest {
        // Its controller reads the switch from the start (docs/program-plugins.md, "Detection,
        // overrides, and the title bar").
        val f =
            CollectionFixture(this, twoTileCollection().let { it.copy(tiles = it.tiles.take(1)) })
        f.preferences.saved = f.preferences.saved.copy(recognizePrograms = false)
        f.owner.foregroundEntry()
        runCurrent()
        val controller = checkNotNull(f.owner.controller("a"))
        val pane = (controller.state.value as TerminalUiState.Live).paneId
        val sequence = f.raw.connections.single().snapshots.last().watermark + 1u
        f.raw.listeners.single().onPaneCommand(sequence, pane, PaneCommand("codex", false))
        runCurrent()
        // tmux's report arrived: only the switch keeps the plugin away.
        assertEquals("codex", controller.programs.panes.value.facts.getValue(pane).command)
        assertNull(controller.programs.plugin(pane))
        assertTrue(f.owner.settings.update { it.copy(recognizePrograms = true) }.await())
        assertSame(Codex, controller.programs.plugin(pane))
        f.finish()
    }

    @Test
    fun failedLoadOrWriteNeverOverwritesOrStartsConnectionsAndCanBeRetried() = runTest {
        val f = CollectionFixture(this)
        f.repo.loadFailure = IOException("read failed")
        f.owner.foregroundEntry()
        runCurrent()
        assertNotNull(f.owner.state.value.error)
        assertNull(f.owner.state.value.saved)
        f.owner.open(host(), session())
        runCurrent()
        assertEquals(0, f.repo.writes)
        f.repo.loadFailure = null
        f.owner.retryLoad()
        runCurrent()
        f.owner.retryLoad()
        runCurrent()
        f.repo.writeFailure = IOException("disk full")
        f.owner.open(host(), session())
        runCurrent()
        assertTrue(f.repo.saved.tiles.isEmpty())
        assertEquals(0, f.raw.openCalls)
        assertNotNull(f.owner.state.value.error)
        f.repo.writeFailure = null
        f.owner.open(host(), session())
        runCurrent()
        assertEquals(1, f.raw.openCalls)
        f.finish()
    }

    @Test
    fun failedExitKeepsAdmissionClosedAndRetryCommitsDisableWithoutLosingTiles() = runTest {
        for (native in listOf(false, true)) {
            val f = CollectionFixture(this, twoTileCollection())
            f.owner.foregroundEntry()
            runCurrent()
            if (native) f.raw.suspendFailure = IOException("native cleanup")
            else f.repo.writeFailure = IOException("disk full")
            f.owner.exit()
            runCurrent()
            assertEquals("a failed Exit keeps the app open", 0L, f.owner.exits.value)
            assertTrue(f.owner.state.value.exiting)
            assertNotNull(f.owner.state.value.error)
            assertEquals(WorkspacePhase.FAILED, f.workspace.state.value.phase)
            f.owner.resume()
            runCurrent()
            assertEquals(2, f.raw.openCalls)
            f.repo.writeFailure = null
            f.raw.suspendFailure = null
            f.owner.exit()
            runCurrent()
            assertFalse(f.owner.state.value.exiting)
            assertFalse(f.repo.saved.autoResume)
            assertEquals(2, f.repo.saved.tiles.size)
            assertEquals(WorkspacePhase.IDLE, f.workspace.state.value.phase)
            assertEquals(1L, f.owner.exits.value)
        }
    }

    @Test
    fun missingOrChangedHostsRemainSavedWithoutAttachingButMetadataEditsRestore() = runTest {
        for (choice in 0..2) {
            val f = CollectionFixture(this, twoTileCollection())
            f.catalog.value =
                when (choice) {
                    0 -> HostCatalog()
                    1 -> HostCatalog(hosts = listOf(host().copy(address = "replacement")))
                    else ->
                        HostCatalog(
                            hosts = listOf(host().copy(displayName = "Renamed", favorite = true)),
                        )
                }
            f.owner.foregroundEntry()
            runCurrent()
            assertEquals(2, f.repo.saved.tiles.size)
            assertEquals(if (choice == 2) 2 else 0, f.raw.openCalls)
            assertEquals(if (choice == 2) 0 else 2, f.owner.state.value.attention.size)
            f.finish()
        }
    }

    @Test
    fun savedWindowDoesNotFollowServerActiveWindowAndPaneFallbackIsPersisted() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        val oldWindow = snapshot().windows.single()
        f.seed = { id ->
            snapshot()
                .copy(
                    sessionId = id,
                    identity = identity.toCore(),
                    windows =
                        listOf(
                            oldWindow.copy(id = 99u, active = true),
                            oldWindow.copy(
                                id = if (id == 43uL) 3u else 2u,
                                active = false,
                                panes =
                                    listOf(
                                        oldWindow.panes
                                            .single()
                                            .copy(id = if (id == 43uL) 9u else 8u),
                                    ),
                            ),
                        ),
                )
        }
        f.owner.foregroundEntry()
        runCurrent()
        assertEquals(listOf(2uL, 3uL), f.repo.saved.tiles.map { it.windowId })
        assertEquals(listOf(8uL, 9uL), f.repo.saved.tiles.map { it.paneId })
        assertEquals(8uL, (f.owner.controller("a")!!.state.value as TerminalUiState.Live).paneId)
        f.finish()
    }

    @Test
    fun missingWindowOrReplacedSessionRequiresAttentionWithoutDeletionOrRetryLoop() = runTest {
        for (missingWindow in listOf(false, true)) {
            val f = CollectionFixture(this, twoTileCollection())
            f.seed = { id ->
                snapshot()
                    .copy(
                        sessionId = id,
                        identity =
                            if (missingWindow) identity.toCore()
                            else SessionIdentity(999u, 100u, 101u),
                        windows = if (missingWindow) emptyList() else snapshot().windows,
                    )
            }
            f.owner.foregroundEntry()
            runCurrent()
            assertFalse(f.owner.controller("a")!!.state.value is TerminalUiState.Live)
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(2, f.raw.openCalls)
            assertEquals(2, f.repo.saved.tiles.size)
            assertEquals(0, f.repo.writes)
            f.finish()
        }
    }

    @Test
    fun windowPromotionUsesAcceptedCatalogAndDuplicateFocusesWithoutAttach() = runTest {
        val f = CollectionFixture(this)
        val window = snapshot().windows.single()
        f.seed = { id ->
            snapshot()
                .copy(
                    sessionId = id,
                    identity = identity.toCore(),
                    windows = listOf(window, window.copy(id = 3u, active = false)),
                )
        }
        f.owner.foregroundEntry()
        runCurrent()
        f.owner.open(host(), session())
        runCurrent()
        val source = f.repo.saved.tiles.single().id
        f.owner.addWindow(source, 999u)
        runCurrent()
        assertNotNull(f.owner.state.value.error)
        f.owner.addWindow(source, 3u)
        runCurrent()
        val target = f.repo.saved.focusedTileId!!
        assertNotEquals(source, target)
        assertEquals(2, f.raw.openCalls)
        assertEquals(3uL, f.repo.saved.tiles.last().windowId)
        f.owner.addWindow(source, 3u)
        runCurrent()
        assertEquals(target, f.repo.saved.focusedTileId)
        assertEquals(2, f.raw.openCalls)
        f.owner.closeTile(source)
        runCurrent()
        assertNull(f.owner.controller(source))
        assertTrue(f.owner.controller(target)!!.state.value is TerminalUiState.Live)
        assertEquals(0, f.raw.suspendCalls)
        f.finish()
    }

    @Test
    fun explicitlyChosenNamesLabelOnlyTheirWindowAndRevealIsTransient() = runTest {
        val f = CollectionFixture(this)
        val window = snapshot().windows.single()
        f.seed = { id ->
            snapshot()
                .copy(
                    sessionId = id,
                    identity = identity.toCore(),
                    windows = listOf(window, window.copy(id = 3u, name = "logs", active = false)),
                )
        }
        f.owner.foregroundEntry()
        runCurrent()
        assertEquals(listOf(host()), f.owner.hostCatalog.first().hosts)
        assertNull(f.owner.catalogOwner(host(), session()))
        f.owner.open(host(), session(), 2u, windowName = "shell")
        runCurrent()
        val first = f.repo.saved.tiles.single()
        assertEquals("session" to "shell", first.sessionName to first.windowName)
        assertEquals(
            first.id to f.owner.controller(first.id),
            f.owner.catalogOwner(host(), session()),
        )
        assertNull(
            f.owner.catalogOwner(
                host(),
                session().copy(identity = identity.copy(serverPid = 999u)),
            ),
        )
        f.owner.addWindow(first.id, 3u)
        runCurrent()
        val second = f.repo.saved.tiles.last()
        assertEquals("session" to "logs", second.sessionName to second.windowName)
        f.owner.closeTile(second.id)
        runCurrent()
        // A remembered name describes only the window it was chosen with.
        f.owner.switchWindow(first.id, 3u)
        runCurrent()
        assertEquals(3uL to null, f.repo.saved.tiles.single().let { it.windowId to it.windowName })
        assertEquals("session", f.repo.saved.tiles.single().sessionName)
        f.owner.open(host(), session(43u), windowName = "ignored without a window")
        runCurrent()
        assertEquals(
            "session" to null,
            f.repo.saved.tiles.last().let { it.sessionName to it.windowName },
        )
        val third = f.repo.saved.tiles.last().id
        f.owner.requestReveal(third)
        f.owner.revealHandled("other")
        assertEquals(third, f.owner.reveal.value)
        f.owner.revealHandled(third)
        assertNull(f.owner.reveal.value)
        f.owner.requestReveal(third)
        f.finish()
        assertNull("Exit drops an unpresented reveal", f.owner.reveal.value)
    }

    @Test
    fun unsafeOrLabelOnlyNamesAreForgottenAndAClosedSourceIsReported() = runTest {
        val f = CollectionFixture(this)
        val window = snapshot().windows.single()
        // A zero-width joiner (format character) and an over-long name would fail a save.
        f.seed = { id ->
            snapshot()
                .copy(
                    sessionId = id,
                    identity = identity.toCore(),
                    windows =
                        listOf(
                            window,
                            window.copy(
                                id = 3u,
                                name = "\uD83E\uDDD1\u200D\uD83D\uDCBB build",
                                active = false,
                            ),
                            window.copy(
                                id = 4u,
                                name = "x".repeat(MAX_SAVED_NAME + 40),
                                active = false,
                            ),
                        ),
                )
        }
        f.owner.foregroundEntry()
        runCurrent()
        f.owner.open(host(), session().copy(name = ""), 2u, windowName = "  ")
        runCurrent()
        val first = f.repo.saved.tiles.single()
        assertEquals(null to null, first.sessionName to first.windowName)
        for (id in listOf(3uL, 4uL)) {
            f.owner.addWindow(first.id, id)
            runCurrent()
        }
        assertEquals(listOf(null, null, null), f.repo.saved.tiles.map { it.windowName })
        assertEquals(listOf(2uL, 3uL, 4uL), f.repo.saved.tiles.map { it.windowId })
        assertFalse(f.owner.addWindow("gone", 3u).also { runCurrent() }.await())
        assertEquals("That tile was closed.", f.owner.state.value.error)
        assertEquals(null, rememberedName(null))
        assertEquals("logs", rememberedName("  logs "))
        f.finish()
    }

    @Test
    fun tileLabelsAreAcknowledgedKeptOnReselectionAndNeverCopiedToNewWindows() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        f.owner.foregroundEntry()
        runCurrent()
        val writes = f.repo.writes
        assertTrue(f.owner.setLabel("a", " api ").also { runCurrent() }.await())
        assertEquals("api", f.repo.saved.tiles.first { it.id == "a" }.label)
        assertEquals(writes + 1, f.repo.writes)
        assertFalse(
            f.owner.setLabel("a", "x".repeat(MAX_TILE_LABEL + 1)).also { runCurrent() }.await(),
        )
        assertEquals("Use at most $MAX_TILE_LABEL characters.", f.owner.state.value.error)
        assertFalse(f.owner.setLabel("gone", "x").also { runCurrent() }.await())
        f.repo.writeFailure = IOException("disk full")
        assertFalse(f.owner.setLabel("a", "web").also { runCurrent() }.await())
        f.repo.writeFailure = null
        assertEquals("api", f.repo.saved.tiles.first { it.id == "a" }.label)
        // Explicitly reselecting a tile's session keeps its label; a new window is a new tile.
        f.owner.open(host(), session(), 2u, replaceTileId = "a")
        runCurrent()
        assertEquals("api", f.repo.saved.tiles.first { it.id == "a" }.label)
        assertTrue(f.owner.setLabel("a", "").also { runCurrent() }.await())
        assertNull("Blank clears it", f.repo.saved.tiles.first { it.id == "a" }.label)
        f.finish()
    }

    @Test
    fun titleBarColorsAreAcknowledgedAtEachLevelKeptOnReselectionAndNeverCopiedToNewWindows() =
        runTest {
            val f = CollectionFixture(this, twoTileCollection())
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
                                            id = 5u,
                                            active = false,
                                            panes =
                                                screen.windows.single().panes.map {
                                                    it.copy(id = 10u)
                                                },
                                        ),
                        )
                }
            }
            f.owner.foregroundEntry()
            runCurrent()
            val writes = f.repo.writes
            fun error() = f.owner.state.value.error
            // A tile's own, one acknowledged write.
            assertTrue(f.owner.setTileColor("a", " ef5a3a ").also { runCurrent() }.await())
            assertEquals("#EF5A3A", f.repo.saved.tiles.first { it.id == "a" }.barColor)
            assertEquals(writes + 1, f.repo.writes)
            assertFalse(f.owner.setTileColor("a", "coral").also { runCurrent() }.await())
            assertEquals("Use a color like #5D86CF", error())
            assertFalse(f.owner.setTileColor("gone", "#1E9E8A").also { runCurrent() }.await())
            assertEquals("That tile was closed.", error())
            // A session's, by its connection and the name its tile shows, which its tiles then
            // remember: one per session,
            // blank clearing it.
            assertTrue(
                f.owner.setSessionColor("a", " dev ", "#1e9e8a").also { runCurrent() }.await(),
            )
            assertEquals("dev", f.repo.saved.tiles.first { it.id == "a" }.sessionName)
            assertNull(
                "another session's tile",
                f.repo.saved.tiles.first { it.id == "b" }.sessionName,
            )
            assertTrue(f.owner.setSessionColor("b", "ops", "#9A6FD0").also { runCurrent() }.await())
            assertTrue(f.owner.setSessionColor("a", "dev", "#5D86CF").also { runCurrent() }.await())
            assertEquals(
                listOf(
                    SessionBarColor("host-id", "ops", "#9A6FD0"),
                    SessionBarColor("host-id", "dev", "#5D86CF"),
                ),
                f.repo.saved.sessionColors,
            )
            assertTrue(f.owner.setSessionColor("b", "ops", "").also { runCurrent() }.await())
            assertEquals(
                listOf(SessionBarColor("host-id", "dev", "#5D86CF")),
                f.repo.saved.sessionColors,
            )
            assertFalse(
                f.owner.setSessionColor("a", "bell\u0007", "#5D86CF").also { runCurrent() }.await(),
            )
            assertEquals("This session's name can't be saved.", error())
            assertFalse(f.owner.setSessionColor("a", "dev", "#5D86C").also { runCurrent() }.await())
            assertFalse(
                f.owner.setSessionColor("gone", "dev", "#9A6FD0").also { runCurrent() }.await(),
            )
            assertEquals("That tile was closed.", error())
            assertEquals(
                listOf(SessionBarColor("host-id", "dev", "#5D86CF")),
                f.repo.saved.sessionColors,
            )
            // A connection's, in its saved host.
            assertTrue(
                f.owner.setConnectionColor("host-id", "5d86cf").also { runCurrent() }.await(),
            )
            assertEquals("#5D86CF", f.catalog.value.hosts.single().barColor)
            assertTrue(f.owner.setConnectionColor("host-id", " ").also { runCurrent() }.await())
            assertNull(f.catalog.value.hosts.single().barColor)
            assertFalse(f.owner.setConnectionColor("gone", "#5D86CF").also { runCurrent() }.await())
            assertEquals("Host no longer exists", error())
            assertFalse(f.owner.setConnectionColor("host-id", "blue").also { runCurrent() }.await())
            assertEquals("Use a color like #5D86CF", error())
            // Saved, it clears what the last failure said, as a workspace save does.
            assertTrue(f.owner.setConnectionColor("host-id", "").also { runCurrent() }.await())
            assertNull(error())
            // Explicitly reselecting a tile's session keeps its own color; a new window is a new
            // tile, which takes its session's or its connection's color.
            f.owner.open(host(), session(), 2u, replaceTileId = "a")
            runCurrent()
            assertEquals("#EF5A3A", f.repo.saved.tiles.first { it.id == "a" }.barColor)
            assertTrue(f.owner.addWindow("a", 5u).also { runCurrent() }.await())
            assertNull(f.repo.saved.tiles.single { it.windowId == 5uL }.barColor)
            assertTrue(f.owner.setTileColor("a", "").also { runCurrent() }.await())
            assertNull("Blank clears it", f.repo.saved.tiles.first { it.id == "a" }.barColor)
            f.finish()
        }

    @Test
    fun aFullListOfSessionColorsMakesRoomFromRemovedHostsThenRefuses() = runTest {
        val others =
            (1 until MAX_SESSION_COLORS).map { SessionBarColor("removed", "s$it", "#5D86CF") }
        val f =
            CollectionFixture(
                this,
                twoTileCollection()
                    .copy(sessionColors = others + SessionBarColor("host-id", "kept", "#1E9E8A")),
            )
        f.owner.foregroundEntry()
        runCurrent()
        // Changing or clearing one needs no room: the host catalog isn't read.
        f.hostFailure = IOException("unreadable")
        val changed = f.owner.setSessionColor("a", "kept", "#EF5A3A").also { runCurrent() }.await()
        assertTrue(f.owner.state.value.error, changed)
        assertEquals(MAX_SESSION_COLORS, f.repo.saved.sessionColors.size)
        assertEquals(
            SessionBarColor("host-id", "kept", "#EF5A3A"),
            f.repo.saved.sessionColors.last(),
        )
        assertFalse(f.owner.setSessionColor("a", "new", "#EF5A3A").also { runCurrent() }.await())
        assertEquals("unreadable", f.owner.state.value.error)
        f.hostFailure = null
        // A new one, with the list full, drops a removed host's first.
        assertTrue(f.owner.setSessionColor("a", "new", "#9A6FD0").also { runCurrent() }.await())
        assertEquals(
            listOf(
                SessionBarColor("host-id", "kept", "#EF5A3A"),
                SessionBarColor("host-id", "new", "#9A6FD0"),
            ),
            f.repo.saved.sessionColors,
        )
        f.finish()
        // With none removed, it refuses.
        val full = (1..MAX_SESSION_COLORS).map { SessionBarColor("host-id", "s$it", "#5D86CF") }
        val g = CollectionFixture(this, twoTileCollection().copy(sessionColors = full))
        g.owner.foregroundEntry()
        runCurrent()
        assertFalse(
            g.owner.setSessionColor("a", "one more", "#9A6FD0").also { runCurrent() }.await(),
        )
        assertEquals("Too many session colors. Clear one first.", g.owner.state.value.error)
        assertEquals(full, g.repo.saved.sessionColors)
        assertTrue(g.owner.setSessionColor("a", "s1", "").also { runCurrent() }.await())
        assertEquals(full.drop(1), g.repo.saved.sessionColors)
        g.finish()
    }

    @Test
    fun clientSizesUseTheTilesCatalogHostAndRefuseChangedSettings() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        val asked = mutableListOf<Pair<SavedHost, SessionTargetIdentity>>()
        f.clientSizes = TmuxClientService { host, identity ->
            asked += host to identity
            listOf(TmuxClientSize("/dev/pts/1", 120, 40))
        }
        f.owner.foregroundEntry()
        runCurrent()
        f.catalog.value = HostCatalog(hosts = listOf(host().copy(displayName = "Laptop")))
        assertEquals(
            "Laptop" to listOf(TmuxClientSize("/dev/pts/1", 120, 40)),
            f.owner.clientSizes("a"),
        )
        assertEquals(listOf(host().copy(displayName = "Laptop") to identity), asked)
        f.catalog.value = HostCatalog(hosts = listOf(host().copy(displayName = " ")))
        assertEquals(
            "An unnamed host shows its address",
            host().address,
            f.owner.clientSizes("a").first,
        )
        f.catalog.value = HostCatalog(hosts = listOf(host().copy(port = 2200)))
        assertEquals(
            "Choose a session for this tile again first.",
            runCatching { f.owner.clientSizes("a") }.exceptionOrNull()!!.message,
        )
        assertEquals(
            "That tile was closed.",
            runCatching { f.owner.clientSizes("gone") }.exceptionOrNull()!!.message,
        )
        assertEquals("Refused requests never reach tmux", 2, asked.size)
        f.finish()
    }

    @Test
    fun anUnreadableHostCatalogLeavesHostsUnknownRatherThanFailing() = runTest {
        val f = CollectionFixture(this)
        val hosts =
            object : HostRepository by f.hosts {
                override val catalog =
                    kotlinx.coroutines.flow.flow<HostCatalog> {
                        throw java.io.IOException("unreadable")
                    }
            }
        val owner =
            CollectionCoordinator(
                f.repo,
                f.preferences,
                hosts,
                f.workspace,
                backgroundScope,
                ExitBarrier(),
                clients = TmuxClientService { _, _ -> emptyList() },
                sessions = SessionService { emptyList() },
            )
        assertEquals(emptyList<HostCatalog>(), owner.hostCatalog.toList())
        assertEquals(
            listOf(HostCatalog(hosts = listOf(host()))),
            f.owner.hostCatalog.take(1).toList(),
        )
    }

    @Test
    fun explicitReselectionRetiresOwnerBeforeReplacingStableTileAndRestartsAfterLastDrain() =
        runTest {
            val f = CollectionFixture(this)
            f.owner.foregroundEntry()
            runCurrent()
            f.owner.open(host(), session())
            runCurrent()
            val id = f.repo.saved.tiles.single().id
            val previous = f.owner.controller(id)!!
            f.owner.open(host(), session(43u), replaceTileId = id)
            runCurrent()
            assertEquals(id, f.repo.saved.tiles.single().id)
            assertEquals(43uL, f.repo.saved.tiles.single().sessionId)
            assertTrue(previous.state.value is TerminalUiState.Closed)
            assertTrue(f.owner.controller(id)!!.state.value is TerminalUiState.Live)
            assertEquals(1, f.raw.connections.first().detaches)
            f.finish()
        }

    @Test
    fun aRestartedServersReusedIdsAreNoDuplicateOfAStaleTile() = runTest {
        // tmux numbers sessions and windows from 0 again after a restart, so a tile rebound to the
        // new server can take
        // the numbers a stale tile of the old one still holds. One tile per window of one server.
        val restarted = SessionTargetIdentity(456u, 200u, 201u)
        val stale = twoTileCollection()
        val reused = stale.tiles[1].copy(sessionId = 42u, windowId = 2u)
        assertEquals(
            2,
            CollectionCodec.validate(
                    stale.copy(tiles = listOf(stale.tiles[0], reused.copy(identity = restarted))),
                )
                .tiles
                .size,
        )
        val duplicate = runCatching {
            CollectionCodec.validate(stale.copy(tiles = listOf(stale.tiles[0], reused)))
        }
            .exceptionOrNull()
        assertEquals("Duplicate window owners", duplicate?.message)
        // Choosing the restarted server's session 42, window 2 for b, while a still holds those
        // numbers from the old server.
        val f = CollectionFixture(this, stale.copy(autoResume = false))
        f.owner.foregroundEntry()
        runCurrent()
        val chosen =
            f.owner.open(host(), session().copy(identity = restarted), 2u, replaceTileId = "b")
        runCurrent()
        assertTrue(f.owner.state.value.error, chosen.await())
        assertEquals(
            listOf(Triple("a", 42uL, identity), Triple("b", 42uL, restarted)),
            f.repo.saved.tiles
                .map { Triple(it.id, it.sessionId, it.identity) }
                .sortedBy { it.first },
        )
        // A third server, started with the first one's pid: its session 42, chosen from the session
        // list, is a new tile, not a's.
        val again = SessionTargetIdentity(identity.serverPid, 300u, 301u)
        assertTrue(
            f.owner.state.value.error,
            f.owner.open(host(), session().copy(identity = again)).also { runCurrent() }.await(),
        )
        assertEquals(
            listOf(42uL to again),
            f.repo.saved.tiles
                .filter { it.id != "a" && it.id != "b" }
                .map { it.sessionId to it.identity },
        )
        f.finish()
    }

    @Test
    fun closeDuringLateSeedCannotResurrectTileOrDisturbSibling() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        val gate = CompletableDeferred<Unit>()
        f.raw.onOpen = { _, connection -> connection.apply { snapshotGate = gate } }
        f.owner.foregroundEntry()
        runCurrent()
        f.owner.closeTile("a")
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("b"), f.repo.saved.tiles.map { it.id })
        assertNull(f.owner.controller("a"))
        assertTrue(f.owner.controller("b")!!.state.value is TerminalUiState.Live)
        assertEquals(1, f.raw.connections.first().detaches)
        f.finish()
    }

    @Test
    fun textStepsScaleOnlyTheFullscreenTilesTemporarySizeAndRestoredScalesWaitForTheLoad() =
        runTest {
            // The tile menu's text steps and each tile's own fullscreen size.
            val f =
                CollectionFixture(
                    this,
                    twoTileCollection().copy(focusedTileId = "a", fullscreenTileId = "a"),
                )
            // Before the load (after process death): a step has nothing to act on, and the
            // activity's saved sizes are taken.
            f.owner.stepText("a", true)
            f.owner.restoreFullscreenScales(mapOf("a" to 2f))
            f.owner.retryLoad()
            runCurrent()
            assertEquals(mapOf("a" to 2f), f.owner.state.value.fullscreenScales)
            // Loaded, the workspace's own sizes are current.
            f.owner.restoreFullscreenScales(emptyMap())
            val saved = f.repo.saved
            // Fullscreen a's steps scale its temporary size, a pinch's step each; nothing is saved.
            f.owner.stepText("a", true)
            assertEquals(2f * TEXT_STEP, f.owner.state.value.fullscreenScales.getValue("a"), 1e-4f)
            f.owner.stepText("a", false)
            f.owner.stepText("a", false)
            assertEquals(2f / TEXT_STEP, f.owner.state.value.fullscreenScales.getValue("a"), 1e-4f)
            // Another tile's step is its window grid's, and b has no terminal yet: nothing changes.
            f.owner.stepText("b", true)
            runCurrent()
            assertEquals(setOf("a"), f.owner.state.value.fullscreenScales.keys)
            assertEquals(saved, f.repo.saved)
            f.finish()
        }

    @Test
    fun runtimeVersionAdvancesAcrossAdmitReplaceCloseAndExit() = runTest {
        val f = CollectionFixture(this, twoTileCollection())
        val initial = f.owner.runtimeVersion.value
        f.owner.foregroundEntry()
        runCurrent()
        val afterAdmit = f.owner.runtimeVersion.value
        assertTrue("Admitting tiles advances runtimeVersion", afterAdmit > initial)

        // Replacing tile a's binding retires the old runtime and admits a new one.
        val replaced =
            f.owner.open(
                host(),
                session()
                    .copy(
                        id = 99u,
                        identity = SessionTargetIdentity(identity.serverPid, 900u, 901u),
                    ),
                replaceTileId = "a",
            )
        runCurrent()
        assertTrue(replaced.await())
        val afterReplace = f.owner.runtimeVersion.value
        assertTrue("Replacing a tile binding advances runtimeVersion", afterReplace > afterAdmit)

        // Closing tile b removes its runtime and advances runtimeVersion.
        assertTrue(f.owner.closeTile("b").also { runCurrent() }.await())
        val afterClose = f.owner.runtimeVersion.value
        assertTrue("Closing a tile advances runtimeVersion", afterClose > afterReplace)

        // Exit clears remaining runtimes and advances runtimeVersion.
        f.owner.exit()
        runCurrent()
        assertTrue(
            "Exit clearing runtimes advances runtimeVersion",
            f.owner.runtimeVersion.value > afterClose,
        )
        f.finish()
    }
}
