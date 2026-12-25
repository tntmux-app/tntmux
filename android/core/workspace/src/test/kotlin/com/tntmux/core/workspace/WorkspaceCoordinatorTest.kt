package com.tntmux.core.workspace

import com.tntmux.core.connections.CreatedWindow
import com.tntmux.core.connections.SessionFailureKind
import com.tntmux.core.connections.SessionListFailure
import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.TmuxTargetService
import com.tntmux.core.connections.WindowSummary
import com.tntmux.core.input.ExtraKey
import com.tntmux.core.input.ModifierLatch
import com.tntmux.core.input.TerminalModifier
import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.core.testing.ATTACH_CAPTURES
import com.tntmux.core.testing.FakeTerminalEngine
import com.tntmux.core.testing.FakeTerminalService
import com.tntmux.core.testing.TerminalFixture
import com.tntmux.core.testing.WorkspaceFixture
import com.tntmux.core.testing.host
import com.tntmux.core.testing.identity
import com.tntmux.core.testing.openSession
import com.tntmux.core.testing.snapshot
import com.tntmux.core.testing.termlibController
import com.tntmux.core.testing.testWorkspace
import com.tntmux.ffi.WindowGrid
import com.tntmux.programs.Programs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceCoordinatorTest {
    @Test
    fun coldServiceOwnerCannotAdmitUiListingsAndStaleForegroundReleaseCannotUnbindReplacement() =
        runTest {
            val raw = FakeTerminalService()
            var listings = 0
            val starts = mutableListOf<Long>()
            val owner =
                testWorkspace(
                    raw,
                    backgroundScope,
                    starts::add,
                    createController = ::termlibController,
                )
            val service =
                owner.ownSessionService(
                    SessionService {
                        listings++
                        emptyList()
                    },
                )
            assertTrue(
                runCatching { service.listSessions(host()) }.exceptionOrNull()
                    is SessionListFailure,
            )
            assertEquals(0, listings)
            owner.uiForegrounded()
            assertTrue(service.listSessions(host()).isEmpty())
            assertEquals(1, listings)
            val oldEpochs = mutableListOf<Long>()
            val epochs = mutableListOf<Long>()
            val old = owner.bindForegroundOwner(oldEpochs::add)
            val replacement = owner.bindForegroundOwner(epochs::add)
            old.close()
            owner.openSession(host(), 42u)
            assertEquals(listOf(1L), epochs)
            assertTrue(oldEpochs.isEmpty())
            assertTrue(starts.isEmpty())
            owner.serviceStartFailed(1L)
            replacement.close()
            owner.openSession(host(), 43u)
            assertEquals(listOf(3L), starts)
            owner.serviceStartFailed(3L)
        }

    @Test
    fun callerCancellationDoesNotAbandonLateConnectionWorkAndExitDrainsAfterActualCompletion() =
        runTest {
            val f = WorkspaceFixture(this)
            val gate = CompletableDeferred<Unit>()
            var lateEntries = 0
            val service =
                f.owner.ownSessionService(
                    SessionService {
                        withContext(NonCancellable) {
                            gate.await()
                            lateEntries++
                            emptyList()
                        }
                    },
                )
            val caller = launch {
                service.listSessions(host())
                fail("cancelled caller published")
            }
            testScheduler.runCurrent()
            caller.cancel()
            testScheduler.runCurrent()
            assertTrue(caller.isCancelled)
            val exit = f.owner.disconnectAll()
            testScheduler.runCurrent()
            assertFalse(exit.isCompleted)
            assertEquals(1, f.raw.suspendCalls)
            assertEquals(WorkspacePhase.STOPPING, f.owner.state.value.phase)
            gate.complete(Unit)
            testScheduler.runCurrent()
            assertEquals(1, lateEntries)
            assertEquals("a final boundary follows the late entry", 2, f.raw.suspendCalls)
            assertTrue(exit.isCompleted)
            assertEquals(WorkspacePhase.IDLE, f.owner.state.value.phase)
        }

    @Test
    fun nonCancellableNativeDrainHasARealVisibleDeadlineAndRetryJoinsWithoutOverlap() = runTest {
        val raw = FakeTerminalService()
        var drainsStarted = 0
        val boundary =
            object : TerminalService by raw {
                override suspend fun suspendConnections() {
                    drainsStarted++
                    withContext(NonCancellable) { delay(5_000) }
                    raw.suspendConnections()
                }
            }
        val owner =
            testWorkspace(
                boundary,
                backgroundScope,
                {},
                createController = ::termlibController,
            )
        owner.uiForegrounded()
        val gate = CompletableDeferred<Unit>()
        val service =
            owner.ownSessionService(
                SessionService {
                    withContext(NonCancellable) {
                        gate.await()
                        emptyList()
                    }
                },
            )
        val listing = async { runCatching { service.listSessions(host()) } }
        testScheduler.runCurrent()
        val exit = owner.disconnectAll()
        testScheduler.runCurrent()
        advanceTimeBy(5_000)
        testScheduler.runCurrent()
        gate.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(2, drainsStarted)
        advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertTrue(exit.isCompleted)
        assertEquals(
            "non-cancellable cleanup must not postpone the six-second visible failure",
            WorkspacePhase.FAILED,
            owner.state.value.phase,
        )
        assertThrows(IllegalStateException::class.java) { owner.openSession(host(), 42u) }
        val retry = owner.disconnectAll()
        assertSame(retry, owner.disconnectAll())
        testScheduler.runCurrent()
        assertEquals(2, drainsStarted)
        assertFalse(retry.isCompleted)
        advanceTimeBy(4_000)
        testScheduler.runCurrent()
        assertEquals(2, drainsStarted)
        assertTrue(retry.isCompleted)
        assertEquals(WorkspacePhase.IDLE, owner.state.value.phase)
        assertTrue(listing.await().exceptionOrNull() is SessionListFailure)
    }

    @Test
    fun listingAdmissionRejectsHiddenStoppingAndFailedOwnersWithoutCallingDelegateAndPreservesTypedErrors() =
        runTest {
            val f = WorkspaceFixture(this)
            var calls = 0
            val failure = SessionListFailure(SessionFailureKind.AUTHENTICATION)
            val service =
                f.owner.ownSessionService(
                    SessionService {
                        calls++
                        throw failure
                    },
                )
            suspend fun rejected() {
                val observed =
                    runCatching { service.listSessions(host()) }.exceptionOrNull()
                        as SessionListFailure
                assertEquals(SessionFailureKind.CONNECTION, observed.kind)
                assertEquals(0, calls)
            }
            f.owner.uiBackgrounded()
            rejected()
            testScheduler.runCurrent()
            f.owner.uiForegrounded()
            f.raw.suspendGate = CompletableDeferred()
            f.raw.suspendFailure = IllegalStateException("drain failed")
            f.owner.disconnectAll()
            rejected()
            testScheduler.runCurrent()
            f.raw.suspendGate!!.complete(Unit)
            testScheduler.runCurrent()
            assertEquals(WorkspacePhase.FAILED, f.owner.state.value.phase)
            rejected()
            f.raw.suspendFailure = null
            f.finish()
            val listed = async { runCatching { service.listSessions(host()) } }
            testScheduler.runCurrent()
            assertSame(failure, listed.await().exceptionOrNull())
            assertEquals(1, calls)
        }

    @Test
    fun targetCreationSharesListingAdmissionTypedErrorsAndExitDrain() = runTest {
        val f = WorkspaceFixture(this)
        val calls = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        val failure = SessionListFailure(SessionFailureKind.PROTOCOL)
        val session = SessionSummary(4u, "main", 1u, 0u, "", SessionTargetIdentity(1u, 2u, 3u))
        val window = WindowSummary(9u, 1u, "logs", false)
        var fail = false
        val targets =
            f.owner.ownTargetService(
                object : TmuxTargetService {
                    override suspend fun newSession(
                        host: com.tntmux.core.model.SavedHost,
                        name: String,
                    ): CreatedWindow {
                        calls += "session:$name"
                        if (fail) throw failure
                        return CreatedWindow(session, window)
                    }

                    override suspend fun newWindow(
                        host: com.tntmux.core.model.SavedHost,
                        session: SessionSummary,
                        name: String,
                    ): CreatedWindow {
                        calls += "window:${session.id}:$name"
                        withContext(NonCancellable) { gate.await() }
                        return CreatedWindow(session, window)
                    }
                },
            )
        f.owner.uiBackgrounded()
        val hidden =
            runCatching { targets.newSession(host(), "x") }.exceptionOrNull() as SessionListFailure
        assertEquals(SessionFailureKind.CONNECTION, hidden.kind)
        assertEquals(
            "Creation stopped before tmux confirmed it. Refresh before trying again.",
            hidden.message,
        )
        assertTrue(calls.isEmpty())
        testScheduler.runCurrent()
        f.owner.uiForegrounded()
        assertEquals(CreatedWindow(session, window), targets.newSession(host(), "main"))
        // Matching another client's size shares the same foreground-only admission.
        val clients =
            f.owner.ownClientService { _, identity ->
                calls += "clients:${identity.sessionCreated}"
                emptyList()
            }
        f.owner.uiBackgrounded()
        val stopped =
            runCatching { clients.clientSizes(host(), session.identity!!) }.exceptionOrNull()
                as SessionListFailure
        assertEquals(
            SessionFailureKind.CONNECTION to "Finding tmux clients stopped. Try again.",
            stopped.kind to stopped.message,
        )
        testScheduler.runCurrent() // backgrounding an idle workspace releases its pool first
        f.owner.uiForegrounded()
        assertTrue(clients.clientSizes(host(), session.identity!!).isEmpty())
        assertEquals(listOf("session:main", "clients:3"), calls)
        calls.clear()
        fail = true
        assertSame(failure, runCatching { targets.newSession(host(), "dup") }.exceptionOrNull())
        val pending = async { runCatching { targets.newWindow(host(), session, "logs") } }
        testScheduler.runCurrent()
        val exit = f.owner.disconnectAll()
        testScheduler.runCurrent()
        assertFalse(
            "Exit waits for creation that may already be running remotely",
            exit.isCompleted,
        )
        gate.complete(Unit)
        testScheduler.runCurrent()
        assertTrue(exit.isCompleted)
        assertTrue(pending.await().exceptionOrNull() is SessionListFailure)
        assertEquals(listOf("session:dup", "window:4:logs"), calls)
    }

    @Test
    fun cancellationAtEachAsyncBoundaryDoesNotPublishFailureOrDefeatExplicitDisposal() {
        for (boundary in listOf("attach", "resnapshot", "input")) {
            val f = TerminalFixture()
            val gate = CompletableDeferred<Unit>()
            val cancelled = kotlinx.coroutines.CancellationException("cancelled $boundary")
            if (boundary == "attach") {
                f.connection.snapshotGate = gate
                f.connection.snapshotFailure = cancelled
            }
            val controller = f.create()
            f.runCurrent()
            when (boundary) {
                "resnapshot" -> {
                    f.connection.snapshotGate = gate
                    f.connection.snapshotFailure = cancelled
                    f.service.listeners.single().onResyncRequired()
                }
                "input" -> {
                    f.connection.sendGate = gate
                    f.connection.sendFailure = cancelled
                    f.engine.keyboard("not delivered".encodeToByteArray())
                }
            }
            f.runCurrent()
            assertFalse(
                "cancellation is not a user-facing transport failure at $boundary",
                controller.state.value is TerminalUiState.Failed,
            )
            controller.close()
            gate.complete(Unit)
            f.runCurrent()
            assertEquals(
                TerminalUiState.Closed(com.tntmux.ffi.CloseReason.DETACHED),
                controller.state.value,
            )
            assertEquals(1, f.connection.detaches)
            assertEquals(1, f.engine.closeCalls)
            assertTrue(f.connection.inputs.isEmpty())
            assertEquals(PasteRequestResult.NOT_LIVE, controller.paste("no replay"))
            f.close(controller)
        }
    }

    @Test
    fun foregroundReadinessGatesAttachAndPresentationRebindDoesNotTouchTransport() = runTest {
        val raw = FakeTerminalService()
        val engines = mutableListOf<FakeTerminalEngine>()
        val starts = mutableListOf<Long>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val owner =
            testWorkspace(raw, backgroundScope, starts::add) {
                h,
                id,
                target,
                tileOwner,
                energy,
                service,
                scope ->
                val engine = FakeTerminalEngine().also(engines::add)
                TerminalController(
                    h,
                    id,
                    target,
                    tileOwner,
                    energy,
                    service,
                    TerminalEngineFactory { input ->
                        engine.onInput = input
                        engine
                    },
                    Programs.all,
                    scope,
                    dispatcher,
                    detachDispatcher = dispatcher,
                )
            }
        owner.uiForegrounded()
        val controller = owner.openSession(host(), 42u).also { it.showPresentation(Any()) }
        advanceUntilIdle()
        assertEquals(0, raw.openCalls)
        assertEquals(listOf(1L), starts)
        assertFalse(owner.serviceStarted(0))
        assertTrue(owner.serviceStarted(1))
        // backgroundScope is deliberately controlled below without wall sleeps.
        testScheduler.runCurrent()
        assertEquals(1, raw.openCalls)
        assertEquals(
            ATTACH_CAPTURES,
            raw.connections.single().snapshotCalls,
        ) // initial attach; setOutputWindow confirms the pin without a second snapshot()
        val first = controller
        repeat(3) {
            owner.uiBackgrounded()
            val rebound = owner.openSession(host(), 42u)
            assertSame(first.engine, rebound.engine)
            assertEquals(first.state.value, rebound.state.value)
        }
        testScheduler.runCurrent()
        assertEquals(1, starts.size)
        assertEquals(1, raw.openCalls)
        assertEquals(0, raw.connections.single().detaches)
        assertEquals(0, raw.suspendCalls)
        assertEquals(1, engines.single().replaced.size)
        owner.disconnectAll()
        testScheduler.runCurrent()
        assertEquals(WorkspacePhase.IDLE, owner.state.value.phase)
        assertEquals(1, raw.connections.single().detaches)
        assertEquals(1, engines.single().closeCalls)
        assertTrue(owner.state.value.sessions.isEmpty())
        owner.uiBackgrounded()
        testScheduler.runCurrent()
        assertEquals("idle browsing releases its cached transport pool", 3, raw.suspendCalls)
    }

    @Test
    fun lateServiceStartsAndDisposedControllerCommandsCannotUndoExit() = runTest {
        val f = WorkspaceFixture(this)
        val controller = f.owner.openSession(host(), 42u)
        val epoch = f.owner.state.value.epoch
        val worker = f.owner.disconnectAll()
        assertSame(worker, f.owner.disconnectAll())
        assertFalse(f.owner.serviceStarted(epoch))
        controller.start()
        controller.retry()
        controller.updateHost(host().copy(address = "other"))
        testScheduler.runCurrent()
        assertEquals(0, f.raw.openCalls)
        assertNull(f.owner.controller(WorkspaceKey(host().id, 42u)))
        assertEquals(WorkspacePhase.IDLE, f.owner.state.value.phase)
        assertEquals(2, f.raw.suspendCalls)
        assertEquals(1, f.engines.single().closeCalls)
        val next = f.owner.openSession(host(), 42u)
        assertNotSame(controller, next)
        assertTrue(f.owner.serviceStarted(f.owner.state.value.epoch))
        testScheduler.runCurrent()
        assertEquals(1, f.raw.openCalls)
        f.finish()
    }

    @Test
    fun closeOnePreservesOtherSessionsAndLastCloseStopsWorkspace() = runTest {
        val f = WorkspaceFixture(this)
        val first = f.owner.openSession(host(), 42u)
        f.owner.openSession(host(), 43u)
        assertEquals(1, f.starts.size)
        f.ready()
        assertEquals(2, f.raw.openCalls)
        f.owner.close(WorkspaceKey("missing", 1u))
        f.owner.close(WorkspaceKey(host().id, 42u))
        testScheduler.runCurrent()
        assertEquals(1, f.raw.connections[0].detaches)
        assertEquals(0, f.raw.connections[1].detaches)
        assertEquals(0, f.raw.suspendCalls)
        assertEquals(WorkspaceKey(host().id, 43u), f.owner.state.value.focused)
        assertEquals(WorkspacePhase.RUNNING, f.owner.state.value.phase)
        assertTrue(first.state.value is TerminalUiState.Closed)
        f.owner.openSession(host(), 44u)
        testScheduler.runCurrent()
        assertEquals(3, f.raw.openCalls)
        f.owner.close(WorkspaceKey(host().id, 44u))
        f.owner.close(WorkspaceKey(host().id, 43u))
        testScheduler.runCurrent()
        assertEquals(WorkspacePhase.IDLE, f.owner.state.value.phase)
        assertTrue(f.raw.connections.all { it.detaches == 1 })
        assertTrue(f.engines.all { it.closeCalls == 1 })
    }

    @Test
    fun startupFailureRollsBackWithoutSshAndServiceDestructionClosesAnActiveOwner() = runTest {
        val f = WorkspaceFixture(this)
        f.startFailure = IllegalStateException("platform forbids foreground start")
        assertThrows(IllegalStateException::class.java) { f.owner.openSession(host(), 42u) }
        testScheduler.runCurrent()
        assertEquals(WorkspacePhase.IDLE, f.owner.state.value.phase)
        assertEquals(0, f.raw.openCalls)
        assertEquals(1, f.engines.single().closeCalls)
        f.startFailure = null
        f.owner.openSession(host(), 42u)
        f.ready()
        f.owner.serviceDestroyed(-1)
        assertEquals(WorkspacePhase.RUNNING, f.owner.state.value.phase)
        f.owner.serviceDestroyed(f.owner.state.value.epoch)
        testScheduler.runCurrent()
        assertEquals(WorkspacePhase.IDLE, f.owner.state.value.phase)
        assertEquals(1, f.raw.connections.single().detaches)
    }

    @Test
    fun failedCleanupBlocksOpenAndAnExplicitSecondExitRecoversBoundary() = runTest {
        val f = WorkspaceFixture(this)
        f.owner.openSession(host(), 42u)
        f.ready()
        f.raw.suspendFailure = IllegalStateException("drain failed")
        val gate = CompletableDeferred<Unit>()
        f.raw.suspendGate = gate
        val exit = f.owner.disconnectAll()
        testScheduler.runCurrent()
        assertEquals(WorkspacePhase.STOPPING, f.owner.state.value.phase)
        assertFalse(exit.isCompleted)
        gate.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(WorkspacePhase.FAILED, f.owner.state.value.phase)
        assertNotNull(f.owner.state.value.error)
        assertThrows(IllegalStateException::class.java) { f.owner.openSession(host(), 42u) }
        f.raw.suspendFailure = null
        f.finish()
        assertEquals(WorkspacePhase.IDLE, f.owner.state.value.phase)
        assertEquals(1, f.raw.connections.single().detaches)
        assertEquals(3, f.raw.suspendCalls)
    }

    @Test
    fun exitDuringCancellationResistantOpenDetachesLateLeaseWithoutPublishingOrRestarting() =
        runTest {
            var pooledConnection = false
            val operations = mutableListOf<String>()
            val f =
                WorkspaceFixture(this) { raw ->
                    object : TerminalService by raw {
                        override suspend fun suspendConnections() {
                            raw.suspendConnections()
                            pooledConnection = false
                            operations += "suspend"
                        }
                    }
                }
            f.raw.onOpen = { _, connection ->
                pooledConnection = true
                operations += "late open"
                object : TerminalConnection by connection {
                    override fun detach() {
                        connection.detach()
                        operations += "detach"
                        assertTrue("normal detach does not evict the SSH pool", pooledConnection)
                    }
                }
            }
            val gate = CompletableDeferred<Unit>()
            f.raw.openGate = gate
            val controller = f.owner.openSession(host(), 42u)
            f.ready()
            assertTrue(f.raw.openStarted.isCompleted)
            val exit = f.owner.disconnectAll()
            assertThrows(IllegalStateException::class.java) { f.owner.openSession(host(), 42u) }
            testScheduler.runCurrent()
            assertFalse(exit.isCompleted)
            assertEquals(listOf("suspend"), operations)
            f.raw.listeners.single().onPaneDelta(7u, 99u, "late".encodeToByteArray())
            gate.complete(Unit)
            testScheduler.runCurrent()
            assertTrue(exit.isCompleted)
            assertEquals(listOf("suspend", "late open", "detach", "suspend"), operations)
            assertFalse(
                "Exit must evict the late pooled SSH transport before IDLE",
                pooledConnection,
            )
            assertEquals(WorkspacePhase.IDLE, f.owner.state.value.phase)
            assertEquals(1, f.raw.connections.single().detaches)
            assertEquals(0, f.raw.connections.single().snapshotCalls)
            assertTrue(f.engines.single().writes.isEmpty())
            assertTrue(f.engines.single().replaced.isEmpty())
            assertEquals(PasteRequestResult.NOT_LIVE, controller.paste("not replayed"))
        }

    @Test
    fun exitConfirmsExistingWindowReleaseBeforeSuspendingButDoesNotWaitForLateOpen() = runTest {
        val operations = mutableListOf<String>()
        val released = CompletableDeferred<Unit>()
        val f =
            WorkspaceFixture(this) { raw ->
                object : TerminalService by raw {
                    override suspend fun suspendConnections() {
                        operations += "suspend"
                        raw.suspendConnections()
                    }
                }
            }
        f.raw.onOpen = { _, connection ->
            object : TerminalConnection by connection {
                override suspend fun sizeWindow(
                    windowId: ULong,
                    grid: WindowGrid?,
                    acquire: Boolean,
                ): WindowGrid {
                    if (grid == null) {
                        operations += "release started"
                        released.await()
                        operations += "release confirmed"
                    }
                    return connection.sizeWindow(windowId, grid, acquire)
                }

                override fun detach() {
                    operations += "detach"
                    connection.detach()
                }
            }
        }
        val live =
            f.owner.open(
                host(),
                42u,
                checkNotNull(snapshot().identity),
                2u,
                7u,
                "live",
                null,
                recognizesPrograms = { true },
                commitGrid = {},
            )
        f.ready()
        assertTrue(live.state.value is TerminalUiState.Live)
        val lateOpen = CompletableDeferred<Unit>()
        f.raw.openGate = lateOpen
        val late = f.owner.openSession(host(), 43u)
        testScheduler.runCurrent()
        val exit = f.owner.disconnectAll()
        testScheduler.runCurrent()
        assertEquals(listOf("release started"), operations)
        assertEquals(0, f.raw.suspendCalls)
        released.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(
            listOf("release started", "release confirmed", "detach", "suspend"),
            operations,
        )
        assertFalse(exit.isCompleted)
        assertEquals(1, f.raw.suspendCalls)
        lateOpen.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(
            listOf(
                "release started",
                "release confirmed",
                "detach",
                "suspend",
                "detach",
                "suspend",
            ),
            operations,
        )
        assertTrue(exit.isCompleted)
        assertEquals(WorkspacePhase.IDLE, f.owner.state.value.phase)
        assertTrue(late.state.value is TerminalUiState.Closed)
        assertEquals(listOf(1, 1), f.raw.connections.map { it.detaches })
    }

    @Test
    fun hostKeyListingPassesStraightThroughTheWorkspacesService() = runTest {
        // Pins aren't a session's: listing them (the Host key settings screen) neither waits for
        // nor starts the workspace.
        val f = WorkspaceFixture(this)
        assertEquals(
            emptyList<com.tntmux.ffi.HostPin>(),
            f.owner.terminalService.listHostPins(host()),
        )
        assertEquals(WorkspacePhase.IDLE, f.owner.state.value.phase)
        assertEquals(0, f.raw.openCalls)
        f.finish()
    }

    @Test
    fun globalRecoveryIsRejectedWhileAnySessionIsOwnedButAllowedWhenIdle() = runTest {
        val f = WorkspaceFixture(this)
        f.owner.openSession(host(), 42u)
        f.ready()
        var failure: Exception? = null
        launch {
            try {
                f.owner.terminalService.suspendConnections()
            } catch (e: Exception) {
                failure = e
            }
        }
        testScheduler.runCurrent()
        assertTrue(failure is IllegalStateException)
        assertEquals(0, f.raw.suspendCalls)
        assertEquals(0, f.raw.connections.single().detaches)
        f.finish()
        launch { f.owner.terminalService.suspendConnections() }
        testScheduler.runCurrent()
        assertEquals(3, f.raw.suspendCalls)
        assertEquals(WorkspacePhase.IDLE, f.owner.state.value.phase)
    }

    @Test
    fun cleanupDeadlineIsVisibleAndLateCompletionStillCannotRestartTheWorkspace() = runTest {
        val f = WorkspaceFixture(this)
        val gate = CompletableDeferred<Unit>()
        f.raw.openGate = gate
        f.owner.openSession(host(), 42u)
        f.ready()
        f.owner.disconnectAll()
        testScheduler.runCurrent()
        advanceTimeBy(6_000)
        testScheduler.runCurrent()
        assertEquals(WorkspacePhase.FAILED, f.owner.state.value.phase)
        gate.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(1, f.raw.connections.single().detaches)
        assertTrue(f.engines.single().replaced.isEmpty())
        f.finish()
        assertEquals(WorkspacePhase.IDLE, f.owner.state.value.phase)
    }

    @Test
    fun delayedPlatformPromotionFailureClosesPendingControllersAndAllowsDeliberateRetry() =
        runTest {
            val f = WorkspaceFixture(this)
            val pending = f.owner.openSession(host(), 42u)
            pending.retry()
            pending.updateHost(host().copy(address = "edited-before-service-ready"))
            testScheduler.runCurrent()
            assertEquals(0, f.raw.openCalls)
            val epoch = f.owner.state.value.epoch
            f.owner.serviceStartFailed(epoch - 1)
            assertEquals(WorkspacePhase.STARTING, f.owner.state.value.phase)
            f.owner.serviceStartFailed(epoch)
            testScheduler.runCurrent()
            assertEquals(WorkspacePhase.IDLE, f.owner.state.value.phase)
            assertNotNull(f.owner.state.value.error)
            assertEquals(1, f.engines.single().closeCalls)
            assertFalse(f.owner.serviceStarted(epoch))
            f.owner.serviceStartFailed(f.owner.state.value.epoch)
            f.owner.openSession(host(), 42u)
            f.ready()
            assertEquals(1, f.raw.openCalls)
            f.finish()
        }

    @Test
    fun defaultControllerFactoryCanBeCancelledBeforeAnyNativeAllocation() = runTest {
        val raw = FakeTerminalService()
        val owner = testWorkspace(raw, backgroundScope, {}, createController = ::termlibController)
        val pending = owner.openSession(host(), 42u)
        assertNull(pending.engine.emulator.value)
        // The real adapter must also be safe while promotion is pending or
        // rejected: input/cleanup must not allocate a JNI terminal or SSH lease.
        val engine = pending.engine
        assertTrue(
            "unknown paste mode remains conservative before a seed",
            engine.useBracketedPaste,
        )
        assertEquals(ModifierLatch(), engine.modifierLatch.value)
        engine.toggleModifier(TerminalModifier.CTRL, lock = false)
        assertTrue(engine.modifierLatch.value.active(TerminalModifier.CTRL))
        engine.dispatch(ExtraKey.ESCAPE)
        engine.dispatch(ExtraKey.SLASH)
        assertEquals(ModifierLatch(), engine.modifierLatch.value)
        engine.activateWriteGeneration(7)
        engine.writeIfGeneration(7, "ignored".encodeToByteArray())
        engine.writeIfGeneration(6, "stale".encodeToByteArray())
        engine.clear()
        assertNull(engine.emulator.value)
        owner.disconnectAll()
        testScheduler.runCurrent()
        assertEquals(WorkspacePhase.IDLE, owner.state.value.phase)
        assertEquals(0, raw.openCalls)
    }

    @Test
    fun duplicateReadyDoesNotReattachAndIdleRecoveryFailureRemainsVisible() = runTest {
        val f = WorkspaceFixture(this)
        f.owner.openSession(host(), 42u)
        f.ready()
        assertFalse(f.owner.serviceStarted(f.owner.state.value.epoch))
        assertEquals(1, f.raw.openCalls)
        f.finish()
        f.raw.suspendFailure = IllegalStateException("idle boundary failed")
        var failure: Exception? = null
        launch {
            try {
                f.owner.terminalService.suspendConnections()
            } catch (e: Exception) {
                failure = e
            }
        }
        testScheduler.runCurrent()
        assertTrue(failure is IllegalStateException)
        assertEquals(WorkspacePhase.FAILED, f.owner.state.value.phase)
        f.raw.suspendFailure = kotlinx.coroutines.CancellationException("native cancellation")
        f.owner.disconnectAll()
        testScheduler.runCurrent()
        assertEquals(WorkspacePhase.FAILED, f.owner.state.value.phase)
        f.raw.suspendFailure = null
        f.finish()
    }

    @Test
    fun notificationsAllowedIsWhatTheActivityOrServiceLastSaw() = runTest {
        // Off until one of them reports; each report replaces the last, and touches no workspace
        // state.
        val owner =
            testWorkspace(
                FakeTerminalService(),
                backgroundScope,
                {},
                createController = ::termlibController,
            )
        val before = owner.state.value
        assertFalse(owner.notificationsAllowed.value)
        owner.notificationAccess(true)
        assertTrue(owner.notificationsAllowed.value)
        owner.notificationAccess(false)
        assertFalse(owner.notificationsAllowed.value)
        assertEquals(before, owner.state.value)
    }
}
