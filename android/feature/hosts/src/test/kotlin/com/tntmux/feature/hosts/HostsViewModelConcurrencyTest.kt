package com.tntmux.feature.hosts

import com.tntmux.core.data.HostRepository
import com.tntmux.core.discovery.DeviceSuggestion
import com.tntmux.core.discovery.DiscoveryFailure
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.HostDraft
import com.tntmux.core.model.HostField
import com.tntmux.core.model.SavedHost
import com.tntmux.core.ui.UiMessage
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Test

class HostsViewModelConcurrencyTest : HostCatalogTestBase() {

    @Test
    fun viewModelTransitions(): Unit = runBlocking {
        val hosts = CatalogInMemoryHostRepository()
        val tokens = CatalogInMemoryTokenRepository()
        val discovery = CatalogFakeDiscovery()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val viewModel =
                HostsViewModel(
                    hosts,
                    tokens,
                    CatalogInMemoryPasswordRepository(),
                    discovery,
                    CatalogNoDeviceKeys,
                    scope,
                )
            awaitReady(viewModel)

            val invalidHost = viewModel.submitHost(validDraft(address = "ssh://bad"))
            assertTrue(invalidHost is SaveResult.Failed, "invalid submit should fail")
            assertTrue(
                HostField.ADDRESS in (invalidHost as SaveResult.Failed).fieldErrors,
                "invalid submit should retain field errors",
            )
            assertEquals(0, hosts.snapshot().hosts.size, "invalid submit wrote")

            assertEquals(SaveResult.Saved, viewModel.submitHost(validDraft()), "valid submit")
            val added = awaitReady(viewModel) { it.hosts.size == 1 }
            assertEquals("devbox", added.hosts.single().address, "host add transition")

            viewModel.toggleFavorite(added.hosts.single())
            val favorite = awaitReady(viewModel) { it.hosts.singleOrNull()?.favorite == true }
            assertTrue(favorite.hosts.single().favorite, "favorite transition")

            viewModel.discover()
            val missing = awaitReady(viewModel) { it.discovery is DiscoveryUi.MissingToken }
            assertTrue(missing.hosts.isNotEmpty(), "missing token discarded content")

            tokens.saveToken("secret")
            awaitReady(viewModel) { it.tokenConfigured }
            discovery.result =
                listOf(
                    DeviceSuggestion("suggested", "beta", "beta.tail.ts.net", "linux", emptyList()),
                )
            viewModel.discover()
            val suggested = awaitReady(viewModel) { it.suggestions.size == 1 }
            assertEquals(
                "beta.tail.ts.net",
                suggested.suggestions.single().address,
                "discovery success",
            )

            val suggestion = suggested.suggestions.single()
            assertEquals(
                SaveResult.Saved,
                viewModel.submitHost(
                    HostDraft(
                        displayName = suggestion.displayName,
                        address = suggestion.address,
                        user = "tntmux",
                    ),
                ),
                "explicit suggestion acceptance",
            )
            val accepted = awaitReady(viewModel) { it.hosts.size == 2 }
            assertEquals(0, accepted.suggestions.size, "accepted suggestion remained unsaved")

            discovery.failure = DiscoveryFailure.Network()
            viewModel.discover()
            val failed = awaitReady(viewModel) { it.discovery is DiscoveryUi.Failed }
            assertEquals(2, failed.hosts.size, "discovery failure discarded hosts")

            assertEquals(SaveResult.Saved, viewModel.clearToken(), "clear token result")
            val cleared = awaitReady(viewModel) { !it.tokenConfigured }
            assertEquals(0, cleared.suggestions.size, "clear token retained suggestions")
        } finally {
            scope.cancel()
        }

        val failingScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val failingRepository =
                object : HostRepository {
                    override val catalog: Flow<HostCatalog> = flow {
                        throw IOException("catalog corrupt")
                    }

                    override suspend fun snapshot(): HostCatalog =
                        throw IOException("catalog corrupt")

                    override suspend fun upsert(host: SavedHost) = Unit

                    override suspend fun delete(id: String) = Unit

