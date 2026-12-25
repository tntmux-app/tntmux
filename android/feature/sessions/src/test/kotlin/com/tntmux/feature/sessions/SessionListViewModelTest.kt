package com.tntmux.feature.sessions

import androidx.lifecycle.ViewModelStore
import com.tntmux.core.connections.SessionFailureKind
import com.tntmux.core.connections.SessionListFailure
import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.testing.SessionListTestTrust
import com.tntmux.core.testing.host
import com.tntmux.core.testing.unavailableSessionRecovery
import com.tntmux.core.ui.UiMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Test

class SessionListViewModelTest : SessionListingTestBase() {

    @Test
    fun viewModelInitialSuccessEmptyAndEveryFailureTerminate(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val success =
                SessionListViewModel(
                    savedHost(),
                    SessionService { listOf(summary(1u, "alpha")) },
                    scope,
                    trustService = SessionListTestTrust,
                    recoverConnections = ::unavailableSessionRecovery,
                )
            assertEquals(
                listOf("alpha"),
                awaitContent(success).sessions.map(SessionSummary::displayName),
                "initial success",
            )

            val empty =
                SessionListViewModel(
                    savedHost(),
                    SessionService { emptyList() },
                    scope,
                    trustService = SessionListTestTrust,
                    recoverConnections = ::unavailableSessionRecovery,
                )
            assertEquals(
                emptyList<SessionSummary>(),
                awaitContent(empty).sessions,
                "empty is content",
            )

            SessionFailureKind.entries.forEach { kind ->
                val failed =
                    SessionListViewModel(
                        savedHost(),
                        SessionService { throw SessionListFailure(kind) },
                        scope,
                        trustService = SessionListTestTrust,
                        recoverConnections = ::unavailableSessionRecovery,
                    )
                val state = awaitFailure(failed)
                assertEquals(kind, state.kind, "failure kind terminated")
                assertTrue(
                    (state.message as UiMessage.Literal).value.isNotBlank(),
                    "failure message blank",
                )
            }

            val unexpected =
                SessionListViewModel(
                    savedHost(),
                    SessionService { throw IllegalStateException("raw secret") },
                    scope,
                    trustService = SessionListTestTrust,
                    recoverConnections = ::unavailableSessionRecovery,
                )
            val state = awaitFailure(unexpected)
            assertEquals(SessionFailureKind.INTERNAL, state.kind, "unexpected VM failure")
            assertFalse(
                (state.message as UiMessage.Literal).value.contains("secret"),
                "VM leaked unexpected error",
            )

            val retryService = ListingDeferredSessionService()
            val retrying =
                SessionListViewModel(
                    savedHost(),
                    retryService,
                    scope,
                    trustService = SessionListTestTrust,
                    recoverConnections = ::unavailableSessionRecovery,
                )
            retryService.requests
                .single()
                .result
                .complete(
                    Result.failure(SessionListFailure(SessionFailureKind.CONNECTION)),
                )
            assertEquals(
                SessionFailureKind.CONNECTION,
                awaitFailure(retrying).kind,
                "initial retry setup",
            )
            retrying.retry()
            retryService.requests[1]
                .result
                .complete(Result.success(listOf(summary(7u, "recovered"))))
            assertEquals(
                "recovered",
                awaitContent(retrying).sessions.single().displayName,
                "initial retry",
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun refreshIsSingleFlightRetainsContentAndRecoversAfterFailure(): Unit = runBlocking {
        val service = ListingDeferredSessionService()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val viewModel =
                SessionListViewModel(
                    savedHost(),
                    service,
                    scope,
                    trustService = SessionListTestTrust,
                    recoverConnections = ::unavailableSessionRecovery,
                )
            val initial = service.requests.single()
            assertTrue(
                viewModel.state.value is SessionListUiState.Loading,
                "initial state not loading",
            )
            initial.result.complete(Result.success(listOf(summary(1u, "alpha"))))
            awaitContent(viewModel)

            viewModel.refresh()
            val refresh = service.requests[1]
            val refreshing = viewModel.state.value as SessionListUiState.Content
            assertTrue(refreshing.refreshing, "refresh indicator missing")
            assertEquals(
                listOf("alpha"),
                refreshing.sessions.map { it.displayName },
                "refresh dropped content",
            )
            viewModel.refresh()
            assertEquals(2, service.callCount, "overlapping refresh was not single-flight")

            refresh.result.complete(
                Result.failure(SessionListFailure(SessionFailureKind.CONNECTION)),
            )
            val retained = awaitContent(viewModel) { it.refreshError != null }
            assertEquals(
                listOf("alpha"),
                retained.sessions.map { it.displayName },
                "failed refresh lost content",
            )
            assertFalse(retained.refreshing, "failed refresh left spinner")

            viewModel.dismissRefreshError()
            assertEquals(
                null,
                (viewModel.state.value as SessionListUiState.Content).refreshError,
                "dismiss notice",
            )
            viewModel.refresh()
            service.requests[2]
                .result
                .complete(
                    Result.success(listOf(summary(1u, "alpha"), summary(2u, "beta"))),
                )
            val recovered = awaitContent(viewModel) { it.sessions.size == 2 }
            assertEquals(
                listOf("alpha", "beta"),
                recovered.sessions.map { it.displayName },
                "refresh recovery",
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun hostUpdateInvalidatesCancellationResistantOldResult(): Unit = runBlocking {
        val service = ListingStubbornSessionService()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val oldHost = savedHost(id = "stable", address = "old-host")
            val newHost = oldHost.copy(address = "new-host", port = 2200)
            val viewModel =
                SessionListViewModel(
                    oldHost,
                    service,
                    scope,
                    trustService = SessionListTestTrust,
                    recoverConnections = ::unavailableSessionRecovery,
                )
            withTimeout(1_000) { service.oldStarted.await() }

            viewModel.updateHost(newHost)
            withTimeout(1_000) { service.newStarted.await() }
            service.releaseNew.complete(Unit)
            val fresh = awaitContent(viewModel) { it.sessions.singleOrNull()?.displayName == "new" }
            assertEquals("new", fresh.sessions.single().displayName, "new host result")
            assertEquals(newHost, fresh.host, "content host identity")

            service.releaseOld.complete(Unit)
            withTimeout(1_000) { service.oldReturning.await() }
            yield()
            val finalState = viewModel.state.value as SessionListUiState.Content
            assertEquals("new", finalState.sessions.single().displayName, "stale host result won")
            assertEquals(listOf("old-host", "new-host"), service.addresses, "host update calls")

            viewModel.updateHost(newHost)
            yield()
            assertEquals(2, service.addresses.size, "equal host triggered redundant reload")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun clearingViewModelStoreCancelsAndInvalidatesLateResult(): Unit = runBlocking {
        val service = ListingClearStubbornSessionService()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val store = ViewModelStore()
        try {
            val viewModel =
                SessionListViewModel(
                    savedHost(),
                    service,
                    scope,
                    trustService = SessionListTestTrust,
                    recoverConnections = ::unavailableSessionRecovery,
                )
            store.put("session-list", viewModel)
            withTimeout(1_000) { service.started.await() }
            assertTrue(
                viewModel.state.value is SessionListUiState.Loading,
                "clear setup not loading",
            )

            store.clear()
            assertTrue(!scope.isActive, "clearing the view model ends the scope it was given")
            withTimeout(1_000) { service.cancellationObserved.await() }
            service.release.complete(Unit)
            withTimeout(1_000) { service.returned.await() }
            yield()

            assertTrue(
                viewModel.state.value is SessionListUiState.Loading,
                "cancellation-resistant result published after ViewModelStore.clear()",
            )
        } finally {
            scope.cancel()
        }
    }
}
