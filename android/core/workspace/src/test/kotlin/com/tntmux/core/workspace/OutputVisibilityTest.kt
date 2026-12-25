package com.tntmux.core.workspace

import com.tntmux.core.input.ExtraKey
import com.tntmux.core.testing.CONNECTION_LOST
import com.tntmux.core.testing.FakeConnection
import com.tntmux.core.testing.FakeTerminalEngine
import com.tntmux.core.testing.FakeTileOwner
import com.tntmux.core.testing.NoTileEnergy
import com.tntmux.core.testing.TerminalFixture
import com.tntmux.core.testing.host
import com.tntmux.core.testing.identity
import com.tntmux.core.testing.snapshot
import com.tntmux.core.testing.tileTarget
import com.tntmux.ffi.CloseReason
import com.tntmux.ffi.RejectionReason
import com.tntmux.ffi.RetryClass
import com.tntmux.ffi.SessionIdentity
import com.tntmux.ffi.SessionSnapshot
import com.tntmux.ffi.TntmuxException
import com.tntmux.ffi.WindowGrid
import com.tntmux.programs.Programs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OutputVisibilityTest {
    @Test
    fun failedBackgroundPauseRejectsLateKeyboardCallbacksFromEveryPaneRenderer() {
        val f = TerminalFixture()
        val dispatcher = StandardTestDispatcher(f.scope.testScheduler)
        val screen = snapshot()
        val window = screen.windows.single()
        val pane = window.panes.single()
        f.connection.snapshots.clear()
        f.connection.snapshots.add(
            screen.copy(
                windows =
                    listOf(
                        window.copy(
                            panes =
                                listOf(
                                    pane.copy(width = 40u),
                                    pane.copy(id = 8u, x = 40u, width = 40u),
                                ),
                        ),
                    ),
            ),
        )
        val engines = mutableListOf<FakeTerminalEngine>()
        val owner = FakeTileOwner(f.scope)
        val controller =
            TerminalController(
                host(),
                42u,
                tileTarget(),
                owner,
                NoTileEnergy,
                f.service,
                TerminalEngineFactory { input ->
                    FakeTerminalEngine().also {
                        it.onInput = input
                        engines += it
                    }
                },
                Programs.all,
                suppliedScope = f.scope,
                terminalDispatcher = dispatcher,
                detachDispatcher = dispatcher,
            )
        owner.controller = controller
        controller.showPresentation(Any())
        controller.start()
        f.scope.testScheduler.runCurrent()
        assertEquals(2, engines.size)
        assertTrue(controller.state.value is TerminalUiState.Live)
        f.connection.outputFailure = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
        controller.setPresentationForeground(false)
        f.scope.testScheduler.runCurrent()
        // The failure keeps the live frame, stale, while the workspace retries.
        val failed = controller.state.value
        assertTrue(failed is TerminalUiState.Reconnecting)
        engines.forEach { it.keyboard("late JNI callback".encodeToByteArray()) }
        f.scope.testScheduler.runCurrent()
        assertEquals(failed, controller.state.value)
        assertTrue(controller.outputSuspended.value)
        assertTrue(f.connection.inputs.isEmpty())
        assertEquals(0, controller.retainedInputBytesForTesting)
        assertEquals(1, f.connection.detaches)
        assertEquals(1, f.service.openCalls)
        f.close(controller)
    }

    @Test
    fun visibilityChangesWhileResumeAcknowledgementWaitsRequireANewCapture() {
        val f = TerminalFixture()
        f.service.onOpen = { _, connection ->
            object : TerminalConnection by connection {
                override suspend fun setOutputWindow(windowId: ULong?): SessionSnapshot {
                    val captured = connection.snapshots.first()
                    connection.setOutputWindow(windowId)
                    return captured
                }
            }
        }
        val controller = f.create()
        controller.showPresentation(Any())
        f.scope.testScheduler.runCurrent()
        controller.setPresentationForeground(false)
        f.scope.testScheduler.runCurrent()
        val snapshots = f.connection.snapshotCalls
        val seeds = f.engine.replaced.size
        val gate = CompletableDeferred<Unit>()
        f.connection.outputGate = gate
        controller.setPresentationForeground(true)
        f.scope.testScheduler.runCurrent()
        controller.setPresentationForeground(false)
        f.service.listeners
            .single()
            .onPaneDelta(7u, 6u, "missed while acknowledging".encodeToByteArray())
        f.connection.snapshots.clear()
        f.connection.snapshots.add(snapshot(6u, "fresh capture"))
        controller.setPresentationForeground(true)
        gate.complete(Unit)
        f.scope.testScheduler.runCurrent()
        assertEquals(
            "The ACK's old capture must never be installed",
            seeds + 1,
            f.engine.replaced.size,
        )
        assertEquals("fresh capture", f.engine.replaced.last().seedRows.single().decodeToString())
        // Reveal pins before setOutputWindow, so the coalesced re-reveal takes one fresh snapshot.
        assertEquals(snapshots + 1, f.connection.snapshotCalls)
        assertEquals(listOf(2uL, null, 2uL), f.connection.outputWindows)
        assertFalse(controller.outputSuspended.value)
        assertTrue(f.engine.writes.isEmpty())
        f.close(controller)
    }

    @Test
    fun hiddenClosureBeforeOpenCompletesDisposesTheLateLease() {
        val f = TerminalFixture()
        val gate = CompletableDeferred<Unit>()
        f.service.openGate = gate
        val controller = f.create()
        controller.showPresentation(Any())
        controller.setPresentationForeground(false)
        f.scope.testScheduler.runCurrent()
        assertTrue(f.service.openStarted.isCompleted)
        f.service.listeners.single().onClosed(CloseReason.REMOTE_EXIT)
        f.scope.testScheduler.runCurrent()
        assertEquals(TerminalUiState.Closed(CloseReason.REMOTE_EXIT), controller.state.value)
        gate.complete(Unit)
        f.scope.testScheduler.runCurrent()
        assertEquals(TerminalUiState.Closed(CloseReason.REMOTE_EXIT), controller.state.value)
        assertTrue(f.engine.replaced.isEmpty())
        assertTrue(f.connection.outputWindows.isEmpty())
        assertEquals(1, f.connection.detaches)
        assertEquals(PasteRequestResult.NOT_LIVE, controller.paste("late lease"))
        f.close(controller)
    }

    @Test
    fun pendingVisibilityBaselineCannotPublishAfterAnExistingSendFails() {
        val f = TerminalFixture()
        val controller = f.createShown()
        f.scope.testScheduler.runCurrent()
        val seeds = f.engine.replaced.size
        val send = CompletableDeferred<Unit>()
        f.connection.sendGate = send
        f.engine.keyboard("before the reveal".encodeToByteArray())
        f.scope.testScheduler.runCurrent()
        assertTrue(f.connection.sendStarted.isCompleted)
        // The app goes to the background and back while the send waits, and the reveal's capture
        // waits for its acknowledgement.
        controller.setPresentationForeground(false)
        f.scope.testScheduler.runCurrent()
        val acknowledgement = CompletableDeferred<Unit>()
        f.connection.outputGate = acknowledgement
        controller.setPresentationForeground(true)
        f.scope.testScheduler.runCurrent()
        assertEquals(listOf(2uL, null, 2uL), f.connection.outputWindows)
        f.connection.sendFailure = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
        send.complete(Unit)
        f.scope.testScheduler.runCurrent()
        val failed = f.stale("Terminal input could not be sent.")
        assertEquals(failed, controller.state.value)
        acknowledgement.complete(Unit)
        f.scope.testScheduler.runCurrent()
        assertEquals(failed, controller.state.value)
        assertEquals(seeds, f.engine.replaced.size)
        assertEquals(1, f.connection.detaches)
        assertTrue(f.connection.inputs.isEmpty())
        assertEquals(PasteRequestResult.NOT_LIVE, controller.paste("not replayed"))
        f.close(controller)
    }

    @Test
    fun recoveredHiddenConnectionReportsFreshLiveOnlyAfterVisibleCapture() {
        val f = TerminalFixture()
        val dispatcher = StandardTestDispatcher(f.scope.testScheduler)
        val identity = SessionIdentity(1u, 2u, 3u)
        f.connection.snapshots.clear()
        f.connection.snapshots.add(snapshot().copy(identity = identity))
        val outcomes = mutableListOf<Boolean?>()
        val controller =
            TerminalController(
                host(),
                42u,
                tileTarget(identity = identity),
                FakeTileOwner(results = outcomes::add),
                NoTileEnergy,
                f.service,
                TerminalEngineFactory { input ->
                    f.engine.onInput = input
                    f.engine
                },
                Programs.all,
                suppliedScope = f.scope,
                terminalDispatcher = dispatcher,
                detachDispatcher = dispatcher,
                monotonicMillis = { f.monotonicTime },
                freshLiveReporter = f.reportedDurations::add,
            )
        controller.showPresentation(Any())
        controller.start()
        f.scope.launch { controller.recoverAttempt() }
        f.scope.testScheduler.runCurrent()
        assertEquals(listOf(Triple(2uL, WindowGrid(80u, 24u), true)), f.connection.windowSizes)
        f.service.listeners.single().onClosed(CloseReason.TRANSPORT_LOST)
        f.scope.testScheduler.runCurrent()
        assertTrue(controller.state.value is TerminalUiState.Reconnecting)
        val replacement = FakeConnection(snapshot(20u, "hidden attach").copy(identity = identity))
        f.service.connections.add(replacement)
        val gate = CompletableDeferred<Unit>()
        f.service.openGate = gate
        f.monotonicTime = 100
        f.scope.launch { controller.recoverAttempt() }
        f.scope.testScheduler.runCurrent()
        controller.setPresentationForeground(false)
        f.monotonicTime = 250
        gate.complete(Unit)
        f.scope.testScheduler.runCurrent()
        assertEquals(listOf<ULong?>(null), replacement.outputWindows)
        // A hidden reconnect pins no size: tmux's other clients keep sizing the window.
        assertTrue(replacement.windowSizes.isEmpty())
        assertTrue(controller.outputSuspended.value)
        assertNull(
            "Transport admission is complete even while the output is hidden",
            outcomes.last(),
        )
        assertTrue(f.reportedDurations.isEmpty())
        assertNull(controller.lastResumeDurationMillis)
        replacement.snapshots.clear()
        replacement.snapshots.add(snapshot(21u, "visible now").copy(identity = identity))
        f.monotonicTime = 400
        controller.setPresentationForeground(true)
        f.scope.testScheduler.runCurrent()
        assertFalse(controller.outputSuspended.value)
        assertEquals("visible now", f.engine.replaced.last().seedRows.single().decodeToString())
        assertEquals(listOf(Triple(2uL, WindowGrid(80u, 24u), true)), replacement.windowSizes)
        assertEquals(listOf(300L), f.reportedDurations)
        assertEquals(300L, controller.lastResumeDurationMillis)
        assertEquals(2, f.service.openCalls)
        f.close(controller)
    }

    @Test
    fun initialVisibilityBindingRejectsChangedIdentitySessionAndMissingWindow() {
        val replacements =
            listOf(
                snapshot().copy(identity = SessionIdentity(99u, 100u, 101u)),
                snapshot().copy(sessionId = 99u),
                snapshot().copy(windows = emptyList()),
            )
        for (replacement in replacements) {
            val f = TerminalFixture()
            f.service.onOpen = { _, connection ->
                object : TerminalConnection by connection {
                    override suspend fun setOutputWindow(windowId: ULong?): SessionSnapshot {
                        connection.setOutputWindow(windowId)
                        return replacement
                    }
                }
            }
            val controller = f.create()
            controller.showPresentation(Any())
            f.scope.testScheduler.runCurrent()
            assertTrue(
                "An obsolete visibility baseline must not become live",
                controller.state.value is TerminalUiState.Failed,
            )
            assertTrue(f.engine.replaced.isEmpty())
            assertEquals(PasteRequestResult.NOT_LIVE, controller.paste("wrong target"))
            assertEquals(listOf(2uL), f.connection.outputWindows)
            assertEquals(1, f.connection.detaches)
            f.close(controller)
        }
    }

    @Test
    fun pendingOldResumeCannotOverwriteOrFailARecoveredReplacementConnection() {
        for (oldFailure in listOf(false, true)) {
            val f = TerminalFixture()
            val controller = f.create()
            controller.showPresentation(Any())
            f.scope.testScheduler.runCurrent()
            val send = CompletableDeferred<Unit>()
            f.connection.sendGate = send
            f.engine.keyboard("before the background".encodeToByteArray())
            f.scope.testScheduler.runCurrent()
            controller.setPresentationForeground(false)
            f.scope.testScheduler.runCurrent()
            val gate = CompletableDeferred<Unit>()
            f.connection.outputGate = gate
            controller.setPresentationForeground(true)
            f.scope.testScheduler.runCurrent()
            val replacement = FakeConnection(snapshot(50u, "replacement"))
            f.service.connections.add(replacement)
            // While the resume waits, the key's send fails, which drops the connection, and
            // recovery replaces it.
            f.connection.sendFailure = IllegalStateException("send failed")
            send.complete(Unit)
            f.scope.testScheduler.runCurrent()
            f.recover(controller)
            f.scope.testScheduler.runCurrent()
            assertEquals(2, f.service.openCalls)
            if (oldFailure)
                f.connection.outputFailure =
                    TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
            gate.complete(Unit)
            f.scope.testScheduler.runCurrent()
            assertTrue(controller.state.value is TerminalUiState.Live)
            assertFalse(controller.outputSuspended.value)
            assertEquals("replacement", f.engine.replaced.last().seedRows.single().decodeToString())
            assertEquals(listOf(2uL), replacement.outputWindows)
            assertEquals(1, f.connection.detaches)
            assertEquals(0, replacement.detaches)
            assertEquals(PasteRequestResult.QUEUED, controller.paste("new owner"))
            f.scope.testScheduler.runCurrent()
            assertEquals("new owner", replacement.pastes.single().bytes.decodeToString())
            assertTrue(f.connection.pastes.isEmpty())
            f.close(controller)
        }
    }

    @Test
    fun remoteClosureDuringResumePreparationCannotPublishOrEnableInput() {
        val f = TerminalFixture()
        val controller = f.create()
        controller.showPresentation(Any())
        f.scope.testScheduler.runCurrent()
        controller.setPresentationForeground(false)
        f.scope.testScheduler.runCurrent()
        val seeds = f.engine.replaced.size
        val gate = CompletableDeferred<Unit>()
        f.engine.prepareGates.add(gate)
        controller.setPresentationForeground(true)
        f.scope.testScheduler.runCurrent()
        f.service.listeners.single().onClosed(CloseReason.REMOTE_EXIT)
        gate.complete(Unit)
        f.scope.testScheduler.runCurrent()
        val closed = controller.state.value as TerminalUiState.Closed
        assertEquals(CloseReason.REMOTE_EXIT, closed.reason)
        assertEquals(7uL, closed.stale?.live?.paneId)
        assertEquals(seeds, f.engine.replaced.size)
        assertEquals(1, f.engine.discarded.size)
        assertTrue(controller.outputSuspended.value)
        assertEquals(PasteRequestResult.NOT_LIVE, controller.paste("closed"))
        assertEquals(1, f.connection.detaches)
        f.close(controller)
    }

    @Test
    fun hiddenMetadataAndKeyboardAreDiscardedButClosureStillReachesTheOwner() {
        val f = TerminalFixture()
        val controller = f.create()
        controller.showPresentation(Any())
        f.scope.testScheduler.runCurrent()
        controller.setPresentationForeground(false)
        f.scope.testScheduler.runCurrent()
        val snapshots = f.connection.snapshotCalls
        val seeds = f.engine.replaced.size
        val titles = controller.paneTitles.value
        f.service.listeners.single().onPaneTitle(6u, 7u, "hidden rename")
        f.service.listeners.single().onPaneTitle(7u, 999u, "")
        f.service.listeners.single().onResyncRequired()
        f.engine.keyboard("hidden key".encodeToByteArray())
        assertFalse(controller.selectWindow(2u))
        f.scope.testScheduler.runCurrent()
        assertEquals(snapshots, f.connection.snapshotCalls)
        assertEquals(seeds, f.engine.replaced.size)
        assertEquals(titles, controller.paneTitles.value)
        assertEquals(0, controller.retainedInboundBytesForTesting)
        assertTrue(f.connection.inputs.isEmpty())
        f.service.listeners.single().onClosed(CloseReason.TRANSPORT_LOST)
        f.scope.testScheduler.runCurrent()
        assertEquals(f.stale(CONNECTION_LOST), controller.state.value)
        assertEquals(true, f.recoveryResults.last())
        assertEquals(1, f.connection.detaches)
        f.close(controller)
    }

    @Test
    fun mouseReleaseIsDeliveredWhileOutputRemainsFullyHidden() {
        val f = TerminalFixture()
        val controller = f.create()
        controller.showPresentation(Any())
        f.scope.testScheduler.runCurrent()
        val generation = f.engine.mouseScrollState.generation
        assertTrue(
            controller.dispatchMouseInput(7u, generation, "press".encodeToByteArray(), false),
        )
        f.scope.testScheduler.runCurrent()
        controller.setPresentationForeground(false)
        assertTrue(
            controller.dispatchMouseInput(7u, generation, "release".encodeToByteArray(), true),
        )
        f.scope.testScheduler.runCurrent()
        assertTrue(controller.outputSuspended.value)
        assertEquals(listOf(2uL, null), f.connection.outputWindows)
        assertEquals(
            listOf("press", "release"),
            f.connection.inputs.map { it.second.decodeToString() },
        )
        assertEquals(0, controller.retainedInputBytesForTesting)
        assertFalse(controller.dispatchMouseInput(7u, generation, byteArrayOf(), true))
        assertFalse(
            controller.dispatchMouseInput(
                99u,
                generation,
                "removed pane".encodeToByteArray(),
                true,
            ),
        )
        f.scope.testScheduler.runCurrent()
        assertEquals(
            "Invalid cleanup packets must not reach the SSH writer",
            2,
            f.connection.inputs.size,
        )
        assertFalse(
            controller.dispatchMouseInput(7u, generation, "new press".encodeToByteArray(), false),
        )
        f.close(controller)
    }

    @Test
    fun coalescedResumeSnapshotFailureKeepsTheRetainedFrameNonInteractive() {
        val f = TerminalFixture()
        val controller = f.create()
        controller.showPresentation(Any())
        f.scope.testScheduler.runCurrent()
        val seeds = f.engine.replaced.size
        controller.setPresentationForeground(false)
        controller.setPresentationForeground(true)
        f.connection.snapshotFailure = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
        f.scope.testScheduler.runCurrent()
        assertEquals(
            f.stale("Terminal refresh failed. Retrying when visible."),
            controller.state.value,
        )
        assertTrue(controller.outputSuspended.value)
        assertEquals(seeds, f.engine.replaced.size)
        assertEquals(listOf(2uL), f.connection.outputWindows)
        assertEquals(1, f.connection.detaches)
        assertEquals(PasteRequestResult.NOT_LIVE, controller.paste("not replayed"))
        f.close(controller)
    }

    @Test
    fun coalescedVisibilityDuringOrdinaryResnapshotCannotPublishAnOldScreenAsFresh() {
        val f = TerminalFixture()
        val controller = f.create()
        val view = Any()
        controller.showPresentation(view)
        f.scope.testScheduler.runCurrent()
        val gate = CompletableDeferred<Unit>()
        f.engine.prepareGates.add(gate)
        f.service.listeners.single().onResyncRequired()
        f.scope.testScheduler.runCurrent()
        assertTrue(f.engine.prepareStarted.isCompleted)
        controller.setPresentationForeground(false)
        f.service.listeners.single().onPaneDelta(7u, 6u, "missed".encodeToByteArray())
        f.connection.snapshots.clear()
        f.connection.snapshots.add(snapshot(6u, "fresh after resync"))
        controller.setPresentationForeground(true)
        val gatesAtPublication = mutableListOf<Boolean>()
        f.engine.onPublish = { gatesAtPublication += controller.outputSuspended.value }
        gate.complete(Unit)
        f.scope.testScheduler.runCurrent()
        assertEquals(
            "Old and replacement publication both precede input enable",
            listOf(true, true),
            gatesAtPublication,
        )
        assertEquals(
            "fresh after resync",
            f.engine.replaced.last().seedRows.single().decodeToString(),
        )
        assertFalse(controller.outputSuspended.value)
        assertEquals(listOf(2uL), f.connection.outputWindows)
        f.close(controller)
    }

    @Test
    fun backgroundBeforeAttachDoesNotResumeUntilThereIsAVisiblePresenter() {
        val f = TerminalFixture()
        val controller = f.create()
        controller.setPresentationForeground(false)
        f.scope.testScheduler.runCurrent()
        assertEquals(listOf<ULong?>(null), f.connection.outputWindows)
        assertTrue(controller.outputSuspended.value)
        controller.setPresentationForeground(true)
        f.scope.testScheduler.advanceTimeBy(10_000)
        f.scope.testScheduler.runCurrent()
        assertEquals(listOf<ULong?>(null), f.connection.outputWindows)
        controller.showPresentation(Any())
        f.scope.testScheduler.runCurrent()
        assertEquals(listOf(null, 2uL), f.connection.outputWindows)
        assertFalse(controller.outputSuspended.value)
        assertEquals(1, f.service.openCalls)
        f.close(controller)
    }

    @Test
    fun visibilityChangesDuringNativePrepareRequireAnotherFreshWatermark() {
        val f = TerminalFixture()
        val controller = f.create()
        val view = Any()
        controller.showPresentation(view)
        f.scope.testScheduler.runCurrent()
        controller.setPresentationForeground(false)
        f.scope.testScheduler.runCurrent()
        val gate = CompletableDeferred<Unit>()
        f.engine.prepareGates.add(gate)
        controller.setPresentationForeground(true)
        f.scope.testScheduler.runCurrent()
        assertTrue(f.engine.prepareStarted.isCompleted)
        controller.setPresentationForeground(false)
        f.service.listeners.single().onPaneDelta(7u, 6u, "newer".encodeToByteArray())
        f.connection.snapshots.clear()
        f.connection.snapshots.add(snapshot(6u, "newer"))
        controller.setPresentationForeground(true)
        assertEquals(PasteRequestResult.NOT_LIVE, controller.paste("stale"))
        gate.complete(Unit)
        f.scope.testScheduler.runCurrent()
        assertFalse(controller.outputSuspended.value)
        assertEquals("newer", f.engine.replaced.last().seedRows.single().decodeToString())
        assertTrue(f.connection.pastes.isEmpty())
        f.service.listeners.single().onPaneDelta(7u, 7u, "next".encodeToByteArray())
        f.scope.testScheduler.runCurrent()
        assertEquals(listOf("next"), f.engine.writes.map { it.decodeToString() })
        f.close(controller)
    }

    @Test
    fun coalescedBackgroundAndForegroundRefreshDroppedOutputAndReleaseInput() {
        val f = TerminalFixture()
        val controller = f.create()
        val view = Any()
        controller.showPresentation(view)
        f.scope.testScheduler.runCurrent()
        val snapshots = f.connection.snapshotCalls
        val seeds = f.engine.replaced.size
        val generation = f.engine.mouseScrollState.generation
        assertTrue(controller.dispatchMouseInput(7u, generation, "down".encodeToByteArray(), false))
        f.scope.testScheduler.runCurrent()
        controller.setPresentationForeground(false)
        assertFalse(
            controller.dispatchMouseInput(
                7u,
                generation,
                "hidden press".encodeToByteArray(),
                false,
            ),
        )
        assertTrue(controller.dispatchMouseInput(7u, generation, "up".encodeToByteArray(), true))
        f.service.listeners.single().onPaneDelta(7u, 6u, "missed".encodeToByteArray())
        f.connection.snapshots.clear()
        f.connection.snapshots.add(snapshot(6u, "caught up"))
        controller.setPresentationForeground(true)
        assertTrue(controller.outputSuspended.value)
        f.scope.testScheduler.runCurrent()
        assertFalse(controller.outputSuspended.value)
        assertEquals(snapshots + 1, f.connection.snapshotCalls)
        assertEquals(seeds + 1, f.engine.replaced.size)
        assertEquals("caught up", f.engine.replaced.last().seedRows.single().decodeToString())
        assertEquals(listOf("down", "up"), f.connection.inputs.map { it.second.decodeToString() })
        assertEquals(listOf(2uL), f.connection.outputWindows)
        f.close(controller)
    }

    @Test
    fun backgroundDropsHiddenWorkAndResumeInstallsOneFreshWatermarkWithoutReopening() {
        val f = TerminalFixture()
        val controller = f.create()
        val presentation = Any()
        controller.showPresentation(presentation)
        f.scope.testScheduler.runCurrent()
        assertEquals(listOf(2uL), f.connection.outputWindows)
        val initialSeeds = f.engine.replaced.size
        val initialSnapshots = f.connection.snapshotCalls
        controller.setPresentationForeground(false)
        assertTrue(controller.outputSuspended.value)
        f.scope.testScheduler.runCurrent()
        repeat(1_000) {
            f.service.listeners.single().onPaneDelta(7u, (it + 6).toULong(), byteArrayOf(65))
        }
        f.scope.testScheduler.runCurrent()
        assertTrue(f.engine.writes.isEmpty())
        assertEquals(initialSeeds, f.engine.replaced.size)
        assertEquals(initialSnapshots, f.connection.snapshotCalls)
        assertEquals(
            PasteRequestResult.NOT_LIVE,
            controller.pasteFromClipboard { error("Hidden clipboard read") },
        )
        controller.pressExtraKey(ExtraKey.ESCAPE)
        assertTrue(f.engine.dispatched.isEmpty())
        f.connection.snapshots.clear()
        f.connection.snapshots.add(snapshot(1_005u, "fresh"))
        controller.setPresentationForeground(true)
        f.scope.testScheduler.runCurrent()
        assertFalse(controller.outputSuspended.value)
        assertEquals(listOf(2uL, null, 2uL), f.connection.outputWindows)
        assertEquals(initialSeeds + 1, f.engine.replaced.size)
        assertEquals("fresh", f.engine.replaced.last().seedRows.single().decodeToString())
        f.service.listeners.single().onPaneDelta(7u, 1_005u, byteArrayOf(88))
        f.service.listeners.single().onPaneDelta(7u, 1_006u, byteArrayOf(66))
        f.scope.testScheduler.runCurrent()
        assertEquals(listOf("B"), f.engine.writes.map { it.decodeToString() })
        assertEquals(1, f.service.openCalls)
        assertEquals(0, f.connection.detaches)
        // It pins its window while shown, and releases it to tmux's other clients while hidden.
        assertEquals(
            listOf(2uL to true, 2uL to false, 2uL to true),
            f.connection.windowSizes.map { it.first to it.third },
        )
        f.close(controller)
    }

    @Test
    fun multiplePresentersAndGraceKeepQuickNavigationLocal() {
        val f = TerminalFixture()
        val controller = f.create()
        val a = Any()
        val b = Any()
        controller.showPresentation(a)
        controller.showPresentation(b)
        f.scope.testScheduler.runCurrent()
        val seeds = f.engine.replaced.size
        controller.hidePresentation(a)
        f.scope.testScheduler.advanceTimeBy(10_000)
        f.scope.testScheduler.runCurrent()
        assertEquals(listOf(2uL), f.connection.outputWindows)
        controller.hidePresentation(b)
        f.scope.testScheduler.runCurrent()
        f.scope.testScheduler.advanceTimeBy(4_999)
        controller.showPresentation(a)
        f.scope.testScheduler.advanceTimeBy(1)
        f.scope.testScheduler.runCurrent()
        assertEquals(listOf(2uL), f.connection.outputWindows)
        assertEquals(seeds, f.engine.replaced.size)
        controller.hidePresentation(a)
        f.scope.testScheduler.runCurrent()
        f.scope.testScheduler.advanceTimeBy(5_000)
        f.scope.testScheduler.runCurrent()
        assertEquals(listOf(2uL, null), f.connection.outputWindows)
        assertTrue(controller.outputSuspended.value)
        f.close(controller)
    }

    @Test
    fun hideDuringResumeKeepsInputBlockedAndReconcilesLatestIntent() {
        val f = TerminalFixture()
        val controller = f.create()
        val view = Any()
        controller.showPresentation(view)
        f.scope.testScheduler.runCurrent()
        controller.setPresentationForeground(false)
        f.scope.testScheduler.runCurrent()
        f.connection.outputGate = CompletableDeferred()
        controller.setPresentationForeground(true)
        f.scope.testScheduler.runCurrent()
        assertEquals(PasteRequestResult.NOT_LIVE, controller.paste("not replayed"))
        controller.setPresentationForeground(false)
        f.connection.outputGate!!.complete(Unit)
        f.scope.testScheduler.runCurrent()
        assertTrue(controller.outputSuspended.value)
        assertEquals(listOf(2uL, null, 2uL, null), f.connection.outputWindows)
        assertTrue(f.connection.pastes.isEmpty())
        controller.setPresentationForeground(true)
        f.scope.testScheduler.runCurrent()
        assertFalse(controller.outputSuspended.value)
        assertEquals(PasteRequestResult.QUEUED, controller.paste("visible"))
        f.scope.testScheduler.runCurrent()
        assertEquals("visible", f.connection.pastes.single().bytes.decodeToString())
        f.close(controller)
    }

    @Test
    fun failedResumeCannotEnableInputOrPublishAFalseFreshFrame() {
        val f = TerminalFixture()
        val controller = f.create()
        val view = Any()
        controller.showPresentation(view)
        f.scope.testScheduler.runCurrent()
        controller.setPresentationForeground(false)
        f.scope.testScheduler.runCurrent()
        val seeds = f.engine.replaced.size
        f.connection.outputFailure =
            TntmuxException.Rejected(
                RejectionReason.VISIBILITY_REJECTED,
                RetryClass.TRANSIENT,
                "refresh failed",
            )
        controller.setPresentationForeground(true)
        f.scope.testScheduler.runCurrent()
        assertFalse(controller.state.value is TerminalUiState.Live)
        assertTrue(controller.outputSuspended.value)
        assertEquals(seeds, f.engine.replaced.size)
        assertEquals(PasteRequestResult.NOT_LIVE, controller.paste("blocked"))
        f.close(controller)
    }

    @Test
    fun aWindowTmuxRefusesWhenItsTileShowsAgainIsGoneNotItsSession() {
        // The core reports the window loss on reveal. The tile waits for the user.
        val f = TerminalFixture()
        val controller = f.create()
        val view = Any()
        controller.showPresentation(view)
        f.scope.testScheduler.runCurrent()
        controller.setPresentationForeground(false)
        f.scope.testScheduler.runCurrent()
        f.connection.outputFailure = TntmuxException.WindowGone(RetryClass.NEEDS_USER)
        controller.setPresentationForeground(true)
        f.scope.testScheduler.runCurrent()
        assertEquals(TargetLoss.WINDOW, controller.state.value.lostTarget)
        assertEquals(1, f.service.openCalls)
        f.close(controller)
    }

    @Test
    fun closeDuringNativeVisibilityCallOwnsItsCompletionWithoutPublishingLate() {
        val f = TerminalFixture()
        val controller = f.create()
        val view = Any()
        controller.showPresentation(view)
        f.scope.testScheduler.runCurrent()
        val seeds = f.engine.replaced.size
        f.connection.outputGate = CompletableDeferred()
        controller.setPresentationForeground(false)
        f.scope.testScheduler.runCurrent()
        controller.close()
        f.connection.outputGate!!.complete(Unit)
        f.scope.testScheduler.runCurrent()
        assertTrue(controller.state.value is TerminalUiState.Closed)
        assertEquals(seeds, f.engine.replaced.size)
        assertEquals(1, f.connection.detaches)
        f.close(controller)
    }

    @Test
    fun hiddenDeadlineIsNotRestartedByRepeatedLayoutAndNeverPolls() = runTest {
        val changes = mutableListOf<Boolean>()
        val visibility = OutputVisibility(backgroundScope, changes::add)
        visibility.update(false, true)
        runCurrent()
        repeat(4) {
            advanceTimeBy(1_000)
            visibility.update(false, true)
        }
        assertTrue(changes.isEmpty())
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf(false), changes)
        repeat(10) {
            visibility.update(false, true)
            advanceTimeBy(60_000)
            runCurrent()
        }
        assertEquals(listOf(false), changes)
        visibility.update(true, true)
        visibility.update(true, true)
        assertEquals(listOf(false, true), changes)
    }

    @Test
    fun quickRevealCancelsDeadlineAndBackgroundPausesImmediately() = runTest {
        val changes = mutableListOf<Boolean>()
        val visibility = OutputVisibility(backgroundScope, changes::add)
        visibility.update(false, true)
        runCurrent()
        advanceTimeBy(4_999)
        visibility.update(true, true)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(changes.isEmpty())
        visibility.update(false, true)
        runCurrent()
        visibility.update(true, false)
        assertEquals(listOf(false), changes)
        advanceTimeBy(10_000)
        runCurrent()
        visibility.update(false, true)
        assertEquals(listOf(false), changes)
        visibility.update(true, true)
        assertEquals(listOf(false, true), changes)
    }

    @Test
    fun foregroundPresentationKeepsLiveTileConnectedUntilExplicitBackground() {
        val f = TerminalFixture()
        val controller = f.create()
        val token = Any()
        controller.showPresentation(token)
        f.scope.testScheduler.runCurrent()
        assertTrue(controller.state.value is TerminalUiState.Live)
        assertTrue(controller.wantsOutput)
        assertFalse(controller.outputSuspended.value)
        assertEquals(listOf<ULong?>(2uL), f.connection.outputWindows)

        // Repeated foreground updates without backgrounding never emit no-output, reseed, or
        // detach.
        val snapshotsBefore = f.connection.snapshotCalls
        val seedsBefore = f.engine.replaced.size
        controller.setPresentationForeground(true)
        f.scope.testScheduler.advanceTimeBy(OutputVisibility.HIDDEN_GRACE_MILLIS + 1_000)
        f.scope.testScheduler.runCurrent()
        assertTrue(controller.state.value is TerminalUiState.Live)
        assertTrue(controller.wantsOutput)
        assertFalse(controller.outputSuspended.value)
        assertEquals(snapshotsBefore, f.connection.snapshotCalls)
        assertEquals(seedsBefore, f.engine.replaced.size)
        assertEquals(listOf<ULong?>(2uL), f.connection.outputWindows)
        assertEquals(0, f.connection.detaches)

        // Explicit backgrounding pauses output immediately without grace and without detaching.
        controller.setPresentationForeground(false)
        f.scope.testScheduler.runCurrent()
        assertFalse(controller.wantsOutput)
        assertTrue(controller.outputSuspended.value)
        assertEquals(listOf<ULong?>(2uL, null), f.connection.outputWindows)
        assertEquals(0, f.connection.detaches)
        f.close(controller)
    }
}
