package com.tntmux.feature.sessions

import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.model.SavedHost
import com.tntmux.core.testing.SessionListingFixtures
import com.tntmux.core.testing.host
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

abstract class SessionListingTestBase : SessionListingFixtures() {

    protected suspend fun awaitContent(
        viewModel: SessionListViewModel,
        predicate: (SessionListUiState.Content) -> Boolean = { true },
    ): SessionListUiState.Content =
        withTimeout(1_000) {
            viewModel.state.first { it is SessionListUiState.Content && predicate(it) }
        }
            as SessionListUiState.Content

    protected suspend fun awaitFailure(viewModel: SessionListViewModel): SessionListUiState.Failed =
        withTimeout(1_000) { viewModel.state.first { it is SessionListUiState.Failed } }
            as SessionListUiState.Failed
}

internal data class ListingDeferredRequest(
    val host: SavedHost,
    val result: CompletableDeferred<Result<List<SessionSummary>>> = CompletableDeferred(),
)

internal class ListingDeferredSessionService : SessionService {
    val requests = mutableListOf<ListingDeferredRequest>()
    val callCount: Int
        get() = requests.size

    override suspend fun listSessions(host: SavedHost): List<SessionSummary> {
        val request = ListingDeferredRequest(host)
        requests += request
        return request.result.await().getOrThrow()
    }
}

internal class ListingStubbornSessionService : SessionService {
    val oldStarted = CompletableDeferred<Unit>()
    val releaseOld = CompletableDeferred<Unit>()
    val oldReturning = CompletableDeferred<Unit>()
    val newStarted = CompletableDeferred<Unit>()
    val releaseNew = CompletableDeferred<Unit>()
    val addresses = mutableListOf<String>()

    override suspend fun listSessions(host: SavedHost): List<SessionSummary> {
        addresses += host.address
        return if (host.address == "old-host") {
            oldStarted.complete(Unit)
            withContext(NonCancellable) { releaseOld.await() }
            oldReturning.complete(Unit)
            listOf(SessionSummary(1u, "old", 1u, 0u, null))
        } else {
            newStarted.complete(Unit)
            releaseNew.await()
            listOf(SessionSummary(2u, "new", 1u, 0u, null))
        }
    }
}

internal class ListingClearStubbornSessionService : SessionService {
    val started = CompletableDeferred<Unit>()
    val cancellationObserved = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val returned = CompletableDeferred<Unit>()

    override suspend fun listSessions(host: SavedHost): List<SessionSummary> {
        started.complete(Unit)
        try {
            release.await()
        } catch (_: CancellationException) {
            cancellationObserved.complete(Unit)
            withContext(NonCancellable) { release.await() }
        }
        returned.complete(Unit)
        return listOf(SessionSummary(3u, "late", 1u, 0u, null))
    }
}
