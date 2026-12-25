package com.tntmux.feature.sessions

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import com.tntmux.core.connections.SessionFailureKind
import com.tntmux.core.connections.SessionListFailure
import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.SessionTrustHardFail
import com.tntmux.core.connections.SessionTrustRequired
import com.tntmux.core.connections.userMessage
import com.tntmux.core.testing.SessionListTestTrust
import com.tntmux.core.testing.host
import com.tntmux.core.testing.stateExpect
import com.tntmux.core.testing.stateHost
import com.tntmux.core.testing.unavailableSessionRecovery
import com.tntmux.core.ui.UiMessage
import com.tntmux.ffi.HostKeyFirstContact
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionListStateTest {
    @Test
    fun inlineFailureObserversCannotReenterOwnedRequestsOrImplicitlyPin() = runTest {
        val failures =
            listOf(
                SessionTrustRequired(stateContact),
                SessionTrustHardFail("old-host", 22u, "ssh-ed25519", listOf("old"), "new", false),
                SessionListFailure(SessionFailureKind.AUTHENTICATION),
            )
        for (failure in failures) {
            val fixture = StateSessionFixture(backgroundScope)
            fixture.list = { throw failure }
            val vm = fixture.create()
            val observed = mutableListOf<SessionListUiState>()
            val observer =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    vm.state.collect { state ->
                        if (state != SessionListUiState.Loading) {
                            observed += state
                            vm.retry()
                            vm.refresh()
                            vm.routeEntered()
                            vm.acceptHostKey()
                        }
                    }
                }
            runCurrent()
            val expected =
                when (failure) {
                    is SessionTrustRequired ->
                        SessionListUiState.TrustPrompt(stateHost, stateContact)
                    is SessionTrustHardFail -> SessionListUiState.TrustHardFail(stateHost, failure)
                    else ->
                        SessionListUiState.Failed(
                            stateHost,
                            SessionFailureKind.AUTHENTICATION,
                            UiMessage.Literal(SessionFailureKind.AUTHENTICATION.userMessage()),
                        )
                }
            assertEquals(listOf(expected), observed)
            assertEquals(expected, vm.state.value)
            assertEquals(listOf(stateHost), fixture.requests)
            assertTrue(fixture.trust.accepted.isEmpty())
            observer.cancel()
            fixture.list = { listOf(stateSummary) }
            vm.refresh()
            runCurrent()
            assertEquals(
                SessionListUiState.Content(stateHost, listOf(stateSummary)),
                vm.state.value,
            )
            assertEquals(listOf(stateHost, stateHost), fixture.requests)
            assertEquals(listOf("list", "list"), fixture.effects)
            assertTrue(fixture.trust.accepted.isEmpty())
        }
    }

    @Test
    fun inlinePinCompletionCannotLoseOwnershipOfTheSuspendingRetry() = runTest {
        val inlineScope =
            CoroutineScope(
                backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler),
            )
        val fixture = StateSessionFixture(inlineScope)
        val gate = CompletableDeferred<Unit>()
        fixture.list = { throw SessionTrustRequired(stateContact) }
        val vm = fixture.create()
        assertEquals(SessionListUiState.TrustPrompt(stateHost, stateContact), vm.state.value)
        fixture.list = {
            gate.await()
            listOf(stateSummary)
        }
        vm.acceptHostKey()
        assertEquals(SessionListUiState.Loading, vm.state.value)
        vm.retry()
        vm.refresh()
        val requestsWhileBlocked = fixture.requests.toList()
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf(stateHost, stateHost), requestsWhileBlocked)
        assertEquals(listOf(stateContact), fixture.trust.accepted)
        assertEquals(SessionListUiState.Content(stateHost, listOf(stateSummary)), vm.state.value)
    }

    @Test
    fun inlineListingsKeepTrustRetryRefreshAndHostReplacementConsistent() = runTest {
        val inlineScope =
            CoroutineScope(
                backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler),
            )
        val fixture = StateSessionFixture(inlineScope)
        val hard = SessionTrustHardFail("old-host", 22u, "ssh-ed25519", listOf("old"), "new", false)
        fixture.list = { throw hard }
        val vm = fixture.create()
        assertEquals(SessionListUiState.TrustHardFail(stateHost, hard), vm.state.value)
        fixture.list = { throw SessionTrustRequired(stateContact) }
        vm.routeEntered()
        assertEquals(SessionListUiState.TrustPrompt(stateHost, stateContact), vm.state.value)
        fixture.list = { listOf(stateSummary) }
        vm.acceptHostKey()
        assertEquals(SessionListUiState.Content(stateHost, listOf(stateSummary)), vm.state.value)
        vm.retry()
        vm.refresh()
        val replacement = stateHost.copy(id = "replacement", address = "replacement")
        vm.updateHost(replacement)
        assertEquals(SessionListUiState.Content(replacement, listOf(stateSummary)), vm.state.value)
        assertEquals(
            listOf(stateHost, stateHost, stateHost, stateHost, stateHost, replacement),
            fixture.requests,
        )
        assertEquals(listOf(stateContact), fixture.trust.accepted)
    }

    @Test
    fun trustPromptRequiresExplicitAcceptanceAndRoutesRetryHardFailures() = runTest {
        val fixture = StateSessionFixture(backgroundScope)
        fixture.list = { throw SessionTrustRequired(stateContact) }
        val vm = fixture.create()
        runCurrent()
        assertEquals(SessionListUiState.TrustPrompt(stateHost, stateContact), vm.state.value)
        vm.routeEntered()
        vm.updateHost(stateHost)
        runCurrent()
        assertEquals(1, fixture.requests.size)
        assertEquals(emptyList<HostKeyFirstContact>(), fixture.trust.accepted)
        vm.cancelHostKey()
        val cancelled = vm.state.value as SessionListUiState.Failed
        assertEquals(SessionFailureKind.AUTHENTICATION, cancelled.kind)
        assertEquals(UiMessage.Resource(R.string.sessions_cancelled), cancelled.message)
        vm.cancelHostKey()
        vm.acceptHostKey()
        assertEquals(cancelled, vm.state.value)
        assertTrue(fixture.trust.accepted.isEmpty())

        val hard = SessionTrustHardFail("other", 2222u, "ssh-ed25519", listOf("old"), "new", true)
        fixture.list = { throw hard }
        vm.retry()
        runCurrent()
        assertEquals(SessionListUiState.TrustHardFail(stateHost, hard), vm.state.value)
        vm.acceptHostKey()
        assertTrue(fixture.trust.accepted.isEmpty())
        fixture.list = { listOf(stateSummary) }
        vm.routeEntered()
        runCurrent()
        assertEquals(SessionListUiState.Content(stateHost, listOf(stateSummary)), vm.state.value)
        vm.routeEntered()
        runCurrent()
        assertEquals(3, fixture.requests.size)
    }

    @Test
    fun pinAcceptanceIsSingleFlightAndRetriesOnlyAfterItCompletes() = runTest {
        for (newPin in listOf(false, true)) {
            val fixture = StateSessionFixture(backgroundScope)
            fixture.list = { throw SessionTrustRequired(stateContact) }
            val gate = CompletableDeferred<Unit>()
            fixture.trust.acceptAction = {
                gate.await()
                newPin
            }
            val vm = fixture.create()
            runCurrent()
            vm.acceptHostKey()
            runCurrent()
            vm.acceptHostKey()
            vm.retry()
            vm.refresh()
            assertEquals(SessionListUiState.Loading, vm.state.value)
            assertEquals(listOf(stateContact), fixture.trust.accepted)
            assertEquals(1, fixture.requests.size)
            fixture.list = { listOf(stateSummary) }
            gate.complete(Unit)
            runCurrent()
            assertEquals(
                SessionListUiState.Content(stateHost, listOf(stateSummary)),
                vm.state.value,
            )
            assertEquals(listOf(stateHost, stateHost), fixture.requests)
        }
    }

    @Test
    fun pinFailuresStayExplicit() = runTest {
        val fixture = StateSessionFixture(backgroundScope)
        fixture.list = { throw SessionTrustRequired(stateContact) }
        val vm = fixture.create()
        runCurrent()
        fixture.trust.acceptAction = { throw IllegalStateException("private pin path") }
        vm.acceptHostKey()
        runCurrent()
        val failed = vm.state.value as SessionListUiState.Failed
        assertEquals(SessionFailureKind.INTERNAL, failed.kind)
        assertEquals(UiMessage.Resource(R.string.sessions_pin_failed), failed.message)
        assertEquals(1, fixture.requests.size)
        fixture.list = { listOf(stateSummary) }
        vm.retry()
        runCurrent()
        assertEquals(SessionListUiState.Content(stateHost, listOf(stateSummary)), vm.state.value)
    }

    @Test
    fun oldPinCompletionOrFailureCannotReplaceNewHostOrClearItsActiveRequest() = runTest {
        for (failure in
            listOf<Exception?>(
                null,
                IllegalStateException("old pin failure"),
                CancellationException("old cancel"),
            )) {
            val fixture = StateSessionFixture(backgroundScope)
            val oldGate = CompletableDeferred<Unit>()
            val newGate = CompletableDeferred<Unit>()
            fixture.list = { host ->
                if (host.id == stateHost.id) throw SessionTrustRequired(stateContact)
                newGate.await()
                listOf(stateSummary)
            }
            fixture.trust.acceptAction = {
                withContext(NonCancellable) { oldGate.await() }
                failure?.let { throw it }
                true
            }
            val vm = fixture.create()
            runCurrent()
            vm.acceptHostKey()
            runCurrent()
            val replacement = stateHost.copy(id = "replacement", address = "new-host")
            vm.updateHost(replacement)
            runCurrent()
            oldGate.complete(Unit)
            runCurrent()
            assertEquals(SessionListUiState.Loading, vm.state.value)
            vm.retry()
            vm.refresh()
            runCurrent()
            assertEquals(listOf(stateHost, replacement), fixture.requests)
            newGate.complete(Unit)
            runCurrent()
            assertEquals(
                SessionListUiState.Content(replacement, listOf(stateSummary)),
                vm.state.value,
            )
            assertEquals(listOf(stateContact), fixture.trust.accepted)
        }
    }

    @Test
    fun cancellationDuringPinningNeverBecomesAFailedStateAndAllowsExplicitRetry() = runTest {
        val fixture = StateSessionFixture(backgroundScope)
        fixture.list = { throw SessionTrustRequired(stateContact) }
        fixture.trust.acceptAction = { throw CancellationException("cancelled") }
        val vm = fixture.create()
        runCurrent()
        vm.acceptHostKey()
        runCurrent()
        assertEquals(SessionListUiState.Loading, vm.state.value)
        fixture.list = { listOf(stateSummary) }
        vm.retry()
        runCurrent()
        assertEquals(SessionListUiState.Content(stateHost, listOf(stateSummary)), vm.state.value)
    }

    @Test
    fun everyLateFailureTypeIsIgnoredAfterHostReplacement() = runTest {
        val failures =
            listOf(
                SessionTrustRequired(stateContact),
                SessionTrustHardFail("old", 22u, "ssh-ed25519", listOf("expected"), "got", false),
                SessionListFailure(SessionFailureKind.AUTHENTICATION),
                IllegalStateException("old unexpected details"),
            )
        for (failure in failures) {
            val fixture = StateSessionFixture(backgroundScope)
            val gate = CompletableDeferred<Unit>()
            fixture.list = { host ->
                if (host == stateHost) {
                    withContext(NonCancellable) { gate.await() }
                    throw failure
                }
                listOf(stateSummary)
            }
            val vm = fixture.create()
            runCurrent()
            val replacement = stateHost.copy(id = "new", address = "new-host")
            vm.updateHost(replacement)
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            assertEquals(
                SessionListUiState.Content(replacement, listOf(stateSummary)),
                vm.state.value,
            )
            assertEquals(listOf(stateHost, replacement), fixture.requests)
        }
    }

    @Test
    fun closedConnectionRecoveryMustFinishBeforeAnotherListingAndCanBeRetried() = runTest {
        val fixture = StateSessionFixture(backgroundScope)
        fixture.list = { throw SessionListFailure(SessionFailureKind.CLOSED) }
        val vm = fixture.create()
        runCurrent()
        fixture.trust.suspendAction = { throw IllegalStateException("private boundary error") }
        vm.retry()
        runCurrent()
        assertEquals(SessionFailureKind.CLOSED, (vm.state.value as SessionListUiState.Failed).kind)
        assertEquals(1, fixture.requests.size)
        val gate = CompletableDeferred<Unit>()
        fixture.trust.suspendAction = { gate.await() }
        fixture.list = { listOf(stateSummary) }
        vm.refresh()
        runCurrent()
        vm.retry()
        vm.refresh()
        assertEquals(1, fixture.requests.size)
        gate.complete(Unit)
        runCurrent()
        assertEquals(SessionListUiState.Content(stateHost, listOf(stateSummary)), vm.state.value)
        assertEquals(listOf("list", "suspend", "suspend", "list"), fixture.effects)
    }

    @Test
    fun missingBoundaryAndBoundaryCancellationDoNotAttemptListing() = runTest {
        val fixture = StateSessionFixture(backgroundScope)
        fixture.list = { throw SessionListFailure(SessionFailureKind.CLOSED) }
        val vm = fixture.create(withRecovery = false)
        runCurrent()
        vm.retry()
        runCurrent()
        assertEquals(SessionFailureKind.CLOSED, (vm.state.value as SessionListUiState.Failed).kind)
        assertEquals(1, fixture.requests.size)
        val closed = vm.state.value
        vm.refresh()
        runCurrent()
        assertEquals(closed, vm.state.value)
        assertEquals(1, fixture.requests.size)
        assertEquals(listOf("list"), fixture.effects)
        val withRecovery = fixture.create()
        runCurrent()
        fixture.trust.suspendAction = { throw CancellationException("cancel boundary") }
        withRecovery.retry()
        runCurrent()
        assertEquals(SessionListUiState.Loading, withRecovery.state.value)
        assertEquals(2, fixture.requests.size)
    }

    @Test
    fun refreshFailureRetainsExactContentAndDismissOnlyClearsItsMessage() = runTest {
        val fixture = StateSessionFixture(backgroundScope)
        val vm = fixture.create()
        vm.dismissRefreshError()
        vm.cancelHostKey()
        vm.acceptHostKey()
        vm.retry()
        vm.refresh()
        runCurrent()
        assertEquals(1, fixture.requests.size)
        fixture.list = { throw IllegalStateException("private raw error") }
        vm.refresh()
        runCurrent()
        val failure = vm.state.value as SessionListUiState.Content
        assertEquals(listOf(stateSummary), failure.sessions)
        assertEquals(stateHost, failure.host)
        assertEquals(SessionFailureKind.INTERNAL, failure.refreshFailureKind)
        assertEquals(SessionFailureKind.INTERNAL.userMessage(), failure.refreshError)
        assertFalse(failure.refreshing)
        vm.dismissRefreshError()
        assertEquals(failure.copy(refreshError = null), vm.state.value)
        fixture.list = { throw SessionListFailure(SessionFailureKind.CLOSED) }
        vm.refresh()
        runCurrent()
        fixture.list = { listOf(stateSummary) }
        vm.refresh()
        runCurrent()
        assertEquals(1, fixture.trust.suspensions)
        assertEquals(SessionListUiState.Content(stateHost, listOf(stateSummary)), vm.state.value)
    }

    @Test
    fun realFactoryCreatesOwnedScopeAndRejectsWrongModelType() = runTest {
        Dispatchers.setMain(kotlinx.coroutines.test.StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val factory =
                SessionListViewModelFactory(
                    stateHost,
                    SessionService { listOf(stateSummary) },
                    trustService = SessionListTestTrust,
                    recoverConnections = ::unavailableSessionRecovery,
                )
            val vm = factory.create(SessionListViewModel::class.java, CreationExtras.Empty)
            store.put("sessions", vm)
            runCurrent()
            assertEquals(
                SessionListUiState.Content(stateHost, listOf(stateSummary)),
                vm.state.value,
            )
            stateExpect<IllegalArgumentException> {
                factory.create(StateOtherViewModel::class.java, CreationExtras.Empty)
            }
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }
}
