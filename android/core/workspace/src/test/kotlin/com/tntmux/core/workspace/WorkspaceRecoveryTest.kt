package com.tntmux.core.workspace

import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.SavedHost
import com.tntmux.core.testing.FakeConnection
import com.tntmux.core.testing.FakeTerminalEngine
import com.tntmux.core.testing.FakeTerminalService
import com.tntmux.core.testing.FakeTileOwner
import com.tntmux.core.testing.NoTileEnergy
import com.tntmux.core.testing.NoWorkspaceEnergy
import com.tntmux.core.testing.host
import com.tntmux.core.testing.identity
import com.tntmux.core.testing.openSession
import com.tntmux.core.testing.snapshot
import com.tntmux.core.testing.tileTarget
import com.tntmux.ffi.CloseReason
import com.tntmux.ffi.HostKeyFirstContact
import com.tntmux.ffi.InvalidArgumentReason
import com.tntmux.ffi.RetryClass
import com.tntmux.ffi.SessionIdentity
import com.tntmux.ffi.SessionSnapshot
import com.tntmux.ffi.TimeoutOperation
import com.tntmux.ffi.TntmuxException
import com.tntmux.programs.Programs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private val targetIdentity = SessionIdentity(123u, 100u, 101u)

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WorkspaceRecoveryTest {
    @Test
    fun backgroundDuringHostCheckDefersSessionAdmissionUntilReveal() = runTest {
        val f = RecoveryFixture(this)
        val controller = f.open()
        val gate = CompletableDeferred<Unit>()
        f.checkGate = gate
        f.ready()
        assertEquals(1, f.checks.size)
        assertEquals(0, f.raw.openCalls)
        f.owner.uiBackgrounded()
        gate.complete(Unit)
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals("A late host check must not start a hidden SSH session", 0, f.raw.openCalls)
        assertEquals(1, f.checks.size)
        f.owner.uiForegrounded()
        runCurrent()
        assertEquals(2, f.checks.size)
        assertEquals(1, f.raw.openCalls)
        assertTrue(controller.state.value is TerminalUiState.Live)
        assertSame(controller, f.owner.controller(WorkspaceKey(host().id, 42u)))
        f.finish()
    }

    @Test
    fun inlineCheckedSeedCompletesRecovery() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val raw = FakeTerminalService()
        raw.connections.add(FakeConnection(snapshot().copy(identity = targetIdentity)))
        val outcomes = mutableListOf<Boolean?>()
        val controller =
            TerminalController(
                host(),
                42u,
                tileTarget(identity = targetIdentity),
                FakeTileOwner(results = outcomes::add),
                NoTileEnergy,
                raw,
                TerminalEngineFactory { FakeTerminalEngine() },
                Programs.all,
                CoroutineScope(backgroundScope.coroutineContext + dispatcher),
                dispatcher,
                freshLiveReporter = {},
                detachDispatcher = dispatcher,
            )
        controller.start()
        controller.recoverAttempt()
        assertTrue(controller.state.value is TerminalUiState.Live)
        assertEquals(listOf<Boolean?>(null), outcomes)
        controller.close()
        testScheduler.runCurrent()
    }

    @Test
    fun aBindingCannotBeReopenedForAnotherIdentityAndIdleDestructionIsHarmless() = runTest {
        val f = RecoveryFixture(this)
        // The fake service's session identity, not the fixture's target.
        f.owner.openSession(host(), 42u)
        assertThrows(IllegalStateException::class.java) { f.open() }
        f.ready()
        f.finish()
        val before = f.owner.state.value
        f.owner.serviceDestroyed(before.epoch)
        assertEquals(before, f.owner.state.value)
        f.finish()
    }

    @Test
    fun interruptedCatalogObservationResumesAndCancelledOpenRetriesOnceAfterItsBackoff() = runTest {
        val f = RecoveryFixture(this, catalogFailureOnce = true)
        f.raw.openFailures.add(
            kotlinx.coroutines.CancellationException("credential read interrupted"),
        )
        val controller = f.open()
        f.ready()
        assertTrue(controller.state.value is TerminalUiState.Failed)
        // It retries after its backoff, once: no spin.
        advanceTimeBy(999)
        testScheduler.runCurrent()
        assertEquals(1, f.checks.size)
        advanceTimeBy(1)
        testScheduler.runCurrent()
        assertEquals(2, f.checks.size)
        assertTrue(controller.state.value is TerminalUiState.Live)
        f.catalog.value = HostCatalog(hosts = listOf(host().copy(address = "changed.example")))
        testScheduler.runCurrent()
        // The host's address changed: recovery waits for a new selection.
        f.raw.listeners.last().onClosed(CloseReason.TRANSPORT_LOST)
        advanceTimeBy(60_000)
        testScheduler.runCurrent()
        assertEquals(2, f.checks.size)
        f.finish()
    }

    @Test
    fun catalogEditsInvalidateHiddenBindingsAndRemovalClosesThemWithoutUiCallbacks() = runTest {
        val f = RecoveryFixture(this)
        val controller = f.open()
        f.ready()
        f.owner.uiBackgrounded()
        f.catalog.value = HostCatalog(hosts = listOf(host().copy(address = "edited.example")))
        testScheduler.runCurrent()
        f.raw.listeners.first().onClosed(CloseReason.TRANSPORT_LOST)
        f.network.emit(NetworkHint.AVAILABLE)
        advanceTimeBy(60_000)
        testScheduler.runCurrent()
        assertEquals(1, f.checks.size)
        assertEquals(1, f.raw.openCalls)
        assertTrue(
            (controller.state.value as TerminalUiState.Reconnecting)
                .errorMessage!!
                .contains("Choose a session"),
        )
        // Retry can't help it: its body offers Choose session alone.
        assertTrue((controller.state.value as TerminalUiState.Reconnecting).waitsForChoice)
        f.catalog.value = HostCatalog()
        testScheduler.runCurrent()
        assertEquals(WorkspacePhase.IDLE, f.owner.state.value.phase)
        assertEquals(1, f.network.closed)
        f.finish()
    }

    @Test
    fun editedBindingCannotAttachAfterAnInflightCheckOrBeforeServicePromotion() = runTest {
        for (inFlight in listOf(false, true)) {
            val f = RecoveryFixture(this)
            val controller = f.open()
            f.checkGate = CompletableDeferred()
            if (inFlight) f.ready()
            controller.updateHost(host().copy(address = "replacement.example"))
            if (!inFlight) f.ready()
            f.checkGate!!.complete(Unit)
            testScheduler.runCurrent()
            controller.retry()
            f.network.emit(NetworkHint.AVAILABLE)
            advanceTimeBy(60_000)
            testScheduler.runCurrent()
            assertTrue(
                (controller.state.value as TerminalUiState.Failed)
                    .message
                    .contains("Choose a session"),
            )
            assertTrue((controller.state.value as TerminalUiState.Failed).waitsForChoice)
            assertEquals(if (inFlight) 1 else 0, f.checks.size)
            assertEquals(0, f.raw.openCalls)
            f.finish()
        }
    }

    @Test
    fun metadataEditsRetainHealthyAndPendingBindingsAndSharedHostChecks() = runTest {
        val f = RecoveryFixture(this)
        val first = f.open()
        val sibling = f.open(id = 43u)
        f.ready()
        val edited = host().copy(displayName = "renamed host", favorite = true)
        first.updateHost(edited)
        assertTrue(first.state.value is TerminalUiState.Live)
        assertEquals(0, f.raw.connections.first().detaches)
        f.checkFailure = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
        f.raw.listeners[0].onClosed(CloseReason.TRANSPORT_LOST)
        testScheduler.runCurrent()
        first.updateHost(edited.copy(displayName = "renamed again"))
        sibling.updateHost(edited)
        f.checkFailure = null
        advanceTimeBy(250)
        f.raw.listeners[1].onClosed(CloseReason.TRANSPORT_LOST)
        testScheduler.runCurrent()
        assertTrue(sibling.state.value is TerminalUiState.Live)
        assertFalse(first.state.value is TerminalUiState.Live)
        assertEquals(3, f.checks.size)
        val third = f.open(host = edited, id = 44u)
        testScheduler.runCurrent()
        assertTrue(third.state.value is TerminalUiState.Live)
        assertEquals(4, f.checks.size)
        advanceTimeBy(750)
        testScheduler.runCurrent()
        assertTrue(first.state.value is TerminalUiState.Live)
        assertEquals(5, f.checks.size)
        assertEquals(1, f.raw.connections[0].detaches)
        assertEquals(0, f.raw.suspendCalls)
        f.finish()
    }

    @Test
    fun aTitleBarColorNeverSplitsASharedRecoveryBucketOrBreaksABinding() = runTest {
        val f = RecoveryFixture(this)
        val colored = host().copy(barColor = "#1E9E8A")
        val first = f.open()
        val sibling = f.open(id = 43u)
        f.ready()
        // The catalog's color edit is presentation: both bindings stay.
        f.catalog.value = HostCatalog(hosts = listOf(colored))
        testScheduler.runCurrent()
        assertTrue(
            first.state.value is TerminalUiState.Live &&
                sibling.state.value is TerminalUiState.Live,
        )
        assertEquals(0, f.raw.connections.sumOf { it.detaches })
        // A tile opened on the colored host joins the same bucket: lost together, one host check
        // brings all three back.
        val third = f.open(host = colored, id = 44u)
        testScheduler.runCurrent()
        assertTrue(third.state.value is TerminalUiState.Live)
        val before = f.checks.size
        f.checkGate = CompletableDeferred()
        for (listener in f.raw.listeners.takeLast(3)) listener.onClosed(CloseReason.TRANSPORT_LOST)
        testScheduler.runCurrent()
        f.checkGate!!.complete(Unit)
        f.checkGate = null
        testScheduler.runCurrent()
        assertTrue(listOf(first, sibling, third).all { it.state.value is TerminalUiState.Live })
        assertEquals(before + 1, f.checks.size)
        f.finish()
    }

    @Test
    fun aTitleBarColorEditDuringAnAttachStillGoesLiveWithNoSecondOpen() = runTest {
        val f = RecoveryFixture(this)
        val controller = f.open()
        f.ready()
        f.raw.openGate = CompletableDeferred()
        f.raw.listeners.last().onClosed(CloseReason.TRANSPORT_LOST)
        testScheduler.runCurrent()
        val opens = f.raw.openCalls
        // Its reattach is opening when the color changes.
        f.catalog.value = HostCatalog(hosts = listOf(host().copy(barColor = "#EF5A3A")))
        testScheduler.runCurrent()
        f.raw.openGate!!.complete(Unit)
        f.raw.openGate = null
        testScheduler.runCurrent()
        assertTrue(controller.state.value is TerminalUiState.Live)
        assertEquals(opens, f.raw.openCalls)
        assertEquals(0, f.raw.connections.last().detaches)
        f.finish()
    }

    @Test
    fun unavailableForegroundServiceOrObserverCleanupCannotLeakARecoveryOwner() = runTest {
        for (throwStart in listOf(false, true)) {
            val f = RecoveryFixture(this, NetworkHint.AVAILABLE)
            f.network.closeFailure = IllegalStateException("observer unregister unavailable")
            if (throwStart) {
                f.startFailure = IllegalStateException("service start denied")
                assertThrows(IllegalStateException::class.java) { f.open() }
            } else {
                f.open()
                f.owner.serviceStartFailed(f.owner.state.value.epoch)
            }
            testScheduler.runCurrent()
            assertEquals(WorkspacePhase.IDLE, f.owner.state.value.phase)
            assertEquals(1, f.network.closed)
            assertEquals(0, f.checks.size)
            assertTrue(f.owner.state.value.sessions.isEmpty())
            f.finish()
        }
    }

    @Test
    fun controllerRecoveryAdmissionClosedCoreAndHostEditOpenNothingByThemselves() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val raw = FakeTerminalService()
        val outcomes = mutableListOf<Boolean?>()
        val owner = FakeTileOwner(results = outcomes::add)
        val controller =
            TerminalController(
                host(),
                42u,
                tileTarget(identity = targetIdentity),
                owner,
                NoTileEnergy,
                raw,
                TerminalEngineFactory { FakeTerminalEngine() },
                Programs.all,
                backgroundScope,
                dispatcher,
                freshLiveReporter = {},
                detachDispatcher = dispatcher,
            )
        controller.recoverAttempt()
        assertEquals(0, raw.openCalls)
        controller.start()
        assertEquals(1, owner.requests)
        // A closed core leaves the tile waiting for the user, whose Retry asks for an attempt.
        controller.recoverAttempt(TntmuxException.Closed(RetryClass.FATAL))
        assertEquals(listOf<Boolean?>(false), outcomes)
        controller.retry()
        assertEquals(2, owner.requests)
        assertEquals(0, raw.openCalls)
        // A host edit leaves it to choose its session again: no attempt or Retry reopens it.
        controller.updateHost(host().copy(address = "edited.example"))
        controller.recoverAttempt()
        controller.retry()
        assertEquals(2, owner.requests)
        assertEquals(listOf(false, false, false), outcomes)
        controller.closeRoute()
        val closedState = controller.state.value
        controller.recoveryWaiting(AutoRetry(nextAttemptAtMillis = 1_000))
        controller.recoverAttempt()
        assertEquals(closedState, controller.state.value)
        controller.close()
        controller.recoveryWaiting(AutoRetry(offline = true))
        controller.recoverAttempt()
        testScheduler.runCurrent()
        assertEquals(0, raw.openCalls)
    }

    @Test
    fun foregroundReadinessCannotBeBypassedAndExistingBindingCannotChangeGeneration() = runTest {
        val f = RecoveryFixture(this)
        val controller = f.open()
        controller.start() // even an early caller cannot connect before service readiness
        testScheduler.runCurrent()
        assertEquals(0, f.checks.size)
        f.ready()
        assertTrue(controller.state.value is TerminalUiState.Live)
        assertSame(controller, f.open())
        assertThrows(IllegalStateException::class.java) {
            f.owner.openSession(host(), 42u, targetIdentity.copy(serverStarted = 999u))
        }
        assertEquals(1, f.raw.openCalls)
        f.network.emit(NetworkHint.AVAILABLE)
        testScheduler.runCurrent()
        assertEquals("network hints must not reconnect a healthy entry", 1, f.checks.size)
        f.finish()
    }

    @Test
    fun closingOneEntryDuringHostCheckLeavesSiblingRecoveryOwnedAndIndependent() = runTest {
        val f = RecoveryFixture(this)
        f.checkGate = CompletableDeferred()
        val first = f.open()
        val sibling = f.open(id = 43u)
        f.ready()
        f.owner.close(WorkspaceKey(host().id, 42u))
        testScheduler.runCurrent()
        f.checkGate!!.complete(Unit)
        testScheduler.runCurrent()
        assertTrue(first.state.value is TerminalUiState.Closed)
        assertTrue(sibling.state.value is TerminalUiState.Live)
        assertEquals(1, f.checks.size)
        assertEquals(1, f.raw.openCalls)
        assertEquals(0, f.raw.suspendCalls)
        f.finish()
    }

    @Test
    fun closeFromInlineLivePublicationRejectsItsRecoveryCallback() = runTest {
        val f = RecoveryFixture(this)
        val first = f.open()
        val sibling = f.open(id = 43u)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            first.state.collect {
                if (it is TerminalUiState.Live) f.owner.close(WorkspaceKey(host().id, 42u))
            }
        }
        f.ready()
        assertTrue(first.state.value is TerminalUiState.Closed)
        assertTrue(sibling.state.value is TerminalUiState.Live)
        assertEquals(1, f.owner.state.value.sessions.size)
        f.finish()
    }

    @Test
    fun sessionOpenedDuringSiblingBackoffGetsImmediateAttemptNotItsFutureDeadline() = runTest {
        val f = RecoveryFixture(this)
        f.checkFailure = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
        val first = f.open()
        f.ready()
        f.checkFailure = null
        advanceTimeBy(250)
        val second = f.open(id = 43u)
        testScheduler.runCurrent()
        assertTrue(second.state.value is TerminalUiState.Live)
        assertFalse(first.state.value is TerminalUiState.Live)
        assertEquals(2, f.checks.size)
        advanceTimeBy(750)
        testScheduler.runCurrent()
        assertTrue(first.state.value is TerminalUiState.Live)
        assertEquals(3, f.checks.size)
        f.finish()
    }

    @Test
    fun offlinePausesPendingBackoffAndAvailableResumesButNeverRetriesAttention() = runTest {
        val f = RecoveryFixture(this)
        f.checkFailure = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
        val controller = f.open()
        f.ready()
        f.network.emit(NetworkHint.OFFLINE)
        testScheduler.runCurrent()
        advanceTimeBy(60_000)
        testScheduler.runCurrent()
        assertEquals(1, f.checks.size)
        f.checkFailure = TntmuxException.Auth(RetryClass.NEEDS_USER)
        f.network.emit(NetworkHint.AVAILABLE)
        testScheduler.runCurrent()
        assertEquals(2, f.checks.size)
        repeat(10) { f.network.emit(NetworkHint.AVAILABLE) }
        advanceTimeBy(60_000)
        testScheduler.runCurrent()
        assertEquals(2, f.checks.size)
        f.checkFailure = null
        controller.retry()
        testScheduler.runCurrent()
        assertTrue(controller.state.value is TerminalUiState.Live)
        f.finish()
    }

    @Test
    fun aRetryHandledAfterTheTileGoesLiveKeepsItsLease() = runTest {
        val f = RecoveryFixture(this)
        val controller = f.open()
        f.ready()
        val live = controller.state.value
        assertTrue(live is TerminalUiState.Live)
        val lease = f.raw.connections.single()
        // A Retry tapped on the failure the tile showed a moment before marks it pending again.
        controller.retry()
        advanceTimeBy(60_000)
        testScheduler.runCurrent()
        // The worker checks the host for it once, attaches nothing, and stops.
        assertEquals(2, f.checks.size)
        assertEquals(1, f.raw.openCalls)
        assertEquals(0, lease.detaches)
        assertSame(live, controller.state.value)
        f.finish()
        assertEquals(1, lease.detaches)
    }

    @Test
    fun cancellationFromCredentialCheckRetriesWithBackoffRatherThanSpinning() = runTest {
        val f = RecoveryFixture(this)
        f.checkFailure = kotlinx.coroutines.CancellationException("credential read cancelled")
        val controller = f.open()
        f.ready()
        assertTrue(controller.state.value is TerminalUiState.Failed)
        // Backing off, not spinning: checks at 0, 1, 3, 7, 15 and 31 s, then every 30 s.
        advanceTimeBy(999)
        testScheduler.runCurrent()
        assertEquals(1, f.checks.size)
        advanceTimeBy(600_000 - 999)
        testScheduler.runCurrent()
        assertEquals(24, f.checks.size)
        assertEquals(0, f.raw.openCalls)
        f.finish()
    }

    @Test
    fun hostEditStopsRecoveryUntilANewSelectionAndCannotReconnectTheOldAddress() = runTest {
        val f = RecoveryFixture(this)
        val controller = f.open()
        f.ready()
        controller.updateHost(host().copy(address = "replacement.example"))
        assertTrue(
            (controller.state.value as TerminalUiState.Reconnecting)
                .errorMessage!!
                .contains("Choose a session"),
        )
        controller.retry()
        f.network.emit(NetworkHint.AVAILABLE)
        advanceTimeBy(60_000)
        testScheduler.runCurrent()
        assertEquals(1, f.checks.size)
        f.finish()
    }

    @Test
    fun successfulReseedResetsBackoffAndMeasuresHostCheckThroughFreshLiveNotOutageTime() = runTest {
        val f = RecoveryFixture(this)
        val controller = f.open()
        f.ready()
        f.network.emit(NetworkHint.OFFLINE)
        testScheduler.runCurrent()
        f.raw.listeners.last().onClosed(CloseReason.TRANSPORT_LOST)
        testScheduler.runCurrent()
        advanceTimeBy(100_000)
        f.checkGate = CompletableDeferred()
        f.network.emit(NetworkHint.AVAILABLE)
        testScheduler.runCurrent()
        advanceTimeBy(125)
        f.checkGate!!.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(125L, controller.lastResumeDurationMillis)
        f.checkGate = null
        // Live 10 s after its recovery, the next loss is new: it retries at once.
        advanceTimeBy(10_000)
        f.checkFailure = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
        f.raw.listeners.last().onClosed(CloseReason.TRANSPORT_LOST)
        testScheduler.runCurrent()
        assertEquals(3, f.checks.size)
        advanceTimeBy(999)
        testScheduler.runCurrent()
        assertEquals(3, f.checks.size)
        advanceTimeBy(1)
        testScheduler.runCurrent()
        assertEquals(4, f.checks.size)
        f.finish()
    }

    @Test
    fun uncertainInflightAndQueuedInputAreNeverReplayedOnTheReplacement() = runTest {
        val f = RecoveryFixture(this)
        val controller = f.open()
        f.ready()
        val old = f.raw.connections.single()
        old.sendGate = CompletableDeferred()
        f.engines.single().keyboard("uncertain".encodeToByteArray())
        testScheduler.runCurrent()
        f.engines.single().keyboard("queued".encodeToByteArray())
        f.raw.listeners.last().onClosed(CloseReason.TRANSPORT_LOST)
        testScheduler.runCurrent()
        assertTrue(controller.state.value is TerminalUiState.Live)
        old.sendGate!!.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(listOf("uncertain"), old.inputs.map { it.second.decodeToString() })
        assertTrue(f.raw.connections.last().inputs.isEmpty())
        assertEquals(0, controller.retainedInputBytesForTesting)
        f.finish()
    }

    @Test
    fun transientInputResizeContinueAndSnapshotFailuresUseTheSameRecoveryPath() = runTest {
        for (operation in listOf("input", "resize", "continue", "snapshot")) {
            val f = RecoveryFixture(this)
            f.seed = { screen, id ->
                screen.copy(
                    sessionId = id,
                    identity = targetIdentity,
                    windows =
                        screen.windows.map { w ->
                            w.copy(panes = w.panes.map { it.copy(paused = true) })
                        },
                )
            }
            val controller = f.open()
            f.ready()
            val connection = f.raw.connections.single()
            val lost = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
            when (operation) {
                "input" -> {
                    connection.sendFailure = lost
                    f.engines.single().keyboard(byteArrayOf(1))
                }
                "resize" -> {
                    connection.sizeFailure = lost
                    controller.applySavedGridIntent(com.tntmux.core.model.TerminalGrid(90, 30))
                }
                "continue" -> {
                    connection.continueFailure = lost
                    controller.continuePane()
                }
                "snapshot" -> {
                    connection.snapshotFailure = lost
                    f.raw.listeners.last().onResyncRequired()
                }
            }
            advanceTimeBy(250)
            testScheduler.runCurrent()
            assertTrue(operation, controller.state.value is TerminalUiState.Live)
            assertEquals(operation, 2, f.raw.openCalls)
            assertEquals(1, connection.detaches)
            f.finish()
        }
    }

    @Test
    fun missingWindowDuringLiveResnapshotRequiresSelectionAndNeverPublishesOtherWindows() =
        runTest {
            val f = RecoveryFixture(this)
            val controller = f.open()
            f.ready()
            val connection = f.raw.connections.single()
            connection.snapshots.clear()
            connection.snapshots.add(
                snapshot()
                    .copy(
                        identity = targetIdentity,
                        windows = listOf(snapshot().windows.single().copy(id = 99u)),
                    ),
            )
            f.raw.listeners.single().onResyncRequired()
            testScheduler.runCurrent()
            // Its window gone, its session still there: it waits for the user, saying so.
            val gone = controller.state.value as TerminalUiState.Reconnecting
            assertEquals(
                "This tmux window no longer exists." to TargetLoss.WINDOW,
                gone.errorMessage to gone.gone,
            )
            assertEquals(1, f.engines.single().replaced.size)
            advanceTimeBy(60_000)
            testScheduler.runCurrent()
            assertEquals(1, f.raw.openCalls)
            f.finish()
        }

    @Test
    fun explicitRemoteExitOrDetachNeverTriggersAutomaticRecovery() = runTest {
        for (reason in listOf(CloseReason.REMOTE_EXIT, CloseReason.DETACHED)) {
            val f = RecoveryFixture(this)
            val controller = f.open()
            f.ready()
            f.raw.listeners.single().onClosed(reason)
            testScheduler.runCurrent()
            val closed = controller.state.value as TerminalUiState.Closed
            assertEquals(reason, closed.reason)
            assertEquals(7uL, closed.stale?.live?.paneId)
            f.network.emit(NetworkHint.AVAILABLE)
            advanceTimeBy(60_000)
            testScheduler.runCurrent()
            assertEquals(1, f.raw.openCalls)
            f.finish()
        }
    }

    // A closed tile's Retry shows its attempt at once, as a cold start does, though its host check
    // can wait up to
    // 30 minutes on a held Tailscale sign-in; taps while it waits add no check.
    @Test
    fun aClosedTilesRetryShowsItsAttemptAtOnceAndChecksOnce() = runTest {
        val f = RecoveryFixture(this)
        val controller = f.open()
        f.ready()
        f.raw.listeners.single().onClosed(CloseReason.REMOTE_EXIT)
        testScheduler.runCurrent()
        val closed = controller.state.value as TerminalUiState.Closed
        assertEquals(CloseReason.REMOTE_EXIT, closed.reason)
        assertEquals(7uL, closed.stale?.live?.paneId)
        f.checkGate = CompletableDeferred()
        advanceTimeBy(1_000) // past the cold open's second
        controller.retry()
        assertEquals(TerminalUiState.Attaching, controller.state.value)
        testScheduler.runCurrent()
        assertEquals(2, f.checks.size)
        repeat(5) { controller.retry() }
        advanceTimeBy(5_000)
        testScheduler.runCurrent()
        assertEquals(TerminalUiState.Attaching, controller.state.value)
        assertEquals(2, f.checks.size)
        f.checkGate!!.complete(Unit)
        testScheduler.runCurrent()
        assertTrue(controller.state.value is TerminalUiState.Live)
        assertEquals(2, f.raw.openCalls)
        f.finish()
    }

    @Test
    fun aClosedTilesRetryWithoutANetworkSaysSoThenAttemptsWhenItReturns() = runTest {
        val f = RecoveryFixture(this)
        val controller = f.open()
        f.ready()
        f.raw.listeners.single().onClosed(CloseReason.DETACHED)
        testScheduler.runCurrent()
        f.network.emit(NetworkHint.OFFLINE)
        testScheduler.runCurrent()
        advanceTimeBy(1_000)
        controller.retry()
        assertEquals(
            TerminalUiState.Failed("No network.", AutoRetry(offline = true)),
            controller.state.value,
        )
        testScheduler.runCurrent()
        assertEquals(1, f.checks.size)
        f.network.emit(NetworkHint.AVAILABLE)
        testScheduler.runCurrent()
        assertTrue(controller.state.value is TerminalUiState.Live)
        assertEquals(2, f.checks.size)
        f.finish()
    }

    // Another tile's check holding the host's worker (a held sign-in) doesn't hide a Retry: it
    // shows at once, then both attach.
    @Test
    fun aRetryWhileASiblingsCheckIsHeldShowsAtOnceThenBothAttach() = runTest {
        val f = RecoveryFixture(this)
        val closed = f.open()
        val sibling = f.open(id = 43u)
        f.ready()
        f.raw.listeners[0].onClosed(CloseReason.REMOTE_EXIT)
        testScheduler.runCurrent()
        val closedState = closed.state.value as TerminalUiState.Closed
        assertEquals(CloseReason.REMOTE_EXIT, closedState.reason)
        assertEquals(7uL, closedState.stale?.live?.paneId)
        f.checkGate = CompletableDeferred()
        f.raw.listeners[1].onClosed(CloseReason.TRANSPORT_LOST)
        testScheduler.runCurrent()
        val checks = f.checks.size
        advanceTimeBy(1_000)
        closed.retry()
        assertEquals(TerminalUiState.Attaching, closed.state.value)
        testScheduler.runCurrent()
        assertEquals(checks, f.checks.size)
        f.checkGate!!.complete(Unit)
        testScheduler.runCurrent()
        assertTrue(sibling.state.value is TerminalUiState.Live)
        assertTrue(closed.state.value is TerminalUiState.Live)
        f.finish()
    }

    // A Retry within a second of the last expedited attempt waits for that second's end instead of
    // being dropped: one that
    // failed fast and waits for the user gets its Retry, still at most one expedited attempt a
    // second.
    @Test
    fun aRetryWithinASecondOfAFastFailureIsDeferredNotDropped() = runTest {
        val f = RecoveryFixture(this)
        val controller = f.open()
        f.checkFailure = TntmuxException.Auth(RetryClass.NEEDS_USER)
        f.ready() // t = 0: the cold open's attempt
        assertEquals(1, f.checks.size)
        assertNull((controller.state.value as TerminalUiState.Failed).retry)
        advanceTimeBy(200)
        controller.retry()
        assertEquals(
            AutoRetry(nextAttemptAtMillis = 1_000),
            (controller.state.value as TerminalUiState.Failed).retry,
        )
        testScheduler.runCurrent()
        assertEquals(1, f.checks.size)
        advanceTimeBy(800)
        testScheduler.runCurrent()
        assertEquals(2, f.checks.size) // t = 1 s, failing fast again
        // That attempt was its second's: a Retry 100 ms later waits for the next second.
        advanceTimeBy(100)
        controller.retry()
        testScheduler.runCurrent()
        advanceTimeBy(899)
        testScheduler.runCurrent()
        assertEquals(2, f.checks.size)
        advanceTimeBy(1)
        testScheduler.runCurrent()
        assertEquals(3, f.checks.size) // t = 2 s
        // One the workspace retries by itself, whose backoff runs past the second, is brought
        // forward to the second's end.
        f.checkFailure = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
        advanceTimeBy(1_000)
        controller.retry()
        testScheduler.runCurrent()
        assertEquals(4, f.checks.size) // t = 3 s, then its backoff: 1 s
        advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertEquals(5, f.checks.size) // t = 4 s, then 2 s
        advanceTimeBy(500)
        controller.retry()
        testScheduler.runCurrent()
        assertEquals(6, f.checks.size) // t = 4.5 s, then 4 s: due at 8.5 s
        advanceTimeBy(200)
        controller.retry()
        assertEquals(
            AutoRetry(nextAttemptAtMillis = 5_500),
            (controller.state.value as TerminalUiState.Failed).retry,
        )
        advanceTimeBy(799)
        testScheduler.runCurrent()
        assertEquals(6, f.checks.size)
        f.checkFailure = null
        advanceTimeBy(1)
        testScheduler.runCurrent()
        assertEquals(7, f.checks.size) // t = 5.5 s
        assertTrue(controller.state.value is TerminalUiState.Live)
        f.finish()
    }

    @Test
    fun backoffIsImmediateThenCappedWithBoundedJitterAndNoExpiry() {
        for (random in listOf(-1.0, 0.0, 0.5, 1.0, 2.0)) {
            val policy = RecoveryPolicy { random }
            assertEquals(0L, policy.delayMillis(0))
            assertEquals(0L, policy.delayMillis(-1))
            for (failures in 1..100) {
                val cap =
                    listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L)[
                        (failures - 1).coerceAtMost(5)]
                val expected = (cap * (0.5 + random.coerceIn(0.0, 1.0) * 0.5)).toLong()
                assertEquals(expected, policy.delayMillis(failures))
            }
        }
    }

    @Test
    fun initialOfflineOpenWaitsThenRecoversWithoutPublicInternetValidation() = runTest {
        val f = RecoveryFixture(this, NetworkHint.OFFLINE)
        val controller = f.open()
        f.ready()
        assertEquals(0, f.checks.size)
        assertEquals(0, f.raw.openCalls)
        assertEquals(
            TerminalUiState.Failed("No network.", AutoRetry(offline = true)),
            controller.state.value,
        )
        advanceTimeBy(600_000)
        testScheduler.runCurrent()
        assertEquals(0, f.checks.size)
        f.network.emit(NetworkHint.AVAILABLE)
        testScheduler.runCurrent()
        assertTrue(controller.state.value is TerminalUiState.Live)
        assertEquals(1, f.checks.size)
        assertEquals(1, f.raw.openCalls)
        f.finish()
        assertEquals(1, f.network.closed)
    }

    @Test
    fun unknownNetworkUsesTimersAndKeepsRetryingBeyondFiveMinutes() = runTest {
        val f = RecoveryFixture(this)
        f.checkFailure = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
        val controller = f.open()
        f.ready()
        assertEquals(1, f.checks.size)
        var elapsed = 0L
        repeat(40) { index ->
            val delay =
                listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L)[index.coerceAtMost(5)]
            advanceTimeBy(delay - 1)
            testScheduler.runCurrent()
            assertEquals(index + 1, f.checks.size)
            advanceTimeBy(1)
            testScheduler.runCurrent()
            assertEquals(index + 2, f.checks.size)
            elapsed += delay
        }
        assertTrue(elapsed > 300_000)
        assertEquals(0, f.raw.openCalls)
        f.checkFailure = null
        advanceTimeBy(30_000)
        testScheduler.runCurrent()
        assertTrue(controller.state.value is TerminalUiState.Live)
        f.finish()
    }

    @Test
    fun failedHostAttemptIsSharedAcrossWaitingSessionsAndOtherHostsProgress() = runTest {
        val f = RecoveryFixture(this)
        f.checkFailure = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
        f.failedAddress = host().address
        val first = f.open()
        val second = f.open(id = 43u)
        val elsewhere = f.open(host().copy(id = "other", address = "other.example"))
        f.ready()
        assertEquals(2, f.checks.size)
        assertEquals(1, f.checks.count { it.address == host().address })
        assertEquals(1, f.raw.openCalls)
        assertTrue(elsewhere.state.value is TerminalUiState.Live)
        assertFalse(first.state.value is TerminalUiState.Live)
        assertFalse(second.state.value is TerminalUiState.Live)
        f.checkFailure = null
        advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertEquals(3, f.checks.size)
        assertEquals(3, f.raw.openCalls)
        assertTrue(first.state.value is TerminalUiState.Live)
        assertTrue(second.state.value is TerminalUiState.Live)
        f.finish()
    }

    @Test
    fun manualAndNetworkStormsExpediteOneOwnedRetryAndNeverParallelizeAnAttempt() = runTest {
        val f = RecoveryFixture(this)
        val controller = f.open()
        f.checkFailure = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
        f.ready()
        repeat(50) {
            controller.retry()
            f.network.emit(NetworkHint.AVAILABLE)
        }
        testScheduler.runCurrent()
        assertEquals(1, f.checks.size) // initial Open owns the one-second expedite window
        advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertEquals(2, f.checks.size)
        f.checkGate = CompletableDeferred()
        controller.retry()
        testScheduler.runCurrent()
        assertEquals(3, f.checks.size)
        repeat(100) {
            controller.retry()
            f.network.emit(NetworkHint.AVAILABLE)
        }
        testScheduler.runCurrent()
        assertEquals(3, f.checks.size)
        f.checkFailure = null
        f.checkGate!!.complete(Unit)
        testScheduler.runCurrent()
        assertTrue(controller.state.value is TerminalUiState.Live)
        assertEquals(1, f.raw.openCalls)
        f.finish()
    }

    // Tiles never attach until they're visible: a cold open in the foreground attaches only the
    // tiles shown, and a
    // hidden page's tile once it shows, as a background restart already did.
    @Test
    fun aForegroundOpenAttachesOnlyTheTilesItShows() = runTest {
        val f = RecoveryFixture(this)
        val shown = f.open()
        val hidden = f.open(id = 43u, presented = false)
        f.ready()
        advanceTimeBy(60_000)
        testScheduler.runCurrent()
        assertTrue(shown.state.value is TerminalUiState.Live)
        assertEquals("the hidden tile attached before it showed", 1, f.raw.openCalls)
        assertFalse(hidden.state.value is TerminalUiState.Live)
        f.show(hidden)
        testScheduler.runCurrent()
        assertTrue(hidden.state.value is TerminalUiState.Live)
        assertEquals(2, f.raw.openCalls)
        f.finish()
    }

    // Keep the ratcheted identity; the battery policy now defers its recovery until reveal.
    @Test
    fun liveLossRetainsStaleFrameBlocksInputAndReseedsInBackgroundWithoutSuspendingSibling() =
        runTest {
            val f = RecoveryFixture(this)
            val first = f.open()
            val sibling = f.open(id = 43u)
            f.ready()
            f.owner.uiBackgrounded()
            val engine = f.engines.first()
            f.network.emit(NetworkHint.OFFLINE)
            testScheduler.runCurrent()
            f.raw.listeners.first().onClosed(CloseReason.TRANSPORT_LOST)
            testScheduler.runCurrent()
            assertTrue(first.state.value is TerminalUiState.Reconnecting)
            assertEquals(0, engine.clearCalls)
            assertEquals(PasteRequestResult.NOT_LIVE, first.pasteFromClipboard { "uncertain" })
            engine.onInput("do not replay".encodeToByteArray())
            testScheduler.runCurrent()
            assertEquals(0, first.retainedInputBytesForTesting)
            assertTrue(sibling.state.value is TerminalUiState.Live)
            assertEquals(0, f.raw.suspendCalls)
            val checksBeforeReveal = f.checks.size
            val opensBeforeReveal = f.raw.openCalls
            f.network.emit(NetworkHint.AVAILABLE)
            testScheduler.runCurrent()
            repeat(20) {
                first.retry()
                f.network.emit(NetworkHint.AVAILABLE)
            }
            advanceTimeBy(3_600_000)
            testScheduler.runCurrent()
            assertTrue(first.state.value is TerminalUiState.Reconnecting)
            assertEquals(
                "a hidden retry must not perform host/network checks",
                checksBeforeReveal,
                f.checks.size,
            )
            assertEquals(
                "a simulated background hour must not reopen SSH",
                opensBeforeReveal,
                f.raw.openCalls,
            )
            f.seed = { screen, id ->
                screen.copy(
                    sessionId = id,
                    identity = targetIdentity,
                    windows =
                        screen.windows.map { window ->
                            window.copy(
                                panes =
                                    window.panes.map {
                                        it.copy(
                                            seedRows = listOf("fresh resumed".encodeToByteArray()),
                                        )
                                    },
                            )
                        },
                )
            }
            f.owner.uiForegrounded()
            testScheduler.runCurrent()
            assertTrue(first.state.value is TerminalUiState.Live)
            assertSame(first, f.owner.controller(WorkspaceKey(host().id, 42u)))
            assertEquals(42uL, first.sessionId)
            assertEquals(7uL, (first.state.value as TerminalUiState.Live).paneId)
            assertEquals(checksBeforeReveal + 1, f.checks.size)
            assertEquals("fresh resumed", engine.replaced.last().seedRows.single().decodeToString())
            assertEquals(3, f.raw.openCalls)
            assertTrue(f.raw.connections.all { it.inputs.isEmpty() && it.pastes.isEmpty() })
            assertEquals(1, f.raw.connections.first().detaches)
            f.finish()
        }

    // Failures needing user action or an operation change do not retry automatically.
    @Test
    fun terminalFailuresNeverRetryAutomaticallyAndExplicitRetryIsSerialized() = runTest {
        val failures =
            listOf(
                TntmuxException.Auth(RetryClass.NEEDS_USER),
                TntmuxException.CheckReauth("https://login", RetryClass.NEEDS_USER),
                TntmuxException.PinStore(RetryClass.NEEDS_USER),
                TntmuxException.TmuxMissing(RetryClass.NEEDS_USER),
                TntmuxException.TmuxTooOld("3.1", RetryClass.NEEDS_USER),
                TntmuxException.InvalidArgument(
                    InvalidArgumentReason.INPUT_TOO_LARGE,
                    RetryClass.FATAL,
                ),
                TntmuxException.TargetChanged(RetryClass.NEEDS_USER),
                TntmuxException.SessionNotFound("gone", RetryClass.NEEDS_USER),
                TntmuxException.HostKeySource(RetryClass.NEEDS_USER),
                TntmuxException.Closed(RetryClass.FATAL),
                TntmuxException.HostKeyUnknown(
                    HostKeyFirstContact("host", 22u, "ssh-ed25519", "SHA256:x", "key", emptyList()),
                    RetryClass.NEEDS_USER,
                ),
                TntmuxException.HostKeyMismatch(
                    "host",
                    22u,
                    "ssh-ed25519",
                    listOf("old"),
                    "new",
                    RetryClass.NEEDS_USER,
                ),
                TntmuxException.HostKeyRevoked(
                    "host",
                    22u,
                    "ssh-ed25519",
                    "revoked",
                    RetryClass.NEEDS_USER,
                ),
            )
        for (failure in failures) {
            val f = RecoveryFixture(this)
            f.checkFailure = failure
            val controller = f.open()
            f.ready()
            advanceTimeBy(600_000)
            testScheduler.runCurrent()
            assertEquals(failure.javaClass.name, 1, f.checks.size)
            assertEquals(0, f.raw.openCalls)
            if (failure is TntmuxException.HostKeyUnknown)
                assertTrue(controller.state.value is TerminalUiState.TrustPrompt)
            else if (
                failure is TntmuxException.HostKeyMismatch ||
                    failure is TntmuxException.HostKeyRevoked
            )
                assertTrue(controller.state.value is TerminalUiState.HardFail)
            else assertTrue(controller.state.value is TerminalUiState.Failed)
            f.finish()
        }
    }

    @Test
    fun failuresThatNeedNoUserRetryWithBackoffOnlyWhileTheTileIsShown() = runTest {
        // Transient failures retry, at 0, 1, 3, 7, 15 and 31 s, then every 30 s, while its
        // tile is shown and the app in front, however long it takes.
        for (failure in
            listOf(
                TntmuxException.Connect(RetryClass.TRANSIENT),
                TntmuxException.Timeout(TimeoutOperation.REQUEST_DEADLINE, RetryClass.TRANSIENT),
                TntmuxException.Protocol(RetryClass.TRANSIENT),
                TntmuxException.Internal(RetryClass.TRANSIENT),
                HostCheckFailed(255),
                HostCheckFailed(null),
            )) {
            val f = RecoveryFixture(this)
            f.checkFailure = failure
            val controller = f.open()
            f.ready()
            assertTrue(controller.state.value is TerminalUiState.Failed)
            advanceTimeBy(600_000)
            testScheduler.runCurrent()
            assertEquals(failure.javaClass.name, 24, f.checks.size)
            // In the background, and with the tile hidden, nothing is attempted however long it
            // waits.
            f.owner.uiBackgrounded()
            testScheduler.runCurrent()
            advanceTimeBy(3_600_000)
            testScheduler.runCurrent()
            assertEquals(24, f.checks.size)
            f.hide(controller)
            f.owner.uiForegrounded()
            testScheduler.runCurrent()
            advanceTimeBy(3_600_000)
            testScheduler.runCurrent()
            assertEquals(24, f.checks.size)
            // Shown again, it resumes: the host answers, and the tile goes Live without a tap.
            f.checkFailure = null
            f.show(controller)
            testScheduler.runCurrent()
            advanceTimeBy(30_000)
            testScheduler.runCurrent()
            assertTrue(controller.state.value is TerminalUiState.Live)
            assertEquals(1, f.raw.openCalls)
            f.finish()
        }
        // An open that fails the same way backs off just as a host check does.
        val f = RecoveryFixture(this)
        repeat(3) {
            f.raw.openFailures.add(TntmuxException.RetryableTransport(RetryClass.TRANSIENT))
        }
        val controller = f.open()
        f.ready()
        advanceTimeBy(999)
        testScheduler.runCurrent()
        assertEquals(1, f.raw.openCalls)
        advanceTimeBy(1)
        testScheduler.runCurrent()
        assertEquals(2, f.raw.openCalls)
        advanceTimeBy(2_000)
        testScheduler.runCurrent()
        assertEquals(3, f.raw.openCalls)
        advanceTimeBy(4_000)
        testScheduler.runCurrent()
        assertEquals(4, f.raw.openCalls)
        assertTrue(controller.state.value is TerminalUiState.Live)
        f.finish()
    }

    @Test
    fun aRetryingTileShowsItsOwnNextAttemptConnectingAndNoNetworkWithItsCauseKept() = runTest {
        val f = RecoveryFixture(this)
        f.checkFailure = TntmuxException.Connect(RetryClass.TRANSIENT)
        val controller = f.open()
        f.ready()
        // Its cause, and its next attempt by the workspace's clock: 1 s after the first failure.
        assertEquals(
            TerminalUiState.Failed(UNREACHABLE, AutoRetry(nextAttemptAtMillis = 1_000)),
            controller.state.value,
        )
        // (The clock its countdown reads.)
        assertEquals(0L, f.owner.monotonicNow())
        // Attempting: the host check runs first, and may take long with no connect timeout.
        f.checkGate = CompletableDeferred()
        advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertEquals(1_000L, f.owner.monotonicNow())
        assertEquals(AutoRetry(), (controller.state.value as TerminalUiState.Failed).retry)
        f.checkGate!!.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(
            AutoRetry(nextAttemptAtMillis = 3_000),
            (controller.state.value as TerminalUiState.Failed).retry,
        )
        // No network: it says so, keeps its cause, and counts down again once the network is back.
        f.network.emit(NetworkHint.OFFLINE)
        testScheduler.runCurrent()
        assertEquals(
            TerminalUiState.Failed(UNREACHABLE, AutoRetry(offline = true)),
            controller.state.value,
        )
        f.network.emit(NetworkHint.AVAILABLE)
        testScheduler.runCurrent()
        assertEquals(UNREACHABLE, (controller.state.value as TerminalUiState.Failed).message)
        assertNotEquals(true, (controller.state.value as TerminalUiState.Failed).retry?.offline)
        // A failure that needs the user carries no retry.
        f.checkFailure = TntmuxException.Auth(RetryClass.NEEDS_USER)
        advanceTimeBy(30_000)
        testScheduler.runCurrent()
        assertEquals(TerminalUiState.Failed("SSH authentication failed."), controller.state.value)
        f.finish()
    }

    @Test
    fun aTileThatFailsRightAfterReattachingKeepsBackingOffUntilItStaysLive() = runTest {
        val f = RecoveryFixture(this)
        val controller = f.open()
        f.ready()
        assertEquals(1, f.checks.size)
        // A first loss after a clean attach retries at once.
        f.raw.listeners.last().onClosed(CloseReason.TRANSPORT_LOST)
        testScheduler.runCurrent()
        assertEquals(2, f.checks.size)
        assertTrue(controller.state.value is TerminalUiState.Live)
        // A reseed after that recovery doesn't restart its settle time.
        f.raw.listeners.last().onResyncRequired()
        testScheduler.runCurrent()
        assertTrue(controller.state.value is TerminalUiState.Live)
        // Lost again right after that recovery: a relapse waits 1 s, the next 2 s.
        f.raw.listeners.last().onClosed(CloseReason.TRANSPORT_LOST)
        testScheduler.runCurrent()
        assertEquals(2, f.checks.size)
        // Its cause, while it waits: a Tailscale SSH host's says what this phone needs.
        assertEquals(
            "The host connection was lost. Tailscale must be on and signed in on this phone.",
            (controller.state.value as TerminalUiState.Reconnecting).errorMessage,
        )
        advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertEquals(3, f.checks.size)
        assertTrue(controller.state.value is TerminalUiState.Live)
        f.raw.listeners.last().onClosed(CloseReason.TRANSPORT_LOST)
        testScheduler.runCurrent()
        advanceTimeBy(1_999)
        testScheduler.runCurrent()
        assertEquals(3, f.checks.size)
        advanceTimeBy(1)
        testScheduler.runCurrent()
        assertEquals(4, f.checks.size)
        // Live 10 s after its recovery, the next loss is new again, though a reseed came between.
        advanceTimeBy(9_000)
        f.raw.listeners.last().onResyncRequired()
        testScheduler.runCurrent()
        advanceTimeBy(1_000)
        f.raw.listeners.last().onClosed(CloseReason.TRANSPORT_LOST)
        testScheduler.runCurrent()
        assertEquals(5, f.checks.size)
        assertTrue(controller.state.value is TerminalUiState.Live)
        f.finish()
    }

    @Test
    fun aRetryAfterAFailureOnlyTheUserCouldFixBacksOffFromTheStartAgain() = runTest {
        val f = RecoveryFixture(this)
        f.checkFailure = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
        val controller = f.open()
        f.ready()
        advanceTimeBy(7_000)
        testScheduler.runCurrent()
        assertEquals(4, f.checks.size) // at 0, 1, 3, and 7 s
        f.checkFailure = TntmuxException.Auth(RetryClass.NEEDS_USER)
        advanceTimeBy(8_000)
        testScheduler.runCurrent()
        assertEquals(5, f.checks.size)
        // The user fixes the sign-in while the host is still unreachable: the backoff starts again
        // at 1 s, not 16 s.
        f.checkFailure = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
        controller.retry()
        testScheduler.runCurrent()
        assertEquals(6, f.checks.size)
        advanceTimeBy(999)
        testScheduler.runCurrent()
        assertEquals(6, f.checks.size)
        advanceTimeBy(1)
        testScheduler.runCurrent()
        assertEquals(7, f.checks.size)
        f.finish()
    }

    @Test
    fun attachedSeedRejectsChangedMissingAndWrongSessionIdentityBeforePublishingPixels() = runTest {
        for (seed in
            listOf(
                snapshot().copy(identity = null),
                snapshot().copy(identity = targetIdentity.copy(serverPid = 999u)),
                snapshot().copy(identity = targetIdentity.copy(serverStarted = 999u)),
                snapshot().copy(identity = targetIdentity.copy(sessionCreated = 999u)),
                snapshot().copy(identity = targetIdentity, sessionId = 99u),
            )) {
            val f = RecoveryFixture(this)
            f.seed = { _, _ -> seed }
            val controller = f.open()
            f.ready()
            // Another generation under its ids is a gone session to the user.
            assertEquals(
                TerminalUiState.Failed(
                    "This tmux session no longer exists.",
                    gone = TargetLoss.SESSION,
                ),
                controller.state.value,
            )
            assertTrue(f.engines.single().replaced.isEmpty())
            assertEquals(1, f.raw.connections.single().detaches)
            advanceTimeBy(60_000)
            testScheduler.runCurrent()
            assertEquals(1, f.checks.size)
            f.finish()
        }
    }

    @Test
    fun recoveryKeepsWindowAndPaneAcrossRenameAndActiveWindowChanges() = runTest {
        val f = RecoveryFixture(this)
        val controller = f.open()
        f.ready()
        val original = snapshot().windows.single()
        f.seed = { screen, id ->
            screen.copy(
                sessionId = id,
                identity = targetIdentity,
                sessionName = "renamed",
                windows =
                    listOf(
                        original.copy(id = 99u, active = true),
                        original.copy(
                            active = false,
                            panes =
                                listOf(
                                    original.panes.single().copy(id = 1u),
                                    original.panes.single(),
                                ),
                        ),
                    ),
            )
        }
        f.raw.listeners.first().onClosed(CloseReason.TRANSPORT_LOST)
        testScheduler.runCurrent()
        val live = controller.state.value as TerminalUiState.Live
        assertEquals("renamed", live.sessionName)
        assertEquals(7uL, live.paneId)
        assertEquals(7uL, f.engines.single().replaced.last().id)
        f.finish()
    }

    @Test
    fun missingPaneFallsBackInsideSameWindowButMissingWindowStopsRecovery() = runTest {
        val f = RecoveryFixture(this)
        val controller = f.open()
        f.ready()
        val original = snapshot().windows.single()
        f.seed = { screen, id ->
            screen.copy(
                sessionId = id,
                identity = targetIdentity,
                windows =
                    listOf(original.copy(panes = listOf(original.panes.single().copy(id = 8u)))),
            )
        }
        f.raw.listeners.last().onClosed(CloseReason.TRANSPORT_LOST)
        testScheduler.runCurrent()
        assertEquals(8uL, (controller.state.value as TerminalUiState.Live).paneId)
        f.seed = { screen, id ->
            screen.copy(
                sessionId = id,
                identity = targetIdentity,
                windows = listOf(original.copy(id = 99u)),
            )
        }
        // Lost right after its recovery, it waits out a relapse's 1 s first.
        f.raw.listeners.last().onClosed(CloseReason.TRANSPORT_LOST)
        testScheduler.runCurrent()
        advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertTrue(controller.state.value is TerminalUiState.Reconnecting)
        assertEquals(
            TargetLoss.WINDOW,
            (controller.state.value as TerminalUiState.Reconnecting).gone,
        )
        advanceTimeBy(60_000)
        testScheduler.runCurrent()
        assertEquals(3, f.raw.openCalls)
        f.finish()
    }

    @Test
    fun exitInvalidatesNetworkAndTimersBeforeDrainAndNewWorkspaceOwnsFreshObserver() = runTest {
        val f = RecoveryFixture(this)
        f.checkFailure = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
        f.open()
        f.ready()
        val late = f.network.callback!!
        f.finish()
        late(NetworkHint.AVAILABLE)
        advanceTimeBy(600_000)
        testScheduler.runCurrent()
        assertEquals(1, f.checks.size)
        assertEquals(WorkspacePhase.IDLE, f.owner.state.value.phase)
        assertEquals(1, f.network.closed)
        f.checkFailure = null
        val next = f.open()
        f.ready()
        late(NetworkHint.OFFLINE)
        testScheduler.runCurrent()
        assertTrue(next.state.value is TerminalUiState.Live)
        assertEquals(2, f.network.observed)
        f.finish()
    }

    @Test
    fun exitWaitsForActualNoncancellableHostCheckThenClosesAnyLatePoolEntry() = runTest {
        val f = RecoveryFixture(this)
        f.checkGate = CompletableDeferred()
        f.open()
        f.ready()
        val exit = f.owner.disconnectAll()
        testScheduler.runCurrent()
        assertFalse(exit.isCompleted)
        advanceTimeBy(6_000)
        testScheduler.runCurrent()
        assertTrue(exit.isCompleted)
        assertEquals(WorkspacePhase.FAILED, f.owner.state.value.phase)
        f.owner.disconnectAll()
        testScheduler.runCurrent()
        assertEquals(1, f.raw.suspendCalls)
        f.checkGate!!.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(WorkspacePhase.IDLE, f.owner.state.value.phase)
        assertEquals(0, f.raw.openCalls)
        assertEquals(2, f.raw.suspendCalls)
    }

    @Test
    fun exitAndCloseDuringOpenOrSeedNeverPublishLateReplacementOrAffectSibling() = runTest {
        for (duringSeed in listOf(false, true)) for (exit in listOf(false, true)) {
            val f = RecoveryFixture(this)
            val gate = CompletableDeferred<Unit>()
            if (duringSeed)
                f.raw.onOpen = { _, connection -> connection.apply { snapshotGate = gate } }
            else f.raw.openGate = gate
            val controller = f.open()
            f.ready()
            if (exit) f.owner.disconnectAll() else f.owner.close(WorkspaceKey(host().id, 42u))
            testScheduler.runCurrent()
            assertEquals(WorkspacePhase.STOPPING, f.owner.state.value.phase)
            gate.complete(Unit)
            testScheduler.runCurrent()
            assertEquals(WorkspacePhase.IDLE, f.owner.state.value.phase)
            assertTrue(controller.state.value is TerminalUiState.Closed)
            assertTrue(f.engines.single().replaced.isEmpty())
            assertEquals(1, f.raw.connections.single().detaches)
            assertEquals(2, f.raw.suspendCalls)
        }
    }

    @Test
    fun fastAndSkippedSiblingsReleaseInFlightWhileSlowSiblingRecovers() = runTest {
        val f = RecoveryFixture(this)
        val slow = f.open(id = 42u)
        val hidden = f.open(id = 43u)
        val fast = f.open(id = 44u)
        f.ready()
        assertTrue(slow.state.value is TerminalUiState.Live)
        assertTrue(hidden.state.value is TerminalUiState.Live)
        assertTrue(fast.state.value is TerminalUiState.Live)

        val checkGate = CompletableDeferred<Unit>()
        f.checkGate = checkGate
        val slowOpenGate = CompletableDeferred<Unit>()
        f.raw.onOpen = { _, connection ->
            connection.apply {
                if (snapshots.first().sessionId == 42uL) snapshotGate = slowOpenGate
            }
        }
        // Disconnect all three tiles so they enter the shared host check together.
        f.raw.listeners.toList().forEach { it.onClosed(CloseReason.TRANSPORT_LOST) }
        runCurrent()
        assertEquals(2, f.checks.size)
        assertEquals(
            AutoRetry(),
            (hidden.state.value as TerminalUiState.Reconnecting).retry,
        )

        // Hide tile 43 past its hidden grace during checkHost so it is skipped when checkHost
        // finishes.
        f.hide(hidden)
        advanceTimeBy(OutputVisibility.HIDDEN_GRACE_MILLIS)
        runCurrent()
        assertFalse(hidden.wantsOutput)
        checkGate.complete(Unit)
        runCurrent()

        // Tile 42 is still blocked in its slow open; tile 44 already finished and went Live.
        assertTrue(slow.state.value is TerminalUiState.Reconnecting)
        assertTrue(fast.state.value is TerminalUiState.Live)

        // Skipped tile 43 must clear inFlight immediately when skipped after checkHost so a manual
        // Retry (even while network is offline and tile 42 is still blocked) is not dropped.
        f.network.emit(NetworkHint.OFFLINE)
        runCurrent()
        f.show(hidden)
        hidden.retry()
        runCurrent()
        assertEquals(
            "Manual Retry on a skipped tile must not be dropped while a sibling is slow",
            AutoRetry(offline = true),
            (hidden.state.value as TerminalUiState.Reconnecting).retry,
        )
        f.network.emit(NetworkHint.AVAILABLE)
        runCurrent()

        // Fast tile 44 disconnects again while tile 42 is still blocked and network is offline:
        // manual Retry must register immediately (updating to offline=true) rather than being
        // dropped by a stale inFlight flag.
        f.network.emit(NetworkHint.OFFLINE)
        runCurrent()
        val fastListener = f.raw.listeners.last()
        fastListener.onClosed(CloseReason.TRANSPORT_LOST)
        runCurrent()
        assertEquals(
            AutoRetry(),
            (fast.state.value as TerminalUiState.Reconnecting).retry,
        )
        fast.retry()
        runCurrent()
        assertEquals(
            "Manual Retry on fast sibling must not be dropped while slow sibling is attaching",
            AutoRetry(offline = true),
            (fast.state.value as TerminalUiState.Reconnecting).retry,
        )
        f.network.emit(NetworkHint.AVAILABLE)
        runCurrent()

        slowOpenGate.complete(Unit)
        runCurrent()
        assertTrue(slow.state.value is TerminalUiState.Live)
        assertTrue(hidden.state.value is TerminalUiState.Live)
        assertTrue(fast.state.value is TerminalUiState.Live)
        f.finish()
    }

    @Test
    fun siblingBecomingDueDuringHostCheckJoinsWaveAndDormantTileGetsNoCountdown() = runTest {
        val f = RecoveryFixture(this)
        val active = f.open(id = 42u)
        val dormant = f.open(id = 43u)
        f.ready()
        assertTrue(active.state.value is TerminalUiState.Live)
        assertTrue(dormant.state.value is TerminalUiState.Live)

        // Hide tile 43 past its hidden grace so it is dormant during tile 42's backoff wait.
        f.hide(dormant)
        advanceTimeBy(OutputVisibility.HIDDEN_GRACE_MILLIS)
        runCurrent()
        assertFalse(dormant.wantsOutput)
        f.checkFailure = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
        f.raw.listeners[0].onClosed(CloseReason.TRANSPORT_LOST)
        f.raw.listeners[1].onClosed(CloseReason.TRANSPORT_LOST)
        runCurrent()
        val dormantRetry = (dormant.state.value as TerminalUiState.Reconnecting).retry
        assertNull(
            "Dormant tile must not be stamped with a retry countdown",
            dormantRetry?.nextAttemptAtMillis,
        )

        // Let active recover cleanly first, then test a sibling becoming due during checkHost.
        f.checkFailure = null
        advanceTimeBy(1_000)
        runCurrent()
        assertTrue(active.state.value is TerminalUiState.Live)
        f.show(dormant)
        runCurrent()
        assertTrue(dormant.state.value is TerminalUiState.Live)

        // Let both tiles settle past LIVE_SETTLED_MILLIS so the next disconnect retries
        // immediately.
        advanceTimeBy(10_000)
        runCurrent()
        val checksBefore = f.checks.size
        val checkGate = CompletableDeferred<Unit>()
        f.checkGate = checkGate
        // Active disconnects first and enters checkHost.
        f.raw.listeners[f.raw.listeners.size - 2].onClosed(CloseReason.TRANSPORT_LOST)
        runCurrent()
        assertEquals(checksBefore + 1, f.checks.size)
        // Dormant (now visible) disconnects while checkHost is still running; its first retry is
        // due immediately and should ride the same successful checkHost wave.
        f.raw.listeners.last().onClosed(CloseReason.TRANSPORT_LOST)
        runCurrent()
        checkGate.complete(Unit)
        runCurrent()
        assertTrue(active.state.value is TerminalUiState.Live)
        assertTrue(dormant.state.value is TerminalUiState.Live)
        assertEquals(
            "Sibling becoming due during checkHost must share the same checkHost wave",
            checksBefore + 1,
            f.checks.size,
        )
        f.finish()
    }

    @Test
    fun retryingClosedTileWithStaleBuffersClearsRetainedEnginesImmediately() = runTest {
        val f = RecoveryFixture(this)
        val controller = f.open()
        f.ready()
        assertTrue(controller.state.value is TerminalUiState.Live)
        val engine = f.engines.first()
        assertEquals(0, engine.clearCalls)

        // Detach from Live retains stale buffers behind Closed(stale != null).
        f.raw.listeners.last().onClosed(CloseReason.DETACHED)
        runCurrent()
        val closed = controller.state.value as TerminalUiState.Closed
        assertNotNull(closed.stale)
        assertEquals(0, engine.clearCalls)

        // Retrying online clears retained engines as soon as it transitions into Attaching,
        // before the new attach finishes.
        val gate = CompletableDeferred<Unit>()
        f.checkGate = gate
        controller.retry()
        runCurrent()
        assertEquals(TerminalUiState.Attaching, controller.state.value)
        assertEquals(
            "Retrying Closed(stale) online must clear retained engines immediately",
            1,
            engine.clearCalls,
        )
        gate.complete(Unit)
        runCurrent()
        assertTrue(controller.state.value is TerminalUiState.Live)

        // Detach again, go offline, and retry. TileRecovery.waiting transitions directly to
        // Failed("No network.") without calling attach(), and must still clear retained engines.
        f.raw.listeners.last().onClosed(CloseReason.REMOTE_EXIT)
        runCurrent()
        assertNotNull((controller.state.value as TerminalUiState.Closed).stale)
        assertEquals(1, engine.clearCalls)
        f.network.emit(NetworkHint.OFFLINE)
        runCurrent()
        controller.retry()
        runCurrent()
        assertEquals(
            TerminalUiState.Failed("No network.", AutoRetry(offline = true)),
            controller.state.value,
        )
        assertEquals(
            "Retrying Closed(stale) offline must clear retained engines immediately",
            2,
            engine.clearCalls,
        )
        f.finish()
    }
}

