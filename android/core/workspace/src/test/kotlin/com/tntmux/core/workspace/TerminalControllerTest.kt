package com.tntmux.core.workspace

import com.tntmux.core.connections.SAVED_PASSWORD_BUSY
import com.tntmux.core.connections.SAVED_PASSWORD_LOST
import com.tntmux.core.connections.SessionFailureKind
import com.tntmux.core.connections.tmuxTooOldMessage
import com.tntmux.core.connections.userMessage
import com.tntmux.core.input.ExtraKey
import com.tntmux.core.input.LatchState
import com.tntmux.core.input.ModifierLatch
import com.tntmux.core.input.TerminalModifier
import com.tntmux.core.model.TerminalGrid
import com.tntmux.core.testing.ATTACH_CAPTURES
import com.tntmux.core.testing.CONNECTION_LOST
import com.tntmux.core.testing.FakeConnection
import com.tntmux.core.testing.HOST_CHANGED
import com.tntmux.core.testing.TerminalFixture
import com.tntmux.core.testing.UNREACHABLE
import com.tntmux.core.testing.firstContact
import com.tntmux.core.testing.host
import com.tntmux.core.testing.snapshot
import com.tntmux.ffi.CloseReason
import com.tntmux.ffi.RetryClass
import com.tntmux.ffi.TntmuxException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Behavior-level terminal contracts: virtual time, exact outputs, no Android/JNI. */
@OptIn(ExperimentalCoroutinesApi::class)
class TerminalControllerTest {
    @Test
    fun hostEditDuringRecoveryDiscardsTheLateLeaseAndWaitsForASessionChoice() {
        val f = TerminalFixture()
        val vm = f.create()
        f.runCurrent()
        f.service.listeners.single().onClosed(CloseReason.TRANSPORT_LOST)
        f.runCurrent()
        val gate = CompletableDeferred<Unit>()
        f.service.openGate = gate
        f.recover(vm)
        f.runCurrent()
        assertTrue((vm.state.value as TerminalUiState.Reconnecting).inFlight)
        vm.updateHost(host().copy(address = "new-reconnect-endpoint"))
        f.runCurrent()
        val invalidated = f.stale(HOST_CHANGED, retry = null).copy(waitsForChoice = true)
        assertEquals(invalidated, vm.state.value)
        assertEquals(false, f.recoveryResults.last())
        gate.complete(Unit)
        f.runCurrent()
        // The late lease closes at once, and nothing replaces the frame or reopens.
        assertEquals(1, f.service.connections.last().detaches)
        assertEquals(invalidated, vm.state.value)
        assertEquals(1, f.engine.replaced.size)
        assertEquals(PasteRequestResult.NOT_LIVE, vm.paste("nowhere"))
        vm.retry()
        f.runCurrent()
        assertEquals(2, f.service.openCalls)
        f.close(vm)
    }

    @Test
    fun nativeClosedDuringRecoveryKeepsStalePixelsUntilARetryFindsTheCoreOpen() {
        val f = TerminalFixture()
        val vm = f.createShown()
        f.runCurrent()
        f.service.listeners.single().onClosed(CloseReason.TRANSPORT_LOST)
        f.runCurrent()
        f.service.openFailures.add(TntmuxException.Closed(RetryClass.FATAL))
        f.recover(vm)
        f.runCurrent()
        val failed = vm.state.value as TerminalUiState.Reconnecting
        assertEquals(TerminalUiState.Live("remote", 7u, false), failed.lastLive)
        assertFalse(failed.inFlight)
        assertEquals("Connections could not be suspended safely.", failed.errorMessage)
        assertEquals(false, f.recoveryResults.last())
        assertEquals(1, f.engine.replaced.size)
        assertEquals(PasteRequestResult.NOT_LIVE, vm.paste("stale input"))
        // The tile waits for the user. A Retry fails the same way while the core refuses opens,
        // and reattaches once it accepts them.
        f.service.openFailures.add(TntmuxException.Closed(RetryClass.FATAL))
        vm.retry()
        f.runCurrent()
        assertEquals(failed, vm.state.value)
        vm.retry()
        f.runCurrent()
        assertTrue(vm.state.value is TerminalUiState.Live)
        assertEquals(listOf(null, true, false, false, null), f.recoveryResults)
        assertEquals(4, f.service.openCalls)
        assertEquals(0, f.service.suspendCalls)
        f.close(vm)
    }