                    override suspend fun setFavorite(id: String, favorite: Boolean) = Unit
                }
            val failed =
                HostsViewModel(
                    failingRepository,
                    CatalogInMemoryTokenRepository(),
                    CatalogInMemoryPasswordRepository(),
                    CatalogFakeDiscovery(),
                    CatalogNoDeviceKeys,
                    failingScope,
                )
            val state = withTimeout(1_000) { failed.state.first { it is HostsUiState.Failed } }
            assertTrue(state is HostsUiState.Failed, "load error did not terminate")
        } finally {
            failingScope.cancel()
        }
    }

    @Test
    fun saveFailuresStayExplicit(): Unit = runBlocking {
        val hosts = CatalogInMemoryHostRepository()
        val tokens = CatalogInMemoryTokenRepository()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            hosts.upsert(saved("existing", "Existing", "duplicate"))
            val viewModel =
                HostsViewModel(
                    hosts,
                    tokens,
                    CatalogInMemoryPasswordRepository(),
                    CatalogFakeDiscovery(),
                    CatalogNoDeviceKeys,
                    scope,
                )
            awaitReady(viewModel)

            val duplicate =
                viewModel.submitHost(
                    validDraft(displayName = "Draft retained", address = "duplicate"),
                )
            assertEquals(
                SaveResult.Failed(
                    UiMessage.Literal("A host with this address, port, and user already exists"),
                ),
                duplicate,
                "duplicate failure should be actionable",
            )
            assertEquals(1, hosts.snapshot().hosts.size, "duplicate host was persisted")

            val invalidToken = viewModel.saveToken("token\nheader")
            assertTrue(invalidToken is SaveResult.Failed, "invalid token should report failure")
            assertEquals(0, tokens.saveCalls, "invalid token reached the repository")

            val failingHosts =
                object : HostRepository {
                    override val catalog: Flow<HostCatalog> = MutableStateFlow(HostCatalog())

                    override suspend fun snapshot(): HostCatalog = HostCatalog()

                    override suspend fun upsert(host: SavedHost): Unit =
                        throw IOException("disk full")

                    override suspend fun delete(id: String) = Unit

                    override suspend fun setFavorite(id: String, favorite: Boolean) = Unit
                }
            val failingHostViewModel =
                HostsViewModel(
                    failingHosts,
                    tokens,
                    CatalogInMemoryPasswordRepository(),
                    CatalogFakeDiscovery(),
                    CatalogNoDeviceKeys,
                    scope,
                )
            awaitReady(failingHostViewModel)
            val storageFailure = failingHostViewModel.submitHost(validDraft())
            assertEquals(
                SaveResult.Failed(UiMessage.Resource(R.string.hosts_save_failed)),
                storageFailure,
                "storage failure should remain attached to the dialog result",
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun tokenMutationInvalidatesStaleDiscovery(): Unit = runBlocking {
        val replacementTokens = CatalogInMemoryTokenRepository().apply { saveToken("old-token") }
        val replacementDiscovery = CatalogStubbornDiscovery()
        val replacementScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val viewModel =
                HostsViewModel(
                    CatalogInMemoryHostRepository(),
                    replacementTokens,
                    CatalogInMemoryPasswordRepository(),
                    replacementDiscovery,
                    CatalogNoDeviceKeys,
                    replacementScope,
                )
            awaitReady(viewModel) { it.tokenConfigured }
            viewModel.discover()
            withTimeout(1_000) { replacementDiscovery.firstStarted.await() }

            assertEquals(
                SaveResult.Saved,
                viewModel.saveToken("new-token"),
                "replacement token save",
            )
            replacementDiscovery.releaseFirst.complete(Unit)
            withTimeout(1_000) { replacementDiscovery.firstReturning.await() }
            yield()
            val afterReplacement = awaitReady(viewModel) { it.discovery is DiscoveryUi.Idle }
            assertEquals(
                emptyList<DeviceSuggestion>(),
                afterReplacement.suggestions,
                "stale results resurrected",
            )

            viewModel.discover()
            val fresh =
                awaitReady(viewModel) {
                    it.suggestions.singleOrNull()?.address == "fresh.tail.ts.net"
                }
            assertEquals(
                "fresh.tail.ts.net",
                fresh.suggestions.single().address,
                "new discovery did not start",
            )
            assertEquals(
                listOf("old-token", "new-token"),
                replacementDiscovery.tokens,
                "wrong token generation",
            )
        } finally {
            replacementScope.cancel()
        }

        val clearTokens = CatalogInMemoryTokenRepository().apply { saveToken("clear-me") }
        val clearDiscovery = CatalogStubbornDiscovery()
        val clearScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val viewModel =
                HostsViewModel(
                    CatalogInMemoryHostRepository(),
                    clearTokens,
                    CatalogInMemoryPasswordRepository(),
                    clearDiscovery,
                    CatalogNoDeviceKeys,
                    clearScope,
                )
            awaitReady(viewModel) { it.tokenConfigured }
            viewModel.discover()
            withTimeout(1_000) { clearDiscovery.firstStarted.await() }

            assertEquals(SaveResult.Saved, viewModel.clearToken(), "clear token save")
            clearDiscovery.releaseFirst.complete(Unit)
            withTimeout(1_000) { clearDiscovery.firstReturning.await() }
            yield()
            val cleared = awaitReady(viewModel) { !it.tokenConfigured }
            assertEquals(
                emptyList<DeviceSuggestion>(),
                cleared.suggestions,
                "cleared token resurrected results",
            )
            assertTrue(
                cleared.discovery is DiscoveryUi.Idle,
                "stale discovery overwrote idle state",
            )

            viewModel.discover()
            val missing = awaitReady(viewModel) { it.discovery is DiscoveryUi.MissingToken }
            assertEquals(
                emptyList<DeviceSuggestion>(),
                missing.suggestions,
                "missing-token discovery leaked stale data",
            )
        } finally {
            clearScope.cancel()
        }
    }

    @Test
    fun discoveryCannotStartDuringBlockedTokenMutation(): Unit = runBlocking {
        suspend fun exercise(clear: Boolean) {
            val tokens = CatalogBlockingTokenRepository("old-token")
            val discovery = CatalogRecordingDiscovery()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val viewModel =
                    HostsViewModel(
                        CatalogInMemoryHostRepository(),
                        tokens,
                        CatalogInMemoryPasswordRepository(),
                        discovery,
                        CatalogNoDeviceKeys,
                        scope,
                    )
                awaitReady(viewModel) { it.tokenConfigured }

                val mutation = async {
                    if (clear) viewModel.clearToken() else viewModel.saveToken("new-token")
                }
                withTimeout(1_000) {
                    if (clear) tokens.clearStarted.await() else tokens.saveStarted.await()
                }

                viewModel.discover()
                yield()
                assertEquals(
                    emptyList<String>(),
                    discovery.tokens,
                    "discovery read a token mid-mutation",
                )

                if (clear) tokens.releaseClear.complete(Unit) else tokens.releaseSave.complete(Unit)
                assertEquals(SaveResult.Saved, mutation.await(), "blocked token mutation result")
                yield()
                assertEquals(
                    emptyList<String>(),
                    discovery.tokens,
                    "mid-mutation discovery published late",
                )
            } finally {
                scope.cancel()
            }
        }

        exercise(clear = false)
        exercise(clear = true)

        val serializedTokens = CatalogBlockingTokenRepository("old-token")
        val serializedScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val viewModel =
                HostsViewModel(
                    CatalogInMemoryHostRepository(),
                    serializedTokens,
                    CatalogInMemoryPasswordRepository(),
                    CatalogRecordingDiscovery(),
                    CatalogNoDeviceKeys,
                    serializedScope,
                )
            awaitReady(viewModel) { it.tokenConfigured }
            val save = async { viewModel.saveToken("replacement") }
            withTimeout(1_000) { serializedTokens.saveStarted.await() }
            val clear = async { viewModel.clearToken() }
            yield()
            assertFalse(
                serializedTokens.clearStarted.isCompleted,
                "clear mutation overlapped blocked token save",
            )
            serializedTokens.releaseSave.complete(Unit)
            assertEquals(SaveResult.Saved, save.await(), "serialized save result")
            withTimeout(1_000) { serializedTokens.clearStarted.await() }
            serializedTokens.releaseClear.complete(Unit)
            assertEquals(SaveResult.Saved, clear.await(), "serialized clear result")
        } finally {
            serializedScope.cancel()
        }
    }
}