private class RecoveryNetwork(private val initial: NetworkHint) : WorkspaceNetwork {
    var callback: ((NetworkHint) -> Unit)? = null
    var observed = 0
    var closed = 0
    var closeFailure: Exception? = null

    override fun observe(callback: (NetworkHint) -> Unit): AutoCloseable {
        observed++
        this.callback = callback
        callback(initial)
        return AutoCloseable {
            closed++
            closeFailure?.let { throw it }
        }
    }

    fun emit(hint: NetworkHint) {
        callback!!(hint)
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private class RecoveryFixture(
    private val scope: TestScope,
    initial: NetworkHint = NetworkHint.UNKNOWN,
    private var catalogFailureOnce: Boolean = false,
) {
    val raw = FakeTerminalService()
    val engines = mutableListOf<FakeTerminalEngine>()
    val network = RecoveryNetwork(initial)
    val catalog = MutableStateFlow(HostCatalog(hosts = listOf(host())))
    val checks = mutableListOf<SavedHost>()
    var checkFailure: Exception? = null
    var checkGate: CompletableDeferred<Unit>? = null
    var failedAddress: String? = null
    var startFailure: Exception? = null
    var seed: (SessionSnapshot, ULong) -> SessionSnapshot = { screen, id ->
        screen.copy(sessionId = id, identity = targetIdentity)
    }
    private val dispatcher = StandardTestDispatcher(scope.testScheduler)
    private val presentation = Any()
    private val service =
        object : TerminalService by raw {
            override suspend fun checkHost(host: SavedHost) {
                checks += host
                checkGate?.await()
                if (failedAddress == null || host.address == failedAddress)
                    checkFailure?.let { throw it }
            }

            override suspend fun openChecked(
                host: SavedHost,
                sessionId: ULong,
                expected: SessionIdentity?,
                listener: TerminalListener,
            ): TerminalConnection {
                if (expected != null) assertEquals(targetIdentity, expected)
                return raw.openChecked(host, sessionId, expected, listener).also { connection ->
                    if (connection is FakeConnection) {
                        val values = connection.snapshots.map { seed(it, sessionId) }
                        connection.snapshots.clear()
                        connection.snapshots.addAll(values)
                    }
                }
            }
        }
    val owner =
        WorkspaceCoordinator(
            service,
            scope.backgroundScope,
            { startFailure?.let { throw it } },
            network,
            RecoveryPolicy { 1.0 },
            { scope.testScheduler.currentTime },
            flow {
                if (catalogFailureOnce) {
                    catalogFailureOnce = false
                    throw java.io.IOException("temporary catalog read failure")
                }
                emitAll(catalog)
            },
            NoWorkspaceEnergy,
            ExitBarrier(),
        ) { h, id, target, tileOwner, energy, boundary, tasks ->
            val engine = FakeTerminalEngine().also(engines::add)
            TerminalController(
                h,
                id,
                target,
                tileOwner,
                energy,
                boundary,
                TerminalEngineFactory { input ->
                    engine.onInput = input
                    engine
                },
                Programs.all,
                tasks,
                dispatcher,
                monotonicMillis = { scope.testScheduler.currentTime },
                freshLiveReporter = {},
                detachDispatcher = dispatcher,
            )
        }

    init {
        owner.uiForegrounded()
    }

    fun open(
        host: SavedHost = host(),
        id: ULong = 42u,
        presented: Boolean = true,
    ): TerminalController {
        if (catalog.value.hosts.none { it.id == host.id }) {
            catalog.value = catalog.value.copy(hosts = catalog.value.hosts + host)
        }
        return owner.openSession(host, id, targetIdentity).also {
            if (presented) it.showPresentation(presentation)
        }
    }

    fun ready() {
        owner.serviceStarted(owner.state.value.epoch)
        scope.testScheduler.runCurrent()
    }

    fun hide(controller: TerminalController) = controller.hidePresentation(presentation)

    fun show(controller: TerminalController) = controller.showPresentation(presentation)

    fun finish() {
        owner.disconnectAll()
        scope.testScheduler.runCurrent()
        assertEquals(WorkspacePhase.IDLE, owner.state.value.phase)
    }
}

/**
 * The fixture's host can't be reached: a Tailscale SSH host, so its cause says what this phone
 * needs.
 */
private const val UNREACHABLE =
    "The host could not be reached. Tailscale must be on and signed in on this phone."