    @Test
    fun inlineLifecycleObserversCannotStartDuplicateConnectionsBeforeAttachOwnership() {
        // A recovery attempt publishes Attaching after a failed first attach, and a stale frame
        // in flight after a lost transport.
        for (afterFailure in listOf(false, true)) {
            val f = TerminalFixture(UnconfinedTestDispatcher())
            if (afterFailure) f.engine.prepareFailure = IllegalStateException("native failure")
            val vm = f.createShown()
            if (afterFailure) f.engine.prepareFailure = null
            else f.service.listeners.single().onClosed(CloseReason.TRANSPORT_LOST)
            var reactions = 0
            val observer =
                f.scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    vm.state.collect { state ->
                        if (
                            (state == TerminalUiState.Attaching ||
                                state is TerminalUiState.Reconnecting && state.inFlight) &&
                                reactions++ == 0
                        )
                            vm.retry()
                    }
                }
            // Undispatched, the attempt runs outside the unconfined event loop, so the observer
            // reacts inside its publication, while the attempt owns the attach.
            f.scope.launch(start = CoroutineStart.UNDISPATCHED) { vm.recoverAttempt() }
            assertEquals(1, reactions)
            assertEquals(
                "one explicit action must create exactly one replacement",
                2,
                f.service.openCalls,
            )
            assertEquals(if (afterFailure) 1 else 2, f.engine.replaced.size)
            assertEquals(TerminalUiState.Live("remote", 7u, false), vm.state.value)
            observer.cancel()
            f.close(vm)
            assertTrue(
                "every opened lease must close exactly once",
                f.service.connections.all { it.detaches == 1 },
            )
        }
    }

    @Test
    fun inlineClearObserversOnAFailedAttachRetryOnceOrCloseForGood() {
        for (closeInsteadOfRetry in listOf(false, true)) {
            val f = TerminalFixture(UnconfinedTestDispatcher())
            val gate = CompletableDeferred<Unit>()
            f.service.openGate = gate
            val vm = f.create()
            // A failed attach clears the engine, whose native resource StateFlow can synchronously
            // notify a presenter.
            f.engine.prepareFailure = IllegalStateException("native baseline failure")
            f.engine.onClear = {
                f.engine.onClear = null
                f.engine.prepareFailure = null
                if (closeInsteadOfRetry) vm.closeRoute() else vm.retry()
            }
            gate.complete(Unit)
            // A closed route stays closed, though its host changes.
            if (closeInsteadOfRetry) vm.updateHost(host().copy(address = "edited.example"))
            assertEquals(if (closeInsteadOfRetry) 1 else 2, f.service.openCalls)
            if (!closeInsteadOfRetry)
                assertEquals(TerminalUiState.Live("remote", 7u, false), vm.state.value)
            f.close(vm)
            assertTrue(
                "every opened lease must close exactly once",
                f.service.connections.all { it.detaches == 1 },
            )
        }
    }

    @Test
    fun inlinePublicationObserverClosingRouteCannotResurrectLiveOwnership() {
        val f = TerminalFixture()
        val vm = f.create()
        f.runCurrent()
        f.engine.onPublish = { vm.closeRoute() }
        f.service.listeners.single().onResyncRequired()
        f.runCurrent()
        assertEquals(1, f.connection.detaches)
        assertEquals(2, f.engine.replaced.size)
        assertTrue(
            "published baseline is consumed, not a second discard",
            f.engine.discarded.isEmpty(),
        )
        assertEquals(PasteRequestResult.NOT_LIVE, vm.paste("closed route"))
        assertEquals(1, f.service.openCalls)
        f.close(vm)
    }

    @Test
    fun lateResnapshotAndPreparedBaselineCannotPublishIntoAReplacementConnection() {
        for (blockPreparation in listOf(false, true)) {
            val f = TerminalFixture()
            val vm = f.createShown()
            f.runCurrent()
            val gate = CompletableDeferred<Unit>()
            if (blockPreparation) f.engine.prepareGates.add(gate)
            else f.connection.snapshotGate = gate
            f.service.listeners.single().onResyncRequired()
            f.runCurrent()
            assertTrue(
                if (blockPreparation) f.engine.prepareStarted.isCompleted
                else f.connection.snapshotStarted.isCompleted,
            )
            // While that resnapshot waits, a key whose send fails drops the connection, and
            // recovery replaces it.
            f.connection.sendFailure = IllegalStateException("send failed")
            f.engine.keyboard("k".encodeToByteArray())
            f.runCurrent()
            f.recover(vm)
            f.runCurrent()
            gate.complete(Unit)
            f.runCurrent()
            assertEquals(TerminalUiState.Live("remote", 7u, false), vm.state.value)
            assertEquals(2, f.engine.replaced.size)
            assertEquals(if (blockPreparation) 1 else 0, f.engine.discarded.size)
            assertEquals(1, f.connection.detaches)
            assertEquals(0, f.service.connections.last().detaches)
            assertTrue(f.engine.writes.isEmpty())
            f.close(vm)
        }
    }

    @Test
    fun preSnapshotByteOverflowDropsTheWholePartialReplayAndResyncsOnce() {
        val f = TerminalFixture()
        val gate = CompletableDeferred<Unit>()
        f.service.openGate = gate
        f.attachShowsOpenedScreen()
        f.connection.snapshots.add(snapshot(watermark = 1000u, seed = "fresh"))
        val vm = f.create()
        f.runCurrent()
        val listener = f.service.listeners.single()
        // Each callback fits the inbound queue; their retained pre-snapshot sum does not.
        listener.onPaneDelta(7u, 6u, ByteArray(EVENT_BYTE_CAPACITY / 2) { 'a'.code.toByte() })
        f.runCurrent()
        listener.onPaneDelta(7u, 7u, ByteArray(EVENT_BYTE_CAPACITY / 2 + 1) { 'b'.code.toByte() })
        f.runCurrent()
        listener.onPaneDelta(7u, 8u, "must also be dropped".encodeToByteArray())
        f.runCurrent()
        assertTrue(vm.retainedInboundBytesForTesting <= EVENT_BYTE_CAPACITY)
        assertTrue(f.engine.replaced.isEmpty())
        gate.complete(Unit)
        f.runCurrent()
        assertEquals(ATTACH_CAPTURES + 1, f.connection.snapshotCalls)
        assertEquals("fresh", f.engine.replaced.last().seedRows.single().decodeToString())
        assertTrue(f.engine.writes.isEmpty())
        assertEquals(0, vm.retainedInboundBytesForTesting)
        assertEquals(TerminalUiState.Live("remote", 7u, false), vm.state.value)
        f.close(vm)
    }

    @Test
    fun inlineAttachingObserverCannotBypassPendingTrustDecisionWithRetry() {
        val f = TerminalFixture()
        f.service.openFailures.add(
            TntmuxException.HostKeyUnknown(firstContact(), RetryClass.NEEDS_USER),
        )
        val vm = f.create()
        f.runCurrent()
        val gate = CompletableDeferred<Unit>()
        f.service.acceptGate = gate
        var reactions = 0
        val observer =
            f.scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                vm.state.collect { state ->
                    if (state == TerminalUiState.Attaching && reactions++ == 0) vm.retry()
                }
            }
        vm.acceptHostKey()
        f.runCurrent()
        assertEquals(
            "pinning must own single-flight before exposing Attaching",
            1,
            f.service.openCalls,
        )
        assertEquals(1, f.service.acceptCalls)
        assertEquals(TerminalUiState.Attaching, vm.state.value)
        assertTrue(f.engine.replaced.isEmpty())
        gate.complete(Unit)
        f.runCurrent()
        assertEquals(2, f.service.openCalls)
        assertEquals(listOf(firstContact()), f.service.accepted)
        assertEquals(TerminalUiState.Live("remote", 7u, false), vm.state.value)
        observer.cancel()
        f.close(vm)
    }

    @Test
    fun fullyInlineCompletionsReleaseSingleFlightForRetryAndAHostEditInvalidatesTheTarget() {
        val f = TerminalFixture(UnconfinedTestDispatcher())
        f.service.openFailures.add(TntmuxException.Connect(RetryClass.TRANSIENT))
        val vm = f.create()
        assertEquals(
            TerminalUiState.Failed(
                UNREACHABLE,
                AutoRetry(),
            ),
            vm.state.value,
        )
        vm.retry()
        assertEquals(TerminalUiState.Live("remote", 7u, false), vm.state.value)
        assertEquals(2, f.service.openCalls)
        // An edited host leaves the session to choose again, and opens nothing.
        vm.updateHost(host().copy(address = "replacement"))
        val invalidated = vm.state.value as TerminalUiState.Reconnecting
        assertEquals(HOST_CHANGED, invalidated.errorMessage)
        assertTrue(invalidated.waitsForChoice)
        vm.retry()
        assertEquals(2, f.service.openCalls)
        f.close(vm)
        assertTrue(f.service.connections.all { it.detaches <= 1 })
    }

    @Test
    fun typedAttachFailuresHaveExactMessagesReleaseOwnershipAndRetryCleanly() {
        val failures =
            listOf(
                TntmuxException.HostKeySource(RetryClass.NEEDS_USER) to
                    TerminalUiState.Failed("The host trust store could not be verified."),
                TntmuxException.Auth(RetryClass.NEEDS_USER) to
                    TerminalUiState.Failed("SSH authentication failed."),
                // An unconfirmed Tailscale sign-in isn't a failed authentication; its link has
                // gone, so it's never shown.
                TntmuxException.CheckReauth(
                    "https://login.tailscale.com/a/private",
                    RetryClass.NEEDS_USER,
                ) to TerminalUiState.Failed(SIGN_IN_UNFINISHED),
                // A Tailscale SSH host is reached only over the tailnet: this phone's Tailscale
                // must be on.
                TntmuxException.Connect(RetryClass.TRANSIENT) to
                    TerminalUiState.Failed(
                        UNREACHABLE,
                        AutoRetry(),
                    ),
                // A gone target says what went: a missing session, or one replaced under its ids.
                TntmuxException.SessionNotFound("private detail", RetryClass.NEEDS_USER) to
                    TerminalUiState.Failed(
                        "This tmux session no longer exists.",
                        gone = TargetLoss.SESSION,
                    ),
                TntmuxException.TargetChanged(RetryClass.NEEDS_USER) to
                    TerminalUiState.Failed(
                        "This tmux session no longer exists.",
                        gone = TargetLoss.SESSION,
                    ),
                TntmuxException.TmuxMissing(RetryClass.NEEDS_USER) to
                    TerminalUiState.Failed(SessionFailureKind.TMUX_MISSING.userMessage()),
                TntmuxException.TmuxTooOld("3.1", RetryClass.NEEDS_USER) to
                    TerminalUiState.Failed(tmuxTooOldMessage("3.1")),
                TntmuxException.TmuxTooOld(null, RetryClass.NEEDS_USER) to
                    TerminalUiState.Failed(tmuxTooOldMessage(null)),
                TntmuxException.Internal(RetryClass.TRANSIENT) to
                    TerminalUiState.Failed("The terminal could not be attached.", AutoRetry()),
                // A saved password the core couldn't read says how to recover: entered again when
                // lost, retried when busy.
                TntmuxException.CredentialUnavailable(true, RetryClass.NEEDS_USER) to
                    TerminalUiState.Failed(SAVED_PASSWORD_LOST),
                TntmuxException.CredentialUnavailable(false, RetryClass.TRANSIENT) to
                    TerminalUiState.Failed(SAVED_PASSWORD_BUSY, AutoRetry()),
            )
        for ((failure, failed) in failures) {
            val f = TerminalFixture()
            f.service.openFailures.add(failure)
            val vm = f.create()
            f.runCurrent()
            assertEquals(failed, vm.state.value)
            assertEquals(1, f.service.openCalls)
            assertTrue(f.engine.replaced.isEmpty())
            assertTrue(f.service.accepted.isEmpty())
            f.engine.keyboard("blocked".encodeToByteArray())
            vm.pressExtraKey(ExtraKey.ESCAPE)
            assertEquals(PasteRequestResult.NOT_LIVE, vm.paste("blocked"))
            f.runCurrent()
            assertTrue(f.connection.inputs.isEmpty())
            assertTrue(f.engine.dispatched.isEmpty())
            vm.retry()
            f.runCurrent()
            assertEquals(TerminalUiState.Live("remote", 7u, false), vm.state.value)
            assertEquals(2, f.service.openCalls)
            assertEquals(1, f.engine.replaced.size)
            // The recovery owner retries only a transient failure by itself.
            assertEquals(listOf(failed.retry != null, null), f.recoveryResults)
            f.close(vm)
        }
    }

    @Test
    fun anSshKeyHostsUnreadableKeySaysItIsTheKey() {
        for ((failure, message) in
            listOf(
                TntmuxException.CredentialUnavailable(true, RetryClass.NEEDS_USER) to
                    TerminalUiState.Failed(com.tntmux.core.connections.SAVED_KEY_LOST),
                TntmuxException.CredentialUnavailable(false, RetryClass.TRANSIENT) to
                    TerminalUiState.Failed(com.tntmux.core.connections.SAVED_KEY_BUSY, AutoRetry()),
                // And a host without its key:
                com.tntmux.core.connections.UnusableHostSettings("Choose a key") to
                    TerminalUiState.Failed("Choose a key"),
            )) {
            val f = TerminalFixture().apply { service.openFailures.add(failure) }
            val vm =
                f.create(
                        host()
                            .copy(
                                authFlavor = com.tntmux.core.model.AuthFlavor.SSH_KEY,
                                keyId = "key-0123456789abcdef",
                            ),
                    )
                    .also { f.runCurrent() }
            assertEquals(message, vm.state.value)
            f.close(vm)
        }
    }

    @Test
    fun closedAttachWithoutAFrameFailsAndWaitsForTheUser() {
        // The core refuses the open itself, or the first snapshot of a lease it opened.
        for (afterOpen in listOf(false, true)) {
            val f = TerminalFixture()
            if (afterOpen) f.connection.snapshotFailure = TntmuxException.Closed(RetryClass.FATAL)
            else f.service.openFailures.add(TntmuxException.Closed(RetryClass.FATAL))
            val vm = f.createShown()
            f.runCurrent()
            assertEquals(
                TerminalUiState.Failed("Connections could not be suspended safely."),
                vm.state.value,
            )
            assertTrue(f.engine.replaced.isEmpty())
            assertEquals(listOf<Boolean?>(false), f.recoveryResults)
            // The tile keeps no lease while it waits.
            assertEquals(if (afterOpen) 1 else 0, f.connection.detaches)
            f.close(vm)
            assertEquals(if (afterOpen) 1 else 0, f.connection.detaches)
        }
    }

    @Test
    fun redundantHostAndTrustActionsAndHostEditsOnAClosedRouteDoNotReattach() {
        val f = TerminalFixture()
        val vm = f.create()
        f.runCurrent()
        vm.updateHost(host())
        vm.acceptHostKey()
        vm.cancelHostKey()
        f.runCurrent()
        assertEquals(1, f.service.openCalls)
        assertTrue(f.service.accepted.isEmpty())
        assertEquals(TerminalUiState.Live("remote", 7u, false), vm.state.value)
        vm.closeRoute()
        vm.updateHost(host().copy(address = "replacement"))
        f.runCurrent()
        assertEquals(1, f.service.openCalls)
        assertEquals(1, f.connection.detaches)
        f.close(vm)
    }

    @Test
    fun trustDecisionIsSingleFlightAndLateSuccessCannotReopenAClosedRoute() {
        for (close in listOf(false, true)) {
            val f = TerminalFixture()
            val contact = firstContact()
            f.service.openFailures.add(
                TntmuxException.HostKeyUnknown(contact, RetryClass.NEEDS_USER),
            )
            val vm = f.create()
            f.runCurrent()
            assertFalse(
                (vm.state.value as TerminalUiState.TrustPrompt).dialogState.isAlgorithmWarning,
            )
            val gate = CompletableDeferred<Unit>()
            f.service.acceptGate = gate
            vm.acceptHostKey()
            f.runCurrent()
            assertTrue(f.service.acceptStarted.isCompleted)
            assertEquals(TerminalUiState.Attaching, vm.state.value)
            vm.acceptHostKey()
            vm.cancelHostKey()
            vm.retry()
            f.runCurrent()
            assertEquals(1, f.service.acceptCalls)
            assertEquals(1, f.service.openCalls)
            if (close) vm.closeRoute()
            gate.complete(Unit)
            f.runCurrent()
            assertEquals(listOf(contact), f.service.accepted)
            assertEquals(if (close) 1 else 2, f.service.openCalls)
            assertEquals(if (close) 0 else 1, f.engine.replaced.size)
            f.close(vm)
        }
    }

    @Test
    fun staleTrustSuccessOrFailureCannotOverwriteAnInvalidatedTarget() {
        for (failure in listOf<Exception?>(null, IllegalStateException("late pin failure"))) {
            val f = TerminalFixture()
            f.service.openFailures.add(
                TntmuxException.HostKeyUnknown(firstContact(), RetryClass.NEEDS_USER),
            )
            val vm = f.create()
            f.runCurrent()
            val gate = CompletableDeferred<Unit>()
            f.service.acceptGate = gate
            f.service.acceptFailure = failure
            vm.acceptHostKey()
            f.runCurrent()
            vm.updateHost(host().copy(address = "replacement"))
            f.runCurrent()
            val invalidated = vm.state.value
            assertEquals(TerminalUiState.Failed(HOST_CHANGED, waitsForChoice = true), invalidated)
            gate.complete(Unit)
            f.runCurrent()
            assertSame(invalidated, vm.state.value)
            assertEquals(1, f.service.openCalls)
            assertTrue(f.engine.replaced.isEmpty())
            f.close(vm)
        }
    }

    @Test
    fun trustCancellationIsNotReportedAsPinFailureOrRetried() {
        val f = TerminalFixture()
        f.service.openFailures.add(
            TntmuxException.HostKeyUnknown(firstContact(), RetryClass.NEEDS_USER),
        )
        val vm = f.create()
        f.runCurrent()
        f.service.acceptFailure = CancellationException("cancel pin")
        vm.acceptHostKey()
        f.runCurrent()
        assertEquals(TerminalUiState.Attaching, vm.state.value)
        assertEquals(1, f.service.openCalls)
        assertTrue(f.service.accepted.isEmpty())
        assertTrue(f.engine.replaced.isEmpty())
        f.close(vm)
    }

    @Test
    fun clipboardIsUnreadWhileUnavailableAndReentrantCloseCannotQueueItsText() {
        val f = TerminalFixture()
        f.service.openGate = CompletableDeferred()
        val vm = f.create()
        var reads = 0
        assertEquals(
            PasteRequestResult.NOT_LIVE,
            vm.pasteFromClipboard {
                reads++
                "secret"
            },
        )
        f.service.openGate!!.complete(Unit)
        f.runCurrent()
        assertEquals(
            PasteRequestResult.NO_TEXT,
            vm.pasteFromClipboard {
                reads++
                null
            },
        )
        assertEquals(
            PasteRequestResult.NO_TEXT,
            vm.pasteFromClipboard {
                reads++
                ""
            },
        )
        assertEquals(
            PasteRequestResult.NOT_LIVE,
            vm.pasteFromClipboard {
                reads++
                vm.closeRoute()
                "must not escape after synchronous lifecycle reentry"
            },
        )
        assertEquals(
            PasteRequestResult.NOT_LIVE,
            vm.pasteFromClipboard {
                reads++
                "secret"
            },
        )
        f.runCurrent()
        assertEquals(3, reads)
        assertTrue(f.connection.pastes.isEmpty())
        assertEquals(0, vm.retainedInputBytesForTesting)
        f.close(vm)
    }

    @Test
    fun multibyteClipboardLimitUsesEncodedBytesAndDoesNotPoisonNextPaste() {
        val f = TerminalFixture()
        val vm = f.create()
        f.runCurrent()
        val oversized = "\u20ac".repeat(PASTE_BYTE_CAPACITY / 3 + 1)
        assertTrue(oversized.length < PASTE_BYTE_CAPACITY)
        assertEquals(PasteRequestResult.TOO_LARGE, vm.paste(oversized))
        assertEquals(0, vm.retainedInputBytesForTesting)
        assertEquals(PasteRequestResult.QUEUED, vm.pasteFromClipboard { "\u20ac ok" })
        f.runCurrent()
        assertEquals(7uL, f.connection.pastes.single().paneId)
        assertArrayEquals("\u20ac ok".encodeToByteArray(), f.connection.pastes.single().bytes)
        assertTrue(f.connection.pastes.single().bracketed)
        f.close(vm)
    }

    @Test
    fun macroKeysTypeTheirTextUnbracketedWithLineBreaksAsEnter() {
        val f = TerminalFixture()
        f.service.openGate = CompletableDeferred()
        val vm = f.create()
        assertEquals(PasteRequestResult.NOT_LIVE, vm.typeMacro("ls\n"))
        f.service.openGate!!.complete(Unit)
        f.runCurrent()
        assertEquals(PasteRequestResult.QUEUED, vm.typeMacro("cd ~\r\nls -l\n"))
        f.runCurrent()
        val typed = f.connection.pastes.single()
        assertEquals(7uL, typed.paneId)
        assertArrayEquals("cd ~\rls -l\r".encodeToByteArray(), typed.bytes)
        assertFalse("typed, not pasted", typed.bracketed)
        f.close(vm)
    }

    @Test
    fun emptyInputAndNonLiveExtraKeysDoNotDispatchButLiveKeysKeepExactIdentity() {
        val f = TerminalFixture()
        val vm = f.create()
        ExtraKey.entries.forEach(vm::pressExtraKey)
        f.engine.keyboard(byteArrayOf())
        f.runCurrent()
        assertTrue(f.engine.dispatched.isEmpty())
        assertTrue(f.connection.inputs.isEmpty())
        ExtraKey.entries.forEach(vm::pressExtraKey)
        vm.toggleModifier(TerminalModifier.CTRL, lock = false)
        assertTrue(f.engine.modifierLatch.value.active(TerminalModifier.CTRL))
        vm.toggleModifier(TerminalModifier.CTRL, lock = false)
        assertFalse(f.engine.modifierLatch.value.active(TerminalModifier.CTRL))
        vm.toggleModifier(TerminalModifier.SHIFT, lock = true)
        assertEquals(
            listOf(
                TerminalModifier.CTRL to false,
                TerminalModifier.CTRL to false,
                TerminalModifier.SHIFT to true,
            ),
            f.engine.modifierToggles,
        )
        assertEquals(LatchState.LOCKED, f.engine.modifierLatch.value.state(TerminalModifier.SHIFT))
        f.engine.clearModifiers()
        assertEquals(ModifierLatch(), f.engine.modifierLatch.value)
        assertEquals(ExtraKey.entries.toList(), f.engine.dispatched)
        f.engine.keyboard(byteArrayOf())
        f.runCurrent()
        assertTrue(f.connection.inputs.isEmpty())
        f.close(vm)
    }

    @Test
    fun continueIsOnlySentForPausedPaneAndFailureReleasesTheActiveConnection() {
        for (paused in listOf(false, true)) {
            val f = TerminalFixture()
            f.connection.snapshots.clear()
            f.connection.snapshots.add(snapshot(paused = paused))
            val vm = f.create()
            vm.continuePane() // attaching, not live
            f.runCurrent()
            f.connection.continueFailure = IllegalStateException("continue failed")
            vm.continuePane()
            f.runCurrent()
            assertTrue(f.connection.continues.isEmpty())
            if (paused) {
                assertEquals(
                    f.stale(
                        "Terminal output could not be resumed.",
                        frame =
                            TerminalUiState.Live(
                                "remote",
                                7u,
                                true,
                                FlowControlStatus.RECOVERING,
                            ),
                    ),
                    vm.state.value,
                )
                assertEquals(1, f.connection.detaches)
                assertEquals(PasteRequestResult.NOT_LIVE, vm.paste("blocked"))
            } else {
                assertEquals(TerminalUiState.Live("remote", 7u, false), vm.state.value)
                assertEquals(0, f.connection.detaches)
            }
            f.close(vm)
        }
    }

    @Test
    fun canceledOrLateContinueDoesNotEraseAHealthyReplacement() {
        for (failure in
            listOf(
                CancellationException("cancel continue"),
                IllegalStateException("late continue"),
            )) {
            val f = TerminalFixture()
            f.connection.snapshots.clear()
            f.connection.snapshots.add(snapshot(paused = true))
            val vm = f.create()
            f.runCurrent()
            val gate = CompletableDeferred<Unit>()
            f.connection.continueGate = gate
            f.connection.continueFailure = failure
            vm.continuePane()
            f.runCurrent()
            assertTrue(f.connection.continueStarted.isCompleted)
            f.service.listeners.single().onClosed(CloseReason.TRANSPORT_LOST)
            f.runCurrent()
            f.recover(vm)
            f.runCurrent()
            val replacement = vm.state.value
            assertTrue(replacement is TerminalUiState.Live)
            gate.complete(Unit)
            f.runCurrent()
            assertSame(replacement, vm.state.value)
            assertEquals(1, f.connection.detaches)
            assertEquals(0, f.service.connections.last().detaches)
            assertTrue(f.connection.continues.isEmpty())
            f.close(vm)
        }
    }

    @Test
    fun exitPaneModeOnlyActsWhileTheKeysPaneIsInATmuxModeAndPropagatesFailures() {
        for (inMode in listOf(false, true)) {
            val f = TerminalFixture()
            val vm = f.create()
            vm.exitPaneMode() // attaching, not live
            f.runCurrent()
            f.service.listeners
                .single()
                .onPaneCommand(
                    6u,
                    7u,
                    PaneCommand("agy", inMode, if (inMode) "copy-mode" else null),
                    5u,
                )
            f.runCurrent()
            if (inMode) {
                assertEquals("copy-mode", vm.keysPaneFacts()?.mode)
                vm.exitPaneMode()
                f.runCurrent()
                assertEquals(listOf(7uL), f.connection.modeExits)

                f.connection.exitModeFailure = IllegalStateException("exit mode failed")
                vm.exitPaneMode()
                f.runCurrent()
                assertEquals(
                    f.stale(
                        "Couldn't exit tmux mode.",
                        frame = TerminalUiState.Live("remote", 7u, false),
                    ),
                    vm.state.value,
                )
                assertEquals(1, f.connection.detaches)
            } else {
                vm.exitPaneMode()
                f.runCurrent()
                assertTrue(f.connection.modeExits.isEmpty())
                assertEquals(TerminalUiState.Live("remote", 7u, false), vm.state.value)
                assertEquals(0, f.connection.detaches)
            }
            f.close(vm)
        }
    }

    @Test
    fun exitPaneModeTargetsOnlyTheFocusedPaneInAMultiPaneWindow() {
        val base = snapshot()
        val window = base.windows.single()
        val left = window.panes.single().copy(id = 7u, x = 0u, y = 0u, width = 40u)
        val right = left.copy(id = 8u, x = 41u, y = 0u, width = 39u)
        val f = TerminalFixture()
        f.connection.snapshots.clear()
        f.connection.snapshots.add(
            base.copy(windows = listOf(window.copy(panes = listOf(left, right)))),
        )
        val vm = f.create()
        f.runCurrent()
        val listener = f.service.listeners.single()
        listener.onPaneCommand(6u, 7u, PaneCommand("bash", false, null), 5u)
        listener.onPaneCommand(7u, 8u, PaneCommand("agy", true, "copy-mode"), 6u)
        f.runCurrent()
        // Focus starts on top-left pane 7 (not in tmux mode): exitPaneMode is a no-op.
        assertEquals(7uL, vm.keysPane())
        assertEquals(false, vm.keysPaneFacts()?.inMode)
        vm.exitPaneMode()
        f.runCurrent()
        assertTrue(f.connection.modeExits.isEmpty())
        // Switching focus to pane 8 surfaces its copy-mode facts and exits pane 8.
        vm.focusPane(8u)
        f.runCurrent()
        assertEquals(8uL, vm.keysPane())
        assertEquals(true, vm.keysPaneFacts()?.inMode)
        assertEquals("copy-mode", vm.keysPaneFacts()?.mode)
        vm.exitPaneMode()
        f.runCurrent()
        assertEquals(listOf(8uL), f.connection.modeExits)
        f.close(vm)
    }

    @Test
    fun canceledOrLateExitPaneModeDoesNotEraseAHealthyReplacement() {
        for (failure in
            listOf(
                CancellationException("cancel exit mode"),
                IllegalStateException("late exit mode"),
            )) {
            val f = TerminalFixture()
            val vm = f.create()
            f.runCurrent()
            f.service.listeners
                .single()
                .onPaneCommand(
                    6u,
                    7u,
                    PaneCommand("agy", true, "copy-mode"),
                    5u,
                )
            f.runCurrent()
            val gate = CompletableDeferred<Unit>()
            f.connection.exitModeGate = gate
            f.connection.exitModeFailure = failure
            vm.exitPaneMode()
            f.runCurrent()
            assertTrue(f.connection.exitModeStarted.isCompleted)
            f.service.listeners.single().onClosed(CloseReason.TRANSPORT_LOST)
            f.runCurrent()
            f.recover(vm)
            f.runCurrent()
            val replacement = vm.state.value
            assertTrue(replacement is TerminalUiState.Live)
            gate.complete(Unit)
            f.runCurrent()
            assertSame(replacement, vm.state.value)
            assertEquals(1, f.connection.detaches)
            assertEquals(0, f.service.connections.last().detaches)
            assertTrue(f.connection.modeExits.isEmpty())
            f.close(vm)
        }
    }

    @Test
    fun snapshotsChooseActiveWindowAndTopLeftPaneWithStableIdTiesAndFallbackTitle() {
        for (activeWindow in listOf(false, true)) {
            val f = TerminalFixture()
            val base = snapshot()
            val original = base.windows.single()
            val pane = original.panes.single()
            val chosen = pane.copy(id = 3u, x = 1u, y = 2u, paused = true)
            val candidates =
                listOf(
                    pane.copy(id = 1u, x = 0u, y = 3u),
                    pane.copy(id = 2u, x = 2u, y = 2u),
                    pane.copy(id = 4u, x = 1u, y = 2u),
                    chosen,
                )
            val selected = original.copy(active = activeWindow, panes = candidates)
            val others = original.copy(id = 9u, active = false)
            f.connection.snapshots.clear()
            f.connection.snapshots.add(
                base.copy(
                    sessionName = " ",
                    windows =
                        if (activeWindow) listOf(others, selected) else listOf(selected, others),
                ),
            )
            val vm = f.create()
            f.runCurrent()
            assertEquals(
                TerminalUiState.Live(host().address, 3u, true, FlowControlStatus.RECOVERING),
                vm.state.value,
            )
            assertSame(chosen, f.engine.replaced.single())
            vm.continuePane()
            f.runCurrent()
            assertEquals(listOf(3uL), f.connection.continues)
            f.close(vm)
        }
    }

    @Test
    fun noWindowOrNoPaneFailsWithoutPublishingAndDetachesExactlyOnce() {
        val original = snapshot()
        val missing =
            listOf(
                original.copy(windows = emptyList()),
                original.copy(
                    windows = listOf(original.windows.single().copy(panes = emptyList())),
                ),
            )
        for (snapshot in missing) {
            val f = TerminalFixture()
            f.connection.snapshots.clear()
            f.connection.snapshots.add(snapshot)
            val vm = f.create()
            f.runCurrent()
            assertEquals(
                TerminalUiState.Failed("The terminal could not be attached.", AutoRetry()),
                vm.state.value,
            )
            assertTrue(f.engine.replaced.isEmpty())
            assertEquals(1, f.connection.detaches)
            f.close(vm)
            assertEquals(1, f.connection.detaches)
        }
    }

    @Test
    fun prepareOrPublicationFailuresCannotExposePartialFrameAndDiscardOwnedBaseline() {
        for (duringPrepare in listOf(false, true)) {
            val f = TerminalFixture()
            val failure = IllegalStateException("native baseline failure")
            if (duringPrepare) f.engine.prepareFailure = failure
            else f.engine.publishFailure = failure
            val vm = f.create()
            f.runCurrent()
            assertEquals(
                TerminalUiState.Failed("The terminal could not be attached.", AutoRetry()),
                vm.state.value,
            )
            assertTrue(f.engine.replaced.isEmpty())
            assertEquals(if (duringPrepare) 0 else 1, f.engine.discarded.size)
            assertEquals(1, f.connection.detaches)
            f.close(vm)
        }
    }

    @Test
    fun rejectedEnginePublicationDoesNotReportLiveOrDiscardAnAlreadyConsumedBaseline() {
        val f = TerminalFixture()
        f.engine.publishResult = false
        val vm = f.create()
        f.runCurrent()
        assertEquals(TerminalUiState.Attaching, vm.state.value)
        assertTrue(f.engine.replaced.isEmpty())
        assertTrue(f.engine.discarded.isEmpty())
        assertEquals(PasteRequestResult.NOT_LIVE, vm.paste("blocked"))
        f.close(vm)
        assertEquals(1, f.connection.detaches)
    }

    @Test
    fun resnapshotErrorReleasesConnectionAndBlocksInputUntilExplicitRetry() {
        val f = TerminalFixture()
        val vm = f.create()
        f.runCurrent()
        f.connection.snapshotFailure = IllegalStateException("read snapshot failed")
        f.service.listeners.single().onResyncRequired()
        f.runCurrent()
        assertEquals(f.stale("Terminal output could not be resynchronized."), vm.state.value)
        assertEquals(1, f.connection.detaches)
        assertEquals(PasteRequestResult.NOT_LIVE, vm.paste("blocked"))
        f.engine.keyboard("blocked".encodeToByteArray())
        f.runCurrent()
        assertTrue(f.connection.inputs.isEmpty())
        vm.retry()
        f.runCurrent()
        assertEquals(TerminalUiState.Live("remote", 7u, false), vm.state.value)
        assertEquals(2, f.service.openCalls)
        f.close(vm)
    }

    @Test
    fun replacementCloseReasonsKeepTheStaleFrameWithTheirOwnMessage() {
        val messages =
            mapOf(
                CloseReason.DETACHED to "The replacement terminal closed before it was ready.",
                CloseReason.REMOTE_EXIT to "The tmux session closed while reconnecting.",
                CloseReason.TRANSPORT_LOST to CONNECTION_LOST,
            )
        for ((reason, message) in messages) {
            val f = TerminalFixture()
            val vm = f.createShown()
            f.runCurrent()
            val original = vm.state.value as TerminalUiState.Live
            f.service.listeners.single().onClosed(CloseReason.TRANSPORT_LOST)
            f.runCurrent()
            val pending = CompletableDeferred<Unit>()
            f.service.connections.add(FakeConnection(snapshot()).also { it.snapshotGate = pending })
            f.recover(vm)
            f.runCurrent()
            val replacement = f.service.connections.last()
            assertTrue(replacement.snapshotStarted.isCompleted)
            f.service.listeners.last().onClosed(reason)
            pending.complete(Unit)
            f.runCurrent()
            assertTrue(
                "close during replacement snapshot must preserve retryable stale frame",
                vm.state.value is TerminalUiState.Reconnecting,
            )
            val stale = vm.state.value as TerminalUiState.Reconnecting
            assertSame(original, stale.lastLive)
            assertEquals(message, stale.errorMessage)
            assertFalse(stale.inFlight)
            assertEquals(
                "only a lost transport retries by itself",
                reason == CloseReason.TRANSPORT_LOST,
                f.recoveryResults.last(),
            )
            assertEquals(1, replacement.detaches)
            assertEquals(1, f.engine.replaced.size)
            assertEquals(1, f.engine.discarded.size)
            f.close(vm)
        }
    }

    @Test
    fun lateTypedOpenFailuresCannotOverwriteAnInvalidatedTarget() {
        val failures =
            listOf(
                TntmuxException.HostKeyUnknown(firstContact(), RetryClass.NEEDS_USER),
                TntmuxException.HostKeyMismatch(
                    "old",
                    22u,
                    "ssh-ed25519",
                    listOf("old"),
                    "new",
                    RetryClass.NEEDS_USER,
                ),
                TntmuxException.HostKeyRevoked(
                    "old",
                    22u,
                    "ssh-ed25519",
                    "revoked",
                    RetryClass.NEEDS_USER,
                ),
                TntmuxException.Closed(RetryClass.FATAL),
            )
        for (failure in failures) {
            val f = TerminalFixture()
            val gate = CompletableDeferred<Unit>()
            f.service.openGate = gate
            f.service.failureAfterOpenGate = failure
            val vm = f.create()
            f.runCurrent()
            assertTrue(f.service.openStarted.isCompleted)
            // A host edit invalidates the target while the open waits.
            vm.updateHost(host().copy(address = "replacement"))
            f.runCurrent()
            val invalidated = vm.state.value
            assertEquals(TerminalUiState.Failed(HOST_CHANGED, waitsForChoice = true), invalidated)
            gate.complete(Unit)
            f.runCurrent()
            assertSame(invalidated, vm.state.value)
            assertEquals(1, f.service.openCalls)
            assertEquals(listOf(false), f.recoveryResults)
            f.close(vm)
        }
    }

    @Test
    fun reporterFailureCannotChangeSuccessfulResumeOrItsMeasuredDuration() {
        val f = TerminalFixture()
        val vm = f.createShown()
        f.runCurrent()
        f.service.listeners.single().onClosed(CloseReason.TRANSPORT_LOST)
        f.runCurrent()
        val gate = CompletableDeferred<Unit>()
        f.service.openGate = gate
        f.monotonicTime = 100
        f.recover(vm)
        f.runCurrent()
        f.monotonicTime = 250
        f.reporterFailure = IllegalStateException("logging unavailable")
        gate.complete(Unit)
        f.runCurrent()
        assertEquals(TerminalUiState.Live("remote", 7u, false), vm.state.value)
        assertEquals(150L, vm.lastResumeDurationMillis)
        assertEquals(listOf(150L), f.reportedDurations)
        assertEquals(2, f.service.openCalls)
        assertEquals(0, f.service.connections.last().detaches)
        f.close(vm)
    }

    @Test
    fun preSnapshotDeliveryCoalescesOrderedRowsAndDropsNeitherBarriersNorOtherPaneSequence() {
        val f = TerminalFixture()
        val gate = CompletableDeferred<Unit>()
        f.service.openGate = gate
        val vm = f.create()
        f.runCurrent()
        val listener = f.service.listeners.single()
        listener.onPaneDelta(7u, 6u, "a".encodeToByteArray())
        f.runCurrent()
        listener.onPaneDelta(7u, 7u, "b".encodeToByteArray())
        f.runCurrent()
        listener.onPaneTitle(8u, 999u, "")
        f.runCurrent()
        listener.onPaneDelta(99u, 9u, "other pane".encodeToByteArray())
        f.runCurrent()
        assertTrue(f.engine.replaced.isEmpty())
        assertTrue(f.engine.writes.isEmpty())
        gate.complete(Unit)
        f.runCurrent()
        assertEquals(TerminalUiState.Live("remote", 7u, false), vm.state.value)
        assertEquals(listOf("a", "b"), f.engine.writes.map(ByteArray::decodeToString))
        assertEquals(ATTACH_CAPTURES, f.connection.snapshotCalls)
        assertEquals(0, vm.retainedInboundBytesForTesting)
        listener.onPaneDelta(7u, 10u, "c".encodeToByteArray())
        f.runCurrent()
        assertEquals(listOf("a", "b", "c"), f.engine.writes.map(ByteArray::decodeToString))
        assertEquals(ATTACH_CAPTURES, f.connection.snapshotCalls)
        f.close(vm)
    }

    @Test
    fun duplicatePreSnapshotResyncRequestsProduceOneFreshReplacement() {
        val f = TerminalFixture()
        val gate = CompletableDeferred<Unit>()
        f.service.openGate = gate
        f.attachShowsOpenedScreen()
        f.connection.snapshots.add(snapshot(seed = "fresh"))
        val vm = f.create()
        f.runCurrent()
        val listener = f.service.listeners.single()
        repeat(2) {
            listener.onResyncRequired()
            f.runCurrent()
        }
        assertTrue(f.engine.replaced.isEmpty())
        gate.complete(Unit)
        f.runCurrent()
        assertEquals(ATTACH_CAPTURES + 1, f.connection.snapshotCalls)
        assertEquals(
            listOf("seed", "fresh"),
            f.engine.replaced.map { it.seedRows.single().decodeToString() },
        )
        assertEquals(TerminalUiState.Live("remote", 7u, false), vm.state.value)
        assertEquals(0, vm.retainedInboundBytesForTesting)
        f.close(vm)
    }

    @Test
    fun preSnapshotEventOverflowIsBoundedAndRequiresOneNewerBaseline() {
        val f = TerminalFixture()
        val gate = CompletableDeferred<Unit>()
        f.service.openGate = gate
        f.attachShowsOpenedScreen()
        f.connection.snapshots.add(snapshot(watermark = 1000u, seed = "fresh"))
        val vm = f.create()
        f.runCurrent()
        val listener = f.service.listeners.single()
        repeat(EVENT_CAPACITY + 2) { index ->
            listener.onPaneTitle((index + 6).toULong(), 999u, "")
            f.runCurrent()
            assertTrue(vm.retainedInboundBytesForTesting <= EVENT_BYTE_CAPACITY)
        }
        assertTrue(f.engine.replaced.isEmpty())
        gate.complete(Unit)
        f.runCurrent()
        assertEquals(ATTACH_CAPTURES + 1, f.connection.snapshotCalls)
        assertEquals("fresh", f.engine.replaced.last().seedRows.single().decodeToString())
        assertEquals(TerminalUiState.Live("remote", 7u, false), vm.state.value)
        assertEquals(0, vm.retainedInboundBytesForTesting)
        assertTrue(f.engine.writes.isEmpty())
        f.close(vm)
    }

    @Test
    fun unstableWatermarkStopsAfterEightResnapshotsAndReleasesConnectionOnce() {
        val f = TerminalFixture()
        val vm = f.create()
        f.runCurrent()
        f.service.listeners.single().onPaneDelta(7u, 8u, "gap".encodeToByteArray())
        f.runCurrent()
        assertEquals(ATTACH_CAPTURES + 8, f.connection.snapshotCalls)
        assertEquals(f.stale("Terminal output could not be resynchronized."), vm.state.value)
        assertEquals(1, f.connection.detaches)
        assertEquals(0, vm.retainedInboundBytesForTesting)
        assertTrue(f.engine.writes.isEmpty())
        assertEquals(PasteRequestResult.NOT_LIVE, vm.paste("blocked"))
        f.close(vm)
        assertEquals(1, f.connection.detaches)
    }

    @Test
    fun lateFlowControlCompletionCannotInstallSnapshotOnAReplacementConnection() {
        val f = TerminalFixture()
        val gate = CompletableDeferred<Unit>()
        f.connection.flowControlGate = gate
        val vm = f.createShown()
        f.runCurrent()
        assertTrue(f.connection.flowControlStarted.isCompleted)
        f.service.listeners.single().onClosed(CloseReason.TRANSPORT_LOST)
        f.runCurrent()
        f.recover(vm)
        f.runCurrent()
        val healthy = vm.state.value
        assertEquals(TerminalUiState.Live("remote", 7u, false), healthy)
        gate.complete(Unit)
        f.runCurrent()
        assertSame(healthy, vm.state.value)
        assertEquals(0, f.connection.snapshotCalls)
        assertEquals(1, f.connection.detaches)
        assertEquals(1, f.engine.replaced.size)
        f.close(vm)
    }

    @Test
    fun ownerCancellationDuringResnapshotCannotPublishLatePixels() {
        for (blockPreparation in listOf(false, true)) {
            val f = TerminalFixture()
            val vm = f.create()
            f.runCurrent()
            val gate = CompletableDeferred<Unit>()
            if (blockPreparation) f.engine.prepareGates.add(gate)
            else f.connection.snapshotGate = gate
            f.service.listeners.single().onResyncRequired()
            // Snapshot and preparation resist cancellation, as synchronous native calls can.
            f.scope.testScheduler.runCurrent()
            assertTrue(
                if (blockPreparation) f.engine.prepareStarted.isCompleted
                else f.connection.snapshotStarted.isCompleted,
            )
            assertEquals(ATTACH_CAPTURES + 1, f.connection.snapshotCalls)

            // A parent can cancel its controller before an explicit close callback,
            // while snapshotInstalled is still false.
            f.scope.coroutineContext[Job]!!.cancelChildren()
            f.scope.testScheduler.runCurrent()
            f.scope.advanceTimeBy(10_000)
            f.scope.testScheduler.runCurrent()

            gate.complete(Unit)
            f.runCurrent()
            assertEquals(
                "canceled owner must reject late native pixels before explicit close",
                1,
                f.engine.replaced.size,
            )
            assertEquals(if (blockPreparation) 1 else 0, f.engine.discarded.size)

            f.close(vm)
            assertEquals(1, f.connection.detaches)
            assertEquals(1, f.engine.closeCalls)
            assertEquals(1, f.engine.replaced.size)
            assertEquals(TerminalUiState.Closed(CloseReason.DETACHED), vm.state.value)
        }
    }

    @Test
    fun viewModelClearClosesEngineAndConsumersAndIsIdempotentForConnectionLease() {
        val f = TerminalFixture()
        val vm = f.create()
        f.runCurrent()
        f.close(vm)
        assertEquals(1, f.connection.detaches)
        assertEquals(1, f.engine.closeCalls)
        assertNull(f.engine.emulator.value)
        f.service.listeners.single().onPaneDelta(7u, 6u, "late".encodeToByteArray())
        vm.retry()
        vm.setPresentationForeground(false)
        f.engine.keyboard("late".encodeToByteArray())
        f.runCurrent()
        assertEquals(1, f.service.openCalls)
        assertEquals(1, f.connection.detaches)
        assertTrue(f.engine.writes.isEmpty())
        assertTrue(f.connection.inputs.isEmpty())
    }

    @Test
    fun flowControlAutoRecoversTransientAndSustainedFloodsWithoutVisibleResync() {
        val reseeds = mutableListOf<ReseedReason>()
        val f = TerminalFixture()
        val baseEnergy = f.energy
        f.energy =
            object : TileEnergy by baseEnergy {
                override fun reseed(reason: ReseedReason, bytes: Long) {
                    reseeds += reason
                }
            }
        val vm = f.create()
        f.runCurrent()
        assertEquals(listOf(2u), f.connection.flowControl)

        val listener = f.service.listeners.single()
        val replacedBeforePause = f.engine.replaced.size
        fun pauseEvent(paneId: ULong = 7u) =
            com.tntmux.ffi.StructureEvent(
                com.tntmux.ffi.StructureKind.PANE_PAUSED,
                sessionId = null,
                windowId = null,
                paneId = paneId,
                name = null,
                summary = "paused",
            )

        // Phase 1: transient %pause updates state without tearing down emulators, stays quiet
        // (RECOVERING), and auto-continues after 600 ms.
        listener.onStructure(6u, pauseEvent(), previousSequence = 5u)
        f.runCurrent()
        val recovering = vm.state.value as TerminalUiState.Live
        assertTrue(recovering.paused)
        assertEquals(FlowControlStatus.RECOVERING, recovering.flowControl)
        assertEquals(
            "pause never tears down emulators",
            replacedBeforePause,
            f.engine.replaced.size,
        )

        f.scope.advanceTimeBy(600L)
        f.monotonicTime += 600L
        f.runCurrent()
        assertEquals(listOf(7uL), f.connection.continues)

        // Simulate tmux resuming and emitting PANE_CONTINUED; record `ReseedReason.FLOW_CONTROL`
        // rather than visible resync.
        f.connection.snapshots.clear()
        f.connection.snapshots.add(snapshot(watermark = 10u, seed = "resumed", paused = false))
        listener.onStructure(
            7u,
            com.tntmux.ffi.StructureEvent(
                com.tntmux.ffi.StructureKind.PANE_CONTINUED,
                sessionId = null,
                windowId = null,
                paneId = 7u,
                name = null,
                summary = "continued",
            ),
            previousSequence = 6u,
        )
        f.runCurrent()
        assertFalse((vm.state.value as TerminalUiState.Live).paused)
        assertEquals(FlowControlStatus.NONE, (vm.state.value as TerminalUiState.Live).flowControl)
        assertFalse("auto-recovery never records visible RESYNC", ReseedReason.RESYNC in reseeds)
        assertTrue(ReseedReason.FLOW_CONTROL in reseeds)

        // Phase 2: rapid re-pause within 5 s escalates immediately to THROTTLED, refreshes via
        // refreshPausedPane every 1.5 s without :continue, backs off 4 s -> 8 s across brief
        // resume/re-pause cycles, and auto-resumes as soon as output settles.
        val frames =
            ArrayDeque(
                listOf(
                    "flood-frame-1",
                    "flood-frame-2",
                    "flood-frame-3",
                    "flood-frame-4",
                    "flood-frame-4",
                ),
            )
        var watermark = 11uL
        f.connection.onRefreshPausedPane = {
            val text = frames.removeFirstOrNull() ?: "flood-frame-4"
            val base = snapshot(watermark = watermark++, seed = text, paused = true)
            if (text == "flood-frame-1") {
                val cursor =
                    com.tntmux.ffi.CursorState(
                        x = 1u,
                        y = 0u,
                        visible = true,
                        applicationCursor = false,
                        applicationKeypad = false,
                    )
                base.copy(
                    windows =
                        base.windows.map { win ->
                            win.copy(panes = win.panes.map { it.copy(cursor = cursor) })
                        },
                )
            } else base
        }
        f.monotonicTime += 500L
        listener.onStructure(11u, pauseEvent(), previousSequence = 10u)
        f.runCurrent()
        assertEquals(
            FlowControlStatus.THROTTLED,
            (vm.state.value as TerminalUiState.Live).flowControl,
        )

        f.scope.advanceTimeBy(1_500L)
        f.monotonicTime += 1_500L
        f.runCurrent()
        assertEquals(1, f.connection.pausedRefreshes.size)
        assertEquals(1, f.connection.continues.size)
        assertEquals("flood-frame-1", f.engine.replaced.last().seedRows.single().decodeToString())

        f.scope.advanceTimeBy(1_500L)
        f.monotonicTime += 1_500L
        f.runCurrent()
        assertEquals(2, f.connection.pausedRefreshes.size)
        assertEquals(1, f.connection.continues.size)
        assertEquals("flood-frame-2", f.engine.replaced.last().seedRows.single().decodeToString())

        // Reaching 4 s while output still changes probes :continue and bumps backoff to 8 s.
        f.scope.advanceTimeBy(1_000L)
        f.monotonicTime += 1_000L
        f.runCurrent()
        assertEquals(2, f.connection.continues.size)

        // Simulate brief resume followed by rapid re-pause: preserved 8 s backoff means no probe at
        // 4 s, and two matching frames ("flood-frame-4") trigger early settle resume.
        f.connection.snapshots.clear()
        f.connection.snapshots.add(snapshot(watermark = 20u, seed = "brief-resume", paused = false))
        listener.onResyncRequired(latestSequence = 20u)
        f.runCurrent()
        assertEquals(FlowControlStatus.NONE, (vm.state.value as TerminalUiState.Live).flowControl)

        f.monotonicTime += 500L
        watermark = 22uL
        listener.onStructure(21u, pauseEvent(), previousSequence = 20u)
        f.runCurrent()
        assertEquals(
            FlowControlStatus.THROTTLED,
            (vm.state.value as TerminalUiState.Live).flowControl,
        )

        f.scope.advanceTimeBy(1_500L)
        f.monotonicTime += 1_500L
        f.runCurrent()
        assertEquals("flood-frame-3", f.engine.replaced.last().seedRows.single().decodeToString())
        assertEquals(2, f.connection.continues.size)

        f.scope.advanceTimeBy(1_500L)
        f.monotonicTime += 1_500L
        f.runCurrent()
        assertEquals("flood-frame-4", f.engine.replaced.last().seedRows.single().decodeToString())
        assertEquals(2, f.connection.continues.size)

        // At 4.5 s (past 4 s, proving backoff stayed at 8 s), the matching frame triggers a probe.
        f.scope.advanceTimeBy(1_500L)
        f.monotonicTime += 1_500L
        f.runCurrent()
        assertEquals(3, f.connection.continues.size)
        assertFalse(ReseedReason.RESYNC in reseeds)

        // Let the Phase 2 probe settle without tmux resuming; a late pause > 5 s after resume while
        // already in Phase 2 keeps THROTTLED active.
        f.scope.advanceTimeBy(600L)
        f.monotonicTime += 6_000L
        f.runCurrent()
        listener.onStructure(25u, pauseEvent(), previousSequence = 24u)
        f.runCurrent()
        assertEquals(
            FlowControlStatus.THROTTLED,
            (vm.state.value as TerminalUiState.Live).flowControl,
        )

        // After resuming and staying healthy for > 5 s, a subsequent pause starts fresh in Phase 1.
        f.connection.snapshots.clear()
        f.connection.snapshots.add(snapshot(watermark = 26u, seed = "healthy", paused = false))
        listener.onResyncRequired(latestSequence = 26u)
        f.runCurrent()
        f.monotonicTime += 6_000L
        listener.onStructure(27u, pauseEvent(), previousSequence = 26u)
        f.runCurrent()
        assertEquals(
            FlowControlStatus.RECOVERING,
            (vm.state.value as TerminalUiState.Live).flowControl,
        )

        // Backgrounding immediately cancels recovery timers (zero background wakeups).
        vm.setPresentationForeground(false)
        f.runCurrent()
        val continuesWhenHidden = f.connection.continues.size
        val refreshesWhenHidden = f.connection.pausedRefreshes.size
        f.scope.advanceTimeBy(60_000L)
        f.runCurrent()
        assertEquals(continuesWhenHidden, f.connection.continues.size)
        assertEquals(refreshesWhenHidden, f.connection.pausedRefreshes.size)

        f.close(vm)
    }

    @Test
    fun flowControlUserInputManualFallbackErrorsAndCloseCancelTimers() {
        val f = TerminalFixture()
        val vm = f.create()
        f.runCurrent()
        val listener = f.service.listeners.single()

        // Pause pane and advance past Phase 1 into THROTTLED (tmux stays paused).
        fun pauseEvent(paneId: ULong = 7u) =
            com.tntmux.ffi.StructureEvent(
                com.tntmux.ffi.StructureKind.PANE_PAUSED,
                sessionId = null,
                windowId = null,
                paneId = paneId,
                name = null,
                summary = "paused",
            )
        listener.onStructure(6u, pauseEvent(), previousSequence = 5u)
        f.runCurrent()
        f.scope.advanceTimeBy(1_200L)
        f.monotonicTime += 1_200L
        f.runCurrent()
        assertEquals(
            FlowControlStatus.THROTTLED,
            (vm.state.value as TerminalUiState.Live).flowControl,
        )
        assertEquals(1, f.connection.continues.size)

        // Typing wakes recovery immediately, and rapid follow-up keystrokes deduplicate while
        // the continue probe is in flight.
        f.engine.keyboard("a".encodeToByteArray())
        f.runCurrent()
        assertEquals(2, f.connection.continues.size)
        f.engine.keyboard("b".encodeToByteArray())
        f.runCurrent()
        assertEquals(2, f.connection.continues.size)
        f.scope.advanceTimeBy(600L)
        f.monotonicTime += 600L
        f.runCurrent()

        // Manual continuePane when tmux stays paused falls back into THROTTLED after 600 ms.
        vm.continuePane()
        f.runCurrent()
        assertEquals(3, f.connection.continues.size)
        assertEquals(
            FlowControlStatus.RECOVERING,
            (vm.state.value as TerminalUiState.Live).flowControl,
        )
        f.scope.advanceTimeBy(600L)
        f.monotonicTime += 600L
        f.runCurrent()
        assertEquals(
            FlowControlStatus.THROTTLED,
            (vm.state.value as TerminalUiState.Live).flowControl,
        )

        // Non-fatal TntmuxException rejection escalates to FAILED ("Continue output") without
        // dropping the session; typing while FAILED stays quiet until user taps Continue output.
        f.connection.refreshPausedFailure =
            TntmuxException.Rejected(
                com.tntmux.ffi.RejectionReason.COMMAND_REJECTED,
                RetryClass.FATAL,
                "refused",
            )
        f.scope.advanceTimeBy(1_500L)
        f.monotonicTime += 1_500L
        f.runCurrent()
        assertEquals(FlowControlStatus.FAILED, (vm.state.value as TerminalUiState.Live).flowControl)
        f.engine.keyboard("c".encodeToByteArray())
        f.runCurrent()
        assertEquals(3, f.connection.continues.size)

        // A non-TntmuxException failure during Phase 2 also escalates cleanly to FAILED.
        f.connection.refreshPausedFailure = IllegalStateException("unexpected refresh failure")
        vm.continuePane()
        f.runCurrent()
        f.scope.advanceTimeBy(2_100L)
        f.monotonicTime += 2_100L
        f.runCurrent()
        assertEquals(FlowControlStatus.FAILED, (vm.state.value as TerminalUiState.Live).flowControl)

        // Recovering via manual continuePane, then receiving DETACHED cancels all timers cleanly.
        f.connection.refreshPausedFailure = null
        vm.continuePane()
        f.runCurrent()
        listener.onClosed(CloseReason.DETACHED)
        f.runCurrent()
        val continuesAfterClose = f.connection.continues.size
        f.scope.advanceTimeBy(60_000L)
        f.runCurrent()
        assertEquals(continuesAfterClose, f.connection.continues.size)
        f.close(vm)

        // Stale refreshPausedPane completions (both success and error) after connection loss are
        // ignored without installing snapshots or mutating failure state.
        for (throwAfterDrop in listOf(false, true)) {
            val fStale = TerminalFixture()
            val vmStale = fStale.create()
            fStale.runCurrent()
            val staleListener = fStale.service.listeners.single()
            val refreshGate = CompletableDeferred<Unit>()
            fStale.connection.refreshPausedGate = refreshGate
            if (throwAfterDrop) {
                fStale.connection.refreshPausedFailure = IllegalStateException("late failure")
            }
            staleListener.onStructure(6u, pauseEvent(), previousSequence = 5u)
            fStale.runCurrent()
            fStale.scope.advanceTimeBy(2_700L)
            fStale.monotonicTime += 2_700L
            fStale.runCurrent()
            assertEquals(1, fStale.connection.pausedRefreshes.size)
            vmStale.updateHost(host().copy(address = "new-host"))
            fStale.runCurrent()
            val stateBeforeRelease = vmStale.state.value
            refreshGate.complete(Unit)
            fStale.runCurrent()
            assertEquals(stateBeforeRelease, vmStale.state.value)
            fStale.close(vmStale)
        }

        // Transient TntmuxException and WindowGone during recovery trigger connection recovery
        // (and typing during Phase 1 triggers an immediate probe without waiting 600 ms).
        for (failure in
            listOf<Exception>(
                TntmuxException.RetryableTransport(RetryClass.TRANSIENT),
                TntmuxException.WindowGone(RetryClass.NEEDS_USER),
            )) {
            val f2 = TerminalFixture()
            val vm2 = f2.create()
            f2.runCurrent()
            f2.connection.continueFailure = failure
            f2.service.listeners.single().onStructure(6u, pauseEvent(), previousSequence = 5u)
            f2.runCurrent()
            // Typing during Phase 1's 600 ms settle window triggers immediate probe.
            f2.engine.keyboard("x".encodeToByteArray())
            f2.runCurrent()
            assertTrue(vm2.state.value is TerminalUiState.Reconnecting)
            f2.close(vm2)
        }
    }

    @Test
    fun hidePausesBeforeReleaseRevealPinsBeforeOutputAndForegroundHideKeepsPin() {
        val f = TerminalFixture()
        val token = Any()
        val vm = f.create()
        vm.showPresentation(token)
        f.runCurrent()
        f.connection.protocolLog.clear()

        // Panning off-screen while foregrounded pauses output but keeps the window size pin.
        vm.hidePresentation(token)
        f.scope.advanceTimeBy(OutputVisibility.HIDDEN_GRACE_MILLIS + 10L)
        f.runCurrent()
        assertEquals(listOf("output:null"), f.connection.protocolLog)

        // Returning to view while foregrounded resumes output with zero sizeWindow churn.
        f.connection.protocolLog.clear()
        vm.showPresentation(token)
        f.runCurrent()
        assertEquals(listOf("output:2"), f.connection.protocolLog)

        // Backgrounding pauses output FIRST, then releases window sizing.
        f.connection.protocolLog.clear()
        vm.setPresentationForeground(false)
        f.runCurrent()
        assertEquals(listOf("output:null", "size:2:false"), f.connection.protocolLog)

        // Returning from background pins window sizing FIRST, then reveals output in one capture,
        // honoring an active fullscreen presentation grid when set.
        vm.presentGrid(TerminalGrid(120, 40))
        f.runCurrent()
        f.connection.protocolLog.clear()
        vm.setPresentationForeground(true)
        f.runCurrent()
        assertEquals(listOf("size:2:true", "output:2"), f.connection.protocolLog)
        vm.presentGrid(null)
        f.runCurrent()

        // Focusing an unknown or hidden pane is a no-op without mutating binding.
        val bindingBefore = vm.binding.value
        vm.focusPane(999u)
        f.runCurrent()
        assertEquals(bindingBefore, vm.binding.value)

        // Already-hidden foreground tile releases its retained pin when backgrounded, and a
        // background resync keeps sizing unpinned rather than re-pinning while off-screen.
        vm.hidePresentation(token)
        f.scope.advanceTimeBy(OutputVisibility.HIDDEN_GRACE_MILLIS + 10L)
        f.runCurrent()
        f.connection.protocolLog.clear()
        vm.setPresentationForeground(false)
        f.runCurrent()
        assertEquals(listOf("size:2:false"), f.connection.protocolLog)
        f.service.listeners.single().onResyncRequired(latestSequence = 9u)
        f.runCurrent()
        assertTrue(vm.outputSuspended.value)

        f.close(vm)

        // Mid-flight connection drop during output pause or pre-output pin exits reconciliation
        // cleanly without stamping appliedOutput or unconfirmedPin on the dead connection.
        val fDropHide = TerminalFixture()
        val tokenDropHide = Any()
        val vmDropHide = fDropHide.create()
        vmDropHide.showPresentation(tokenDropHide)
        fDropHide.runCurrent()
        val hideGate = CompletableDeferred<Unit>()
        fDropHide.connection.outputGate = hideGate
        vmDropHide.setPresentationForeground(false)
        fDropHide.runCurrent()
        vmDropHide.updateHost(host().copy(address = "other"))
        fDropHide.runCurrent()
        hideGate.complete(Unit)
        fDropHide.runCurrent()
        fDropHide.close(vmDropHide)

        val fDropPin = TerminalFixture()
        val tokenDropPin = Any()
        val vmDropPin = fDropPin.create()
        vmDropPin.showPresentation(tokenDropPin)
        fDropPin.runCurrent()
        vmDropPin.setPresentationForeground(false)
        fDropPin.runCurrent()
        val pinGate = CompletableDeferred<Unit>()
        fDropPin.connection.sizeGate = pinGate
        vmDropPin.setPresentationForeground(true)
        fDropPin.runCurrent()
        vmDropPin.updateHost(host().copy(address = "other"))
        fDropPin.runCurrent()
        pinGate.complete(Unit)
        fDropPin.runCurrent()
        fDropPin.close(vmDropPin)

        // Initial snapshot finishing after backgrounding pauses output and releases sizing cleanly.
        val fBgAttach = TerminalFixture()
        val bgGate = CompletableDeferred<Unit>()
        fBgAttach.connection.snapshotGate = bgGate
        val vmBgAttach = fBgAttach.create()
        fBgAttach.runCurrent()
        vmBgAttach.setPresentationForeground(false)
        fBgAttach.runCurrent()
        bgGate.complete(Unit)
        fBgAttach.runCurrent()
        assertTrue(vmBgAttach.outputSuspended.value)
        fBgAttach.close(vmBgAttach)
    }

    @Test
    fun windowSizingModesAdaptiveFocusOnlyAlwaysPinnedAndMenuOverrides() {
        // ADAPTIVE: small unfocused tile starts passive (claimWindow, zero sizeWindow), pins once
        // covering >= minViewportAreaPercent, holds pin while on screen even when shrunk, times out
        // off-screen after offscreenReleaseSeconds, cancels timer on return or background, and
        // releases immediately on backgrounding (zero background timers).
        val adaptivePolicy =
            com.tntmux.core.model.SavedWindowSizing(
                mode = com.tntmux.core.model.WindowSizingMode.ADAPTIVE,
                minViewportAreaPercent = 50,
                offscreenReleaseSeconds = 120,
            )
        val f = TerminalFixture()
        val token = Any()
        val vm = f.create()
        vm.updateSizingContext(
            TileSizingContext(
                policy = adaptivePolicy,
                focused = false,
                fullscreen = false,
                viewportAreaFraction = 0.25f,
            ),
        )
        vm.showPresentation(token)
        f.runCurrent()
        assertFalse(vm.windowPinned.value)
        assertTrue(f.connection.windowSizes.isEmpty())
        assertEquals(listOf(2uL), f.connection.claimedWindows)

        // Growing past 50% pins the window, and shrinking back to 25% holds the pin while on
        // screen.
        f.connection.protocolLog.clear()
        vm.updateSizingContext(
            TileSizingContext(
                policy = adaptivePolicy,
                focused = false,
                fullscreen = false,
                viewportAreaFraction = 0.60f,
            ),
        )
        f.runCurrent()
        assertTrue(vm.windowPinned.value)
        assertTrue(f.connection.protocolLog.contains("size:2:true"))

        f.connection.protocolLog.clear()
        vm.updateSizingContext(
            TileSizingContext(
                policy = adaptivePolicy,
                focused = false,
                fullscreen = false,
                viewportAreaFraction = 0.25f,
            ),
        )
        f.runCurrent()
        assertTrue(vm.windowPinned.value)
        assertTrue(f.connection.protocolLog.isEmpty())

        // Panning off-screen while foregrounded holds the pin until 120 s; returning before 120 s
        // cancels the timer with zero resize churn.
        vm.hidePresentation(token)
        f.scope.advanceTimeBy(OutputVisibility.HIDDEN_GRACE_MILLIS + 60_000L)
        f.runCurrent()
        assertTrue(vm.windowPinned.value)
        assertEquals(listOf("output:null"), f.connection.protocolLog)

        f.connection.protocolLog.clear()
        vm.showPresentation(token)
        f.runCurrent()
        assertTrue(vm.windowPinned.value)
        assertEquals(listOf("output:2"), f.connection.protocolLog)

        // Staying off-screen for >= 120 s releases the pin while foregrounded.
        f.connection.protocolLog.clear()
        vm.hidePresentation(token)
        f.scope.advanceTimeBy(OutputVisibility.HIDDEN_GRACE_MILLIS + 120_100L)
        f.runCurrent()
        assertFalse(vm.windowPinned.value)
        assertEquals(listOf("output:null", "size:2:false"), f.connection.protocolLog)

        // Re-showing at 25% stays passive (claims window, zero resize), then focusing pins.
        f.connection.protocolLog.clear()
        vm.showPresentation(token)
        f.runCurrent()
        assertFalse(vm.windowPinned.value)
        assertEquals(listOf("claim:2", "output:2"), f.connection.protocolLog)

        f.connection.protocolLog.clear()
        vm.updateSizingContext(
            TileSizingContext(
                policy = adaptivePolicy,
                focused = true,
                fullscreen = false,
                viewportAreaFraction = 0.25f,
            ),
        )
        f.runCurrent()
        assertTrue(vm.windowPinned.value)
        assertTrue(f.connection.protocolLog.contains("size:2:true"))

        // Follow window size unpins and claims passive edit ownership even while still focused;
        // Fit to tile pins again immediately.
        f.connection.protocolLog.clear()
        vm.followWindowSize()
        f.runCurrent()
        assertFalse(vm.windowPinned.value)
        assertEquals(listOf("size:2:false", "claim:2"), f.connection.protocolLog)

        f.connection.protocolLog.clear()
        vm.fitToTile()
        f.runCurrent()
        assertTrue(vm.windowPinned.value)
        assertTrue(f.connection.protocolLog.contains("size:2:true"))

        // Backgrounding immediately cancels any off-screen timer and releases pin (output FIRST).
        f.connection.protocolLog.clear()
        vm.setPresentationForeground(false)
        f.runCurrent()
        assertFalse(vm.windowPinned.value)
        assertEquals(listOf("output:null", "size:2:false"), f.connection.protocolLog)
        f.connection.protocolLog.clear()
        f.scope.advanceTimeBy(600_000L)
        f.runCurrent()
        assertTrue(f.connection.protocolLog.isEmpty())
        f.close(vm)

        // ADAPTIVE with offscreenReleaseSeconds = 0 releases immediately when panned off-screen.
        val fImm = TerminalFixture()
        val tokenImm = Any()
        val vmImm = fImm.create()
        val immPolicy = adaptivePolicy.copy(offscreenReleaseSeconds = 0)
        vmImm.updateSizingContext(
            TileSizingContext(
                policy = immPolicy,
                focused = true,
                fullscreen = false,
                viewportAreaFraction = 0.80f,
            ),
        )
        vmImm.showPresentation(tokenImm)
        fImm.runCurrent()
        assertTrue(vmImm.windowPinned.value)
        fImm.connection.protocolLog.clear()
        vmImm.hidePresentation(tokenImm)
        fImm.scope.advanceTimeBy(OutputVisibility.HIDDEN_GRACE_MILLIS + 10L)
        fImm.runCurrent()
        assertFalse(vmImm.windowPinned.value)
        assertEquals(listOf("output:null", "size:2:false"), fImm.connection.protocolLog)
        fImm.close(vmImm)

        // FOCUS_ONLY: unfocused tile stays passive, focusing pins, unfocusing releases + claims,
        // and explicit text stepping on a passive tile acquires the pin and resizes.
        val focusPolicy =
            com.tntmux.core.model.SavedWindowSizing(
                mode = com.tntmux.core.model.WindowSizingMode.FOCUS_ONLY,
            )
        val fFocus = TerminalFixture()
        val tokenFocus = Any()
        val vmFocus = fFocus.create()
        vmFocus.updateSizingContext(
            TileSizingContext(
                policy = focusPolicy,
                focused = false,
                fullscreen = false,
                viewportAreaFraction = 0.90f,
            ),
        )
        vmFocus.showPresentation(tokenFocus)
        fFocus.runCurrent()
        assertFalse(vmFocus.windowPinned.value)
        assertTrue(fFocus.connection.windowSizes.isEmpty())

        vmFocus.updateSizingContext(
            TileSizingContext(
                policy = focusPolicy,
                focused = true,
                fullscreen = false,
                viewportAreaFraction = 0.90f,
            ),
        )
        fFocus.runCurrent()
        assertTrue(vmFocus.windowPinned.value)

        fFocus.connection.protocolLog.clear()
        vmFocus.updateSizingContext(
            TileSizingContext(
                policy = focusPolicy,
                focused = false,
                fullscreen = false,
                viewportAreaFraction = 0.90f,
            ),
        )
        fFocus.runCurrent()
        assertFalse(vmFocus.windowPinned.value)
        assertEquals(listOf("size:2:false", "claim:2"), fFocus.connection.protocolLog)

        // Stepping text on a passive tile acquires the pin and resizes tmux, and stays pinned
        // across minor viewport changes until explicitly unpinned via Follow window size.
        vmFocus.stepText(bigger = true)
        fFocus.scope.advanceTimeBy(300L)
        fFocus.runCurrent()
        assertTrue(vmFocus.windowPinned.value)
        assertTrue(fFocus.connection.windowSizes.last().third)
        vmFocus.updateSizingContext(
            TileSizingContext(
                policy = focusPolicy,
                focused = false,
                fullscreen = false,
                viewportAreaFraction = 0.85f,
            ),
        )
        fFocus.runCurrent()
        assertTrue(vmFocus.windowPinned.value)

        // Follow window size cancels any pending debounced resize so it cannot re-pin 250 ms later.
        vmFocus.stepText(bigger = false)
        vmFocus.followWindowSize()
        fFocus.scope.advanceTimeBy(400L)
        fFocus.runCurrent()
        assertFalse(vmFocus.windowPinned.value)

        // Fullscreen exit on an unfocused FOCUS_ONLY tile releases pin without re-pinning 250 ms
        // later; retryGrid after a failed fullscreen fit on a passive tile does not crash.
        fFocus.connection.sizeFailure =
            TntmuxException.Rejected(
                com.tntmux.ffi.RejectionReason.GRID_NOT_APPLIED,
                RetryClass.NEEDS_USER,
                "rejected",
            )
        vmFocus.presentGrid(TerminalGrid(120, 40))
        fFocus.scope.advanceTimeBy(300L)
        fFocus.runCurrent()
        assertTrue(vmFocus.gridUpdate.value.error != null)
        fFocus.connection.sizeFailure = null
        vmFocus.retryGrid()
        fFocus.scope.advanceTimeBy(300L)
        fFocus.runCurrent()
        assertNull(vmFocus.gridUpdate.value.error)
        vmFocus.presentGrid(null)
        vmFocus.updateSizingContext(
            TileSizingContext(
                policy = focusPolicy,
                focused = false,
                fullscreen = false,
                viewportAreaFraction = 0.90f,
            ),
        )
        fFocus.scope.advanceTimeBy(400L)
        fFocus.runCurrent()
        assertFalse(vmFocus.windowPinned.value)
        fFocus.close(vmFocus)

        // ALWAYS_PINNED: unfocused small tile pins on attach, stays pinned off-screen in
        // foreground,
        // and releases on backgrounding.
        val alwaysPolicy =
            com.tntmux.core.model.SavedWindowSizing(
                mode = com.tntmux.core.model.WindowSizingMode.ALWAYS_PINNED,
            )
        val fAlways = TerminalFixture()
        val tokenAlways = Any()
        val vmAlways = fAlways.create()
        vmAlways.updateSizingContext(
            TileSizingContext(
                policy = alwaysPolicy,
                focused = false,
                fullscreen = false,
                viewportAreaFraction = 0.10f,
            ),
        )
        vmAlways.showPresentation(tokenAlways)
        fAlways.runCurrent()
        assertTrue(vmAlways.windowPinned.value)
        vmAlways.hidePresentation(tokenAlways)
        fAlways.scope.advanceTimeBy(OutputVisibility.HIDDEN_GRACE_MILLIS + 600_000L)
        fAlways.runCurrent()
        assertTrue(vmAlways.windowPinned.value)
        vmAlways.setPresentationForeground(false)
        fAlways.runCurrent()
        assertFalse(vmAlways.windowPinned.value)
        fAlways.close(vmAlways)
    }

    @Test
    fun windowSizingPolicyHandlesOverridesOffscreenChangesFailuresAndLivePin() {
        val adaptive = com.tntmux.core.model.SavedWindowSizing()
        val f = TerminalFixture()
        val token = Any()
        val vm = f.create()
        // Start passive (20%, unfocused) on a fresh tile (gridIntent == null) at 80x24.
        // Calling retryGrid on a passive tile with no target dimensions is a safe no-op.
        vm.updateSizingContext(
            TileSizingContext(
                policy = adaptive,
                focused = false,
                fullscreen = false,
                viewportAreaFraction = 0.20f,
            ),
        )
        vm.showPresentation(token)
        f.runCurrent()
        assertFalse(vm.windowPinned.value)
        vm.retryGrid()
        f.runCurrent()
        assertFalse(vm.windowPinned.value)

        // First focus commits gridIntent (80x24) via pinWindow path when gridIntent was null.
        vm.updateSizingContext(
            TileSizingContext(
                policy = adaptive,
                focused = true,
                fullscreen = false,
                viewportAreaFraction = 0.20f,
            ),
        )
        f.runCurrent()
        assertTrue(vm.windowPinned.value)

        // Follow window size sets PASSIVE override; staying focused while changing area keeps
        // PASSIVE, while leaving focus then regaining it clears PASSIVE and confirms the same-size
        // live pin in place without a redundant snapshot or emulator rebuild.
        vm.followWindowSize()
        f.runCurrent()
        assertFalse(vm.windowPinned.value)
        vm.updateSizingContext(
            TileSizingContext(
                policy = adaptive,
                focused = true,
                fullscreen = false,
                viewportAreaFraction = 0.25f,
            ),
        )
        f.runCurrent()
        assertFalse(vm.windowPinned.value)
        val liveEmulator = vm.frame.value!!.panes.single().engine.emulator.value
        val snapshotsBefore = f.connection.snapshotCalls
        vm.updateSizingContext(
            TileSizingContext(
                policy = adaptive,
                focused = false,
                fullscreen = false,
                viewportAreaFraction = 0.20f,
            ),
        )
        f.runCurrent()
        assertFalse(vm.windowPinned.value)
        vm.updateSizingContext(
            TileSizingContext(
                policy = adaptive,
                focused = true,
                fullscreen = false,
                viewportAreaFraction = 0.20f,
            ),
        )
        f.runCurrent()
        assertTrue(vm.windowPinned.value)
        assertEquals(snapshotsBefore, f.connection.snapshotCalls)
        assertSame(liveEmulator, vm.frame.value!!.panes.single().engine.emulator.value)

        // Follow window size -> fullscreen also clears PASSIVE and re-pins.
        vm.followWindowSize()
        f.runCurrent()
        assertFalse(vm.windowPinned.value)
        vm.updateSizingContext(
            TileSizingContext(
                policy = adaptive,
                focused = true,
                fullscreen = true,
                viewportAreaFraction = 1f,
            ),
        )
        f.runCurrent()
        assertTrue(vm.windowPinned.value)

        // Fullscreen tile hidden in foreground under ADAPTIVE (even with 0 s off-screen release)
        // stays pinned without arming an off-screen timer.
        vm.updateSizingContext(
            TileSizingContext(
                policy = adaptive.copy(offscreenReleaseSeconds = 0),
                focused = true,
                fullscreen = true,
                viewportAreaFraction = 1f,
            ),
        )
        f.runCurrent()
        assertTrue(vm.windowPinned.value)
        vm.hidePresentation(token)
        f.scope.advanceTimeBy(OutputVisibility.HIDDEN_GRACE_MILLIS + 1_000L)
        f.runCurrent()
        assertTrue(vm.windowPinned.value)
        vm.showPresentation(token)
        f.runCurrent()

        // Debounced stepText on a passive tile is not clobbered by a same-size live focus pin
        // arriving before the 250 ms debounce expires.
        vm.updateSizingContext(
            TileSizingContext(
                policy = adaptive,
                focused = false,
                fullscreen = false,
                viewportAreaFraction = 0.20f,
            ),
        )
        f.runCurrent()
        vm.followWindowSize()
        f.runCurrent()
        assertFalse(vm.windowPinned.value)
        val gridBeforeStep = vm.frame.value!!.grid
        vm.stepText(bigger = true)
        vm.updateSizingContext(
            TileSizingContext(
                policy = adaptive,
                focused = true,
                fullscreen = false,
                viewportAreaFraction = 0.20f,
            ),
        )
        f.scope.advanceTimeBy(300L)
        f.runCurrent()
        assertTrue(vm.windowPinned.value)
        assertTrue(vm.frame.value!!.grid != gridBeforeStep)

        // Back to desktop passive -> applySavedGridIntent clears PASSIVE and pins/resizes to
        // 100x30.
        vm.updateSizingContext(
            TileSizingContext(
                policy = adaptive,
                focused = false,
                fullscreen = false,
                viewportAreaFraction = 0.20f,
            ),
        )
        f.runCurrent()
        vm.followWindowSize()
        f.runCurrent()
        assertFalse(vm.windowPinned.value)
        vm.applySavedGridIntent(TerminalGrid(100, 30))
        f.scope.advanceTimeBy(300L)
        f.runCurrent()
        assertTrue(vm.windowPinned.value)
        assertEquals(
            com.tntmux.ffi.WindowGrid(100u, 30u),
            f.connection.windowSizes.last().second,
        )

        // Different-size passive -> pinned transition: another client resizes tmux to 80x24 while
        // passive, then Fit to tile re-pins and reseeds to saved 100x30.
        vm.followWindowSize()
        f.runCurrent()
        f.connection.snapshots.clear()
        f.connection.snapshots.add(snapshot())
        f.service.listeners.last().onResyncRequired(6u)
        f.runCurrent()
        assertEquals(TerminalGrid(80, 24), vm.frame.value!!.grid)
        vm.fitToTile()
        f.runCurrent()
        assertTrue(vm.windowPinned.value)
        assertEquals(TerminalGrid(100, 30), vm.frame.value!!.grid)

        // Explicit Fit to tile in ADAPTIVE clears PINNED override when panned off-screen, arms
        // off-screen timer, re-arms on duration change, cancels on ALWAYS_PINNED, and releases
        // immediately if updated to 0 s while hidden.
        vm.hidePresentation(token)
        f.scope.advanceTimeBy(OutputVisibility.HIDDEN_GRACE_MILLIS + 1_000L)
        f.runCurrent()
        assertTrue(vm.windowPinned.value)
        // Re-arming with the same duration keeps the existing timer without restarting it.
        vm.updateSizingContext(
            TileSizingContext(
                policy = adaptive.copy(offscreenReleaseSeconds = 30),
                focused = false,
                fullscreen = false,
                viewportAreaFraction = 0f,
            ),
        )
        f.runCurrent()
        vm.updateSizingContext(
            TileSizingContext(
                policy = adaptive.copy(minViewportAreaPercent = 60, offscreenReleaseSeconds = 30),
                focused = false,
                fullscreen = false,
                viewportAreaFraction = 0f,
            ),
        )
        f.runCurrent()
        vm.updateSizingContext(
            TileSizingContext(
                policy =
                    com.tntmux.core.model.SavedWindowSizing(
                        mode = com.tntmux.core.model.WindowSizingMode.ALWAYS_PINNED,
                    ),
                focused = false,
                fullscreen = false,
                viewportAreaFraction = 0f,
            ),
        )
        f.scope.advanceTimeBy(60_000L)
        f.runCurrent()
        assertTrue(vm.windowPinned.value)
        // Explicit Fit to tile while hidden under ADAPTIVE cancels the off-screen timer, and
        // hiding a Fit-to-tile FOCUS_ONLY tile preserves its PINNED override.
        vm.fitToTile()
        f.runCurrent()
        assertTrue(vm.windowPinned.value)
        vm.updateSizingContext(
            TileSizingContext(
                policy = adaptive.copy(offscreenReleaseSeconds = 0),
                focused = false,
                fullscreen = false,
                viewportAreaFraction = 0f,
            ),
        )
        f.runCurrent()
        assertTrue(vm.windowPinned.value)
        vm.followWindowSize()
        f.runCurrent()
        assertFalse(vm.windowPinned.value)

        // Focus-only tile with Fit to tile hidden off-screen does not clear PINNED override.
        val fFocusPin = TerminalFixture()
        val tokenFocusPin = Any()
        val vmFocusPin = fFocusPin.create()
        vmFocusPin.updateSizingContext(
            TileSizingContext(
                policy =
                    com.tntmux.core.model.SavedWindowSizing(
                        mode = com.tntmux.core.model.WindowSizingMode.FOCUS_ONLY,
                    ),
                focused = false,
                fullscreen = false,
                viewportAreaFraction = 0.20f,
            ),
        )
        vmFocusPin.showPresentation(tokenFocusPin)
        fFocusPin.runCurrent()
        vmFocusPin.fitToTile()
        fFocusPin.runCurrent()
        assertTrue(vmFocusPin.windowPinned.value)
        vmFocusPin.hidePresentation(tokenFocusPin)
        fFocusPin.scope.advanceTimeBy(OutputVisibility.HIDDEN_GRACE_MILLIS + 10L)
        fFocusPin.runCurrent()
        assertTrue(vmFocusPin.windowPinned.value)
        // Applying a saved grid intent while hidden and passive does not acquire a pin off-screen.
        vmFocusPin.followWindowSize()
        fFocusPin.runCurrent()
        vmFocusPin.applySavedGridIntent(TerminalGrid(90, 28))
        fFocusPin.scope.advanceTimeBy(300L)
        fFocusPin.runCurrent()
        assertFalse(vmFocusPin.windowPinned.value)
        // stepText while fullscreen presentation active returns false (no-op).
        vmFocusPin.showPresentation(tokenFocusPin)
        fFocusPin.runCurrent()
        vmFocusPin.presentGrid(TerminalGrid(120, 40))
        vmFocusPin.stepText(bigger = true)
        fFocusPin.close(vmFocusPin)

        // Background fitToTile is a no-op; closed fitToTile/followWindowSize are no-ops.
        vm.setPresentationForeground(false)
        f.runCurrent()
        vm.fitToTile()
        f.runCurrent()
        assertFalse(vm.windowPinned.value)
        f.close(vm)
        vm.fitToTile()
        vm.followWindowSize()

        // Passive claim retries `BusyReason.SIZING_PENDING`, switching windows from passive
        // releases the claim via unpin, and a live sizing sync failure publishes a typed failure.
        val fBusy = TerminalFixture()
        val tokenBusy = Any()
        val vmBusy = fBusy.create()
        fBusy.connection.claimFailure =
            TntmuxException.Busy(com.tntmux.ffi.BusyReason.SIZING_PENDING, RetryClass.TRANSIENT)
        vmBusy.updateSizingContext(
            TileSizingContext(
                policy = adaptive,
                focused = false,
                fullscreen = false,
                viewportAreaFraction = 0.10f,
            ),
        )
        vmBusy.showPresentation(tokenBusy)
        fBusy.scope.advanceTimeBy(150L)
        fBusy.runCurrent()
        assertTrue(fBusy.connection.claimedWindows.isNotEmpty())
        fBusy.connection.claimFailure = null
        fBusy.scope.advanceTimeBy(300L)
        fBusy.runCurrent()
        assertTrue(vmBusy.state.value is TerminalUiState.Live)
        assertFalse(vmBusy.windowPinned.value)

        fBusy.connection.snapshots.clear()
        fBusy.connection.snapshots.add(
            snapshot()
                .copy(
                    windows =
                        listOf(
                            snapshot().windows.single(),
                            snapshot()
                                .windows
                                .single()
                                .copy(
                                    id = 9u,
                                    name = "second",
                                    active = false,
                                    panes =
                                        listOf(
                                            snapshot()
                                                .windows
                                                .single()
                                                .panes
                                                .single()
                                                .copy(id = 19u),
                                        ),
                                ),
                        ),
                ),
        )
        fBusy.service.listeners.last().onResyncRequired(6u)
        fBusy.runCurrent()
        // Explicit Follow window size sets PASSIVE; selectWindow clears PASSIVE and releases the
        // old passive claim via unpin.
        vmBusy.followWindowSize()
        fBusy.runCurrent()
        fBusy.connection.protocolLog.clear()
        assertTrue(vmBusy.selectWindow(9u))
        fBusy.runCurrent()
        assertEquals(9uL, vmBusy.binding.value?.windowId)
        assertTrue(fBusy.connection.protocolLog.contains("size:2:false"))

        // Generic sizing failure (non-TargetLoss) and WindowGone both publish typed failures.
        val fGenericErr = TerminalFixture()
        val tokenGenericErr = Any()
        val vmGenericErr = fGenericErr.create()
        vmGenericErr.updateSizingContext(
            TileSizingContext(
                policy = adaptive,
                focused = false,
                fullscreen = false,
                viewportAreaFraction = 0.10f,
            ),
        )
        vmGenericErr.showPresentation(tokenGenericErr)
        fGenericErr.runCurrent()
        fGenericErr.connection.sizeFailure =
            TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
        vmGenericErr.fitToTile()
        fGenericErr.runCurrent()
        assertTrue(vmGenericErr.state.value is TerminalUiState.Reconnecting)
        fGenericErr.close(vmGenericErr)

        fBusy.connection.sizeFailure = TntmuxException.WindowGone(RetryClass.NEEDS_USER)
        vmBusy.fitToTile()
        fBusy.runCurrent()
        assertEquals(TargetLoss.WINDOW, vmBusy.state.value.lostTarget)
        fBusy.close(vmBusy)

        // Additional edge-case coverage: passive hide/reveal reuses claim without re-claiming,
        // entering fullscreen clears PASSIVE override even when focus did not change, live pin
        // falls back to snapshot when frame grid or confirmed size differs, and background
        // stepText does not force a PINNED override.
        val fEdge = TerminalFixture()
        val tokenEdge = Any()
        val vmEdge = fEdge.create()
        val passiveContext =
            TileSizingContext(
                policy = adaptive,
                focused = false,
                fullscreen = false,
                viewportAreaFraction = 0.10f,
            )
        // Updating sizing context before snapshotInstalled is a safe no-op.
        vmEdge.updateSizingContext(passiveContext)
        vmEdge.showPresentation(tokenEdge)
        fEdge.runCurrent()
        assertFalse(vmEdge.windowPinned.value)
        assertEquals(1, fEdge.connection.claimedWindows.size)

        // Hide and reveal while staying passive: claimWindow sees existing claim and returns early.
        vmEdge.hidePresentation(tokenEdge)
        fEdge.scope.advanceTimeBy(OutputVisibility.HIDDEN_GRACE_MILLIS + 10L)
        fEdge.runCurrent()
        vmEdge.showPresentation(tokenEdge)
        fEdge.runCurrent()
        assertFalse(vmEdge.windowPinned.value)
        assertEquals(1, fEdge.connection.claimedWindows.size)

        // Deferred resize while visible respects !canAcquirePin if switched to PASSIVE before the
        // debounce fires, and entering fullscreen without changing focus clears PASSIVE and pins.
        vmEdge.applySavedGridIntent(TerminalGrid(100, 30))
        vmEdge.followWindowSize()
        fEdge.scope.advanceTimeBy(300L)
        fEdge.runCurrent()
        assertFalse(vmEdge.windowPinned.value)
        vmEdge.updateSizingContext(passiveContext.copy(fullscreen = true))
        fEdge.runCurrent()
        // Saved grid (100x30) differed from live frame (80x24): confirmLivePin returned false and
        // reconciled via active.snapshot().
        assertTrue(vmEdge.windowPinned.value)

        // Release back to passive, then stepText in background does not acquire a PINNED override.
        vmEdge.updateSizingContext(passiveContext)
        vmEdge.followWindowSize()
        fEdge.runCurrent()
        assertFalse(vmEdge.windowPinned.value)
        vmEdge.setPresentationForeground(false)
        fEdge.runCurrent()
        vmEdge.stepText(bigger = true)
        fEdge.scope.advanceTimeBy(300L)
        fEdge.runCurrent()
        assertFalse(vmEdge.windowPinned.value)

        // Arm off-screen release timer, then switch policy to immediate release (0 s) while hidden
        // and leased so wantsOffscreenReleaseTimer returns false and releases right away.
        vmEdge.setPresentationForeground(true)
        vmEdge.updateSizingContext(passiveContext.copy(focused = true))
        fEdge.runCurrent()
        assertTrue(vmEdge.windowPinned.value)
        vmEdge.hidePresentation(tokenEdge)
        fEdge.scope.advanceTimeBy(OutputVisibility.HIDDEN_GRACE_MILLIS + 10L)
        fEdge.runCurrent()
        assertTrue(vmEdge.windowPinned.value)
        vmEdge.updateSizingContext(
            passiveContext.copy(policy = adaptive.copy(offscreenReleaseSeconds = 0)),
        )
        fEdge.runCurrent()
        assertFalse(vmEdge.windowPinned.value)

        // Deferred saved-grid resize while hidden (outputWanted == false), while visible passive
        // (!shouldPinWindow()), and while visible with PINNED override (canAcquirePin == true).
        vmEdge.setPresentationForeground(false)
        fEdge.runCurrent()
        vmEdge.applySavedGridIntent(TerminalGrid(110, 32))
        vmEdge.setPresentationForeground(true)
        fEdge.scope.advanceTimeBy(300L)
        fEdge.runCurrent()
        assertFalse(vmEdge.windowPinned.value)
        vmEdge.setPresentationForeground(false)
        fEdge.runCurrent()
        vmEdge.applySavedGridIntent(TerminalGrid(112, 34))
        vmEdge.showPresentation(tokenEdge)
        vmEdge.setPresentationForeground(true)
        fEdge.scope.advanceTimeBy(300L)
        fEdge.runCurrent()
        assertFalse(vmEdge.windowPinned.value)
        // Visible and unleased: applySavedGridIntent sets PINNED override so debounce acquires pin
        // via canAcquirePin == true.
        vmEdge.applySavedGridIntent(TerminalGrid(114, 35))
        fEdge.scope.advanceTimeBy(300L)
        fEdge.runCurrent()
        assertTrue(vmEdge.windowPinned.value)

        // Updating sizing context synchronously after setPresentationForeground(false) while still
        // leased hits wantsOffscreenReleaseTimer() with presentationForeground == false.
        vmEdge.setPresentationForeground(false)
        vmEdge.updateSizingContext(passiveContext.copy(viewportAreaFraction = 0.25f))
        fEdge.runCurrent()
        assertFalse(vmEdge.windowPinned.value)

        // Transport loss leaves snapshotInstalled == true and connection == null:
        // updateSizingContext
        // exits cleanly at connection == null.
        fEdge.service.listeners.last().onClosed(CloseReason.TRANSPORT_LOST)
        fEdge.runCurrent()
        vmEdge.updateSizingContext(passiveContext.copy(focused = true))

        fEdge.close(vmEdge)
        // Updating sizing context after route close is a no-op.
        vmEdge.updateSizingContext(passiveContext.copy(focused = true))

        // Race coverage for reconcileSizingPolicy(): stale generation / no-op under eventMutex,
        // close during pinKnownWindow, close during releaseHiddenSize, close during size failure,
        // close during fallback active.snapshot(), and unpin with neither lease nor claim.
        fun makePassiveFixture(): Pair<TerminalFixture, TerminalController> {
            val fx = TerminalFixture()
            val ctrl = fx.create()
            ctrl.updateSizingContext(passiveContext)
            ctrl.showPresentation(Any())
            fx.runCurrent()
            assertFalse(ctrl.windowPinned.value)
            return fx to ctrl
        }

        // 1. Both branches of reconcileSizingPolicy() become no-ops before eventMutex is acquired.
        run {
            val (fx, ctrl) = makePassiveFixture()
            val gate = CompletableDeferred<Unit>()
            fx.connection.snapshotGate = gate
            fx.service.listeners.last().onResyncRequired(5u)
            fx.runCurrent()
            ctrl.updateSizingContext(passiveContext.copy(focused = true))
            ctrl.updateSizingContext(passiveContext)
            gate.complete(Unit)
            fx.runCurrent()
            assertFalse(ctrl.windowPinned.value)
            fx.close(ctrl)
        }

        // 2. Transport loss while sizingSyncJob waits on eventMutex hits !isCurrentConnection on
        // entry.
        run {
            val (fx, ctrl) = makePassiveFixture()
            val gate = CompletableDeferred<Unit>()
            fx.connection.snapshotGate = gate
            fx.service.listeners.last().onResyncRequired(5u)
            fx.runCurrent()
            ctrl.fitToTile()
            fx.service.listeners.last().onClosed(CloseReason.TRANSPORT_LOST)
            fx.connection.snapshotGate = null
            gate.complete(Unit)
            fx.runCurrent()
            fx.close(ctrl)
        }

        // 3. Transport loss while pinKnownWindow suspends on sizeGate hits !isCurrentConnection
        // after pin.
        run {
            val (fx, ctrl) = makePassiveFixture()
            val gate = CompletableDeferred<Unit>()
            fx.connection.sizeGate = gate
            ctrl.fitToTile()
            fx.runCurrent()
            fx.service.listeners.last().onClosed(CloseReason.TRANSPORT_LOST)
            fx.connection.sizeGate = null
            gate.complete(Unit)
            fx.runCurrent()
            fx.close(ctrl)
        }

        // 4. Transport loss while pinKnownWindow fails hits !isCurrentConnection in catch.
        run {
            val (fx, ctrl) = makePassiveFixture()
            val gate = CompletableDeferred<Unit>()
            fx.connection.sizeGate = gate
            fx.connection.sizeFailure = TntmuxException.RetryableTransport(RetryClass.TRANSIENT)
            ctrl.fitToTile()
            fx.runCurrent()
            fx.service.listeners.last().onClosed(CloseReason.TRANSPORT_LOST)
            fx.connection.sizeGate = null
            gate.complete(Unit)
            fx.runCurrent()
            fx.close(ctrl)
        }

        // 5. Transport loss while releaseHiddenSize suspends on sizeGate hits !isCurrentConnection
        // after release.
        run {
            val (fx, ctrl) = makePassiveFixture()
            ctrl.fitToTile()
            fx.runCurrent()
            assertTrue(ctrl.windowPinned.value)
            val gate = CompletableDeferred<Unit>()
            fx.connection.sizeGate = gate
            ctrl.followWindowSize()
            fx.runCurrent()
            fx.service.listeners.last().onClosed(CloseReason.TRANSPORT_LOST)
            fx.connection.sizeGate = null
            gate.complete(Unit)
            fx.runCurrent()
            fx.close(ctrl)
        }

        // 6. Transport loss while fallback active.snapshot() is in flight hits installSnapshot
        // returning false.
        run {
            val (fx, ctrl) = makePassiveFixture()
            ctrl.setPresentationForeground(false)
            fx.runCurrent()
            ctrl.applySavedGridIntent(TerminalGrid(104, 29))
            ctrl.setPresentationForeground(true)
            fx.runCurrent()
            val gate = CompletableDeferred<Unit>()
            fx.connection.snapshotGate = gate
            ctrl.fitToTile()
            fx.runCurrent()
            fx.service.listeners.last().onClosed(CloseReason.TRANSPORT_LOST)
            fx.connection.snapshotGate = null
            gate.complete(Unit)
            fx.runCurrent()
            fx.close(ctrl)
        }

        // 7. Switching windows while neither leased nor claimed hits WindowSizing.unpin target ==
        // null.
        run {
            val fx = TerminalFixture()
            val win2 =
                snapshot()
                    .windows
                    .single()
                    .copy(
                        id = 9u,
                        name = "second",
                        active = false,
                        panes = listOf(snapshot().windows.single().panes.single().copy(id = 19u)),
                    )
            fx.connection.snapshots.clear()
            fx.connection.snapshots.add(
                snapshot().copy(windows = listOf(snapshot().windows.single(), win2)),
            )
            val ctrl = fx.create()
            ctrl.updateSizingContext(passiveContext)
            // Start without showing presentation: neither leased nor claimed.
            fx.runCurrent()
            assertFalse(ctrl.windowPinned.value)
            assertTrue(ctrl.selectWindow(9u))
            fx.runCurrent()
            assertEquals(9uL, ctrl.binding.value?.windowId)
            fx.close(ctrl)
        }
    }
}
