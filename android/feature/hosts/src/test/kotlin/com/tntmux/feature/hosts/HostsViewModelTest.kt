package com.tntmux.feature.hosts

import androidx.lifecycle.ViewModelStore
import com.tntmux.core.connections.TokenSecurityException
import com.tntmux.core.data.HostRepository
import com.tntmux.core.discovery.DeviceSuggestion
import com.tntmux.core.discovery.DiscoveryFailure
import com.tntmux.core.discovery.DiscoveryService
import com.tntmux.core.keyvault.DeviceKeyInfo
import com.tntmux.core.keyvault.DeviceKeys
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.toDraft
import com.tntmux.core.secrets.PasswordRepository
import com.tntmux.core.secrets.TokenRepository
import com.tntmux.core.ui.UiMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HostsViewModelTest {
    @Test
    fun oneSidedSettingsEmissionsNeverPublishHalfLoadedReadyState() = runTest {
        val fixture = HostStateFixture()
        val catalogGate = CompletableDeferred<Unit>()
        fixture.hosts.beforeCatalog = { catalogGate.await() }
        val vm = fixture.create(backgroundScope)
        runCurrent()
        vm.showNotice(UiMessage.Literal("Awaiting catalog"))
        fixture.tokens.configured.value = false
        runCurrent()
        assertEquals(HostsUiState.Loading, vm.state.value)
        catalogGate.complete(Unit)
        runCurrent()
        val first = vm.state.value as HostsUiState.Ready
        assertEquals(listOf(hostStateHost), first.hosts)
        assertFalse(first.tokenConfigured)
        assertEquals(UiMessage.Literal("Awaiting catalog"), first.notice)
        fixture.tokens.configured.value = true
        runCurrent()
        assertEquals(first.copy(tokenConfigured = true), vm.state.value)
        vm.retryLoad()
        vm.showNotice(UiMessage.Literal("Reloading settings"))
        assertEquals(HostsUiState.Loading, vm.state.value)
        runCurrent()
        assertEquals(
            first.copy(tokenConfigured = true, notice = UiMessage.Literal("Reloading settings")),
            vm.state.value,
        )
        assertEquals(2, fixture.hosts.collections)
    }

    @Test
    fun failedTokenRemovalKeepsCredentialAndReleasesDiscoveryOwnership() = runTest {
        val fixture = HostStateFixture()
        val vm = fixture.create(backgroundScope)
        runCurrent()
        fixture.tokens.clearFailure = IllegalStateException("private storage detail")
        assertEquals(
            SaveResult.Failed(UiMessage.Resource(R.string.hosts_token_clear_failed)),
            vm.clearToken(),
        )
        val failed = vm.state.value as HostsUiState.Ready
        assertTrue(failed.tokenConfigured)
        assertNull(failed.notice)
        assertTrue(failed.suggestions.isEmpty())
        vm.discover()
        runCurrent()
        assertEquals(listOf("old-token"), fixture.discoveryTokens)
        assertEquals(
            listOf(hostStateSuggestion),
            (vm.state.value as HostsUiState.Ready).suggestions,
        )
        fixture.tokens.clearFailure = null
        assertEquals(SaveResult.Saved, vm.clearToken())
        runCurrent()
        val cleared = vm.state.value as HostsUiState.Ready
        assertFalse(cleared.tokenConfigured)
        assertTrue(cleared.suggestions.isEmpty())
        assertEquals(UiMessage.Resource(R.string.hosts_token_cleared), cleared.notice)
    }

    @Test
    fun retryReopensFailedObservationWithoutPublishingPartiallyLoadedState() = runTest {
        for (message in listOf<String?>(null, "storage unavailable")) {
            val fixture = HostStateFixture()
            fixture.hosts.loadFailure = Exception(message)
            val vm = fixture.create(backgroundScope)
            vm.showNotice(UiMessage.Literal("before load"))
            runCurrent()
            assertEquals(
                HostsUiState.Failed(
                    message?.let(UiMessage::Literal)
                        ?: UiMessage.Resource(R.string.hosts_load_failed),
                ),
                vm.state.value,
            )
            fixture.hosts.loadFailure = null
            vm.retryLoad()
            assertEquals(HostsUiState.Loading, vm.state.value)
            runCurrent()
            assertEquals(listOf(hostStateHost), (vm.state.value as HostsUiState.Ready).hosts)
            assertEquals(2, fixture.hosts.collections)
            vm.showNotice(UiMessage.Literal("Saved by another route"))
            assertEquals(
                UiMessage.Literal("Saved by another route"),
                (vm.state.value as HostsUiState.Ready).notice,
            )
            vm.dismissNotice()
            assertNull((vm.state.value as HostsUiState.Ready).notice)
        }
    }

    @Test
    fun favoriteAndDeleteFailuresDoNotClaimSuccessOrClearAnotherHostsPassword() = runTest {
        val fixture = HostStateFixture()
        val vm = fixture.create(backgroundScope)
        runCurrent()
        fixture.hosts.favoriteAction = { _, _ -> throw IllegalStateException("disk") }
        vm.toggleFavorite(hostStateHost)
        runCurrent()
        assertEquals(listOf(hostStateHost.id to true), fixture.hosts.favorites)
        assertEquals(
            UiMessage.Resource(R.string.hosts_favorite_failed),
            (vm.state.value as HostsUiState.Ready).notice,
        )
        assertEquals(listOf(hostStateHost), (vm.state.value as HostsUiState.Ready).hosts)
        vm.dismissNotice()
        fixture.hosts.favoriteAction = { _, _ -> throw CancellationException("cancelled") }
        vm.toggleFavorite(hostStateHost.copy(favorite = true))
        runCurrent()
        assertEquals(hostStateHost.id to false, fixture.hosts.favorites.last())
        assertNull((vm.state.value as HostsUiState.Ready).notice)

        // The password goes before the host, since nothing could clear it once the host is gone. A
        // host that then
        // stays gets its password back.
        fixture.passwords.stored = "pw"
        fixture.hosts.deleteAction = { throw IllegalStateException("disk") }
        assertEquals(
            SaveResult.Failed(UiMessage.Resource(R.string.hosts_remove_failed)),
            vm.deleteHost(hostStateHost),
        )
        assertEquals(listOf(hostStateHost.id), fixture.passwords.cleared)
        assertEquals(listOf(hostStateHost.id to "pw"), fixture.passwords.saved)
        fixture.passwords.cleared.clear()
        fixture.hosts.deleteAction = {
            throw AssertionError("host deleted though its password stayed")
        }
        fixture.passwords.clearFailure = IllegalStateException("password store")
        assertEquals(
            SaveResult.Failed(UiMessage.Resource(R.string.hosts_remove_failed)),
            vm.deleteHost(hostStateHost),
        )
        assertEquals(listOf(hostStateHost.id), fixture.passwords.cleared)
        assertNull((vm.state.value as HostsUiState.Ready).notice)
        fixture.passwords.clearFailure = CancellationException("cancelled")
        hostStateExpect<CancellationException> { vm.deleteHost(hostStateHost) }
    }

    @Test
    fun hostSaveFailuresRemainAttachedToTheFormAndCancellationPropagates() = runTest {
        val fixture = HostStateFixture()
        val vm = fixture.create(backgroundScope)
        runCurrent()
        val draft = hostStateHost.toDraft()
        fixture.hosts.upsertFailure = IllegalArgumentException()
        assertEquals(
            SaveResult.Failed(UiMessage.Resource(R.string.hosts_save_failed)),
            vm.submitHost(draft),
        )
        fixture.hosts.upsertFailure = IllegalArgumentException("Duplicate connection")
        assertEquals(
            SaveResult.Failed(UiMessage.Literal("Duplicate connection")),
            vm.submitHost(draft),
        )
        fixture.hosts.upsertFailure = CancellationException("cancelled host write")
        hostStateExpect<CancellationException> { vm.submitHost(draft) }
        fixture.hosts.upsertFailure = null
        fixture.passwords.clearFailure = CancellationException("cancelled password write")
        hostStateExpect<CancellationException> { vm.submitHost(draft) }
        assertEquals(3, fixture.hosts.upserts.size)
        assertNull((vm.state.value as HostsUiState.Ready).notice)
    }

    @Test
    fun updatingPasswordHostKeepsItsSavedCredentialWhenNoReplacementWasEntered() = runTest {
        val fixture = HostStateFixture()
        val vm = fixture.create(backgroundScope)
        runCurrent()
        val passwordHost =
            hostStateHost.copy(authFlavor = AuthFlavor.PASSWORD, passwordSaved = true)
        assertEquals(SaveResult.Saved, vm.submitHost(passwordHost.toDraft()))
        assertEquals(listOf(passwordHost), fixture.hosts.upserts)
        assertTrue(fixture.passwords.cleared.isEmpty())
        assertEquals(
            UiMessage.Resource(R.string.hosts_updated),
            (vm.state.value as HostsUiState.Ready).notice,
        )
    }

    @Test
    fun loadRetryCancelsDiscoveryAndDoesNotLeaveAnImpossibleLoadingIndicator() = runTest {
        val fixture = HostStateFixture()
        val gate = CompletableDeferred<Unit>()
        fixture.discover = {
            withContext(NonCancellable) { gate.await() }
            listOf(hostStateSuggestion)
        }
        val vm = fixture.create(backgroundScope)
        runCurrent()
        vm.discover()
        runCurrent()
        assertEquals(DiscoveryUi.Loading, (vm.state.value as HostsUiState.Ready).discovery)
        vm.retryLoad()
        runCurrent()
        val recovered = vm.state.value
        gate.complete(Unit)
        runCurrent()
        assertEquals(DiscoveryUi.Idle, (recovered as HostsUiState.Ready).discovery)
        assertTrue(recovered.suggestions.isEmpty())
        assertEquals(recovered, vm.state.value)
        assertEquals(listOf("old-token"), fixture.discoveryTokens)
    }

    @Test
    fun discoveryReportsTypedFailuresAndNeverLeaksRawGenericErrors() = runTest {
        val fixture = HostStateFixture()
        val vm = fixture.create(backgroundScope)
        runCurrent()
        for ((failure, expected) in
            listOf(
                DiscoveryFailure.MissingToken() to DiscoveryUi.MissingToken,
                // A rejected, expired or unreadable token offers replacing it; other failures
                // don't.
                DiscoveryFailure.Unauthorized() to
                    DiscoveryUi.Failed(
                        UiMessage.Literal(
                            "Tailscale rejected the API token. It may have expired or lack device access.",
                        ),
                        replaceToken = true,
                    ),
                DiscoveryFailure.InvalidToken() to
                    DiscoveryUi.Failed(
                        UiMessage.Literal("The stored Tailscale API token is invalid; replace it"),
                        replaceToken = true,
                    ),
                // A token whose key or ciphertext is gone for good needs replacing; a busy keystore
                // passes by itself.
                TokenSecurityException(
                    "Replace the stored token",
                    javax.crypto.AEADBadTagException(),
                ) to
                    DiscoveryUi.Failed(
                        UiMessage.Literal("Replace the stored token"),
                        replaceToken = true,
                    ),
                TokenSecurityException("AndroidKeyStore is unavailable") to
                    DiscoveryUi.Failed(UiMessage.Literal("AndroidKeyStore is unavailable")),
                DiscoveryFailure.Http(500) to
                    DiscoveryUi.Failed(
                        UiMessage.Literal("Tailscale device discovery failed (HTTP 500)"),
                    ),
                IllegalStateException("private stack detail") to
                    DiscoveryUi.Failed(UiMessage.Resource(R.string.hosts_discovery_failed)),
            )) {
            fixture.discover = { throw failure }
            vm.discover()
            runCurrent()
            assertEquals(expected, (vm.state.value as HostsUiState.Ready).discovery)
            assertTrue((vm.state.value as HostsUiState.Ready).suggestions.isEmpty())
        }
        fixture.discover = { emptyList() }
        vm.discover()
        runCurrent()
        val empty = vm.state.value as HostsUiState.Ready
        assertEquals(DiscoveryUi.Idle, empty.discovery)
        assertEquals(UiMessage.Resource(R.string.hosts_empty_discovery), empty.notice)
        assertEquals(List(8) { "old-token" }, fixture.discoveryTokens)
    }

    @Test
    fun retryAndCredentialReplacementInvalidateEveryKindOfLateDiscoveryFailure() = runTest {
        for (failure in
            listOf(
                DiscoveryFailure.MissingToken(),
                DiscoveryFailure.Unauthorized(),
                TokenSecurityException("old key"),
                IllegalStateException("old request"),
            )) {
            val fixture = HostStateFixture()
            val gate = CompletableDeferred<Unit>()
            fixture.discover = {
                withContext(NonCancellable) { gate.await() }
                throw failure
            }
            val vm = fixture.create(backgroundScope)
            runCurrent()
            vm.discover()
            runCurrent()
            vm.discover()
            assertEquals(listOf("old-token"), fixture.discoveryTokens)
            assertEquals(SaveResult.Saved, vm.saveToken("new-token"))
            gate.complete(Unit)
            runCurrent()
            val state = vm.state.value as HostsUiState.Ready
            assertEquals(DiscoveryUi.Idle, state.discovery)
            assertEquals(UiMessage.Resource(R.string.hosts_token_saved), state.notice)
            assertTrue(state.suggestions.isEmpty())
            fixture.discover = { listOf(hostStateSuggestion) }
            vm.discover()
            runCurrent()
            assertEquals(
                listOf(hostStateSuggestion),
                (vm.state.value as HostsUiState.Ready).suggestions,
            )
            assertEquals(listOf("old-token", "new-token"), fixture.discoveryTokens)
            vm.retryLoad()
            runCurrent()
            assertTrue((vm.state.value as HostsUiState.Ready).suggestions.isEmpty())
        }
    }

    @Test
    fun staleMissingTokenReadCannotReplaceARecoveredDiscovery() = runTest {
        val fixture = HostStateFixture()
        val gate = CompletableDeferred<Unit>()
        fixture.tokens.read = {
            withContext(NonCancellable) { gate.await() }
            null
        }
        val vm = fixture.create(backgroundScope)
        runCurrent()
        vm.discover()
        runCurrent()
        vm.retryLoad()
        runCurrent()
        fixture.tokens.read = { "new-token" }
        fixture.discover = { listOf(hostStateSuggestion) }
        vm.discover()
        runCurrent()
        val recovered = vm.state.value
        gate.complete(Unit)
        runCurrent()
        assertEquals(recovered, vm.state.value)
        assertEquals(
            listOf(hostStateSuggestion),
            (vm.state.value as HostsUiState.Ready).suggestions,
        )
        assertEquals(listOf("new-token"), fixture.discoveryTokens)
    }

    @Test
    fun tokenMutationErrorsAreExplicitAndAlwaysReleaseTheDiscoveryGate() = runTest {
        val fixture = HostStateFixture()
        val vm = fixture.create(backgroundScope)
        runCurrent()
        for ((failure, message) in
            listOf(
                IllegalArgumentException() to UiMessage.Resource(R.string.hosts_token_save_failed),
                IllegalArgumentException("Token rejected by store") to
                    UiMessage.Literal("Token rejected by store"),
            )) {
            fixture.tokens.saveFailure = failure
            assertEquals(SaveResult.Failed(message), vm.saveToken("new-token"))
            vm.discover()
            runCurrent()
            assertEquals(DiscoveryUi.Idle, (vm.state.value as HostsUiState.Ready).discovery)
        }
        fixture.tokens.saveFailure = CancellationException("save cancelled")
        hostStateExpect<CancellationException> { vm.saveToken("new-token") }
        fixture.tokens.clearFailure = CancellationException("clear cancelled")
        hostStateExpect<CancellationException> { vm.clearToken() }
        fixture.tokens.clearFailure = null
        assertEquals(SaveResult.Saved, vm.clearToken())
        runCurrent()
        val cleared = vm.state.value as HostsUiState.Ready
        assertFalse(cleared.tokenConfigured)
        assertEquals(UiMessage.Resource(R.string.hosts_token_cleared), cleared.notice)
        assertTrue(cleared.suggestions.isEmpty())
        vm.discover()
        runCurrent()
        assertEquals(DiscoveryUi.MissingToken, (vm.state.value as HostsUiState.Ready).discovery)
        assertEquals(listOf("old-token", "old-token"), fixture.discoveryTokens)
    }

    @Test
    fun clearingItsStoreCancelsItsWorkAndEndsTheScopeItWasGiven() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val fixture = HostStateFixture()
            val gate = CompletableDeferred<Unit>()
            var cancelled = false
            fixture.discover = {
                try {
                    gate.await()
                    emptyList()
                } finally {
                    cancelled = true
                }
            }
            val vm = fixture.create(scope)
            store.put("hosts", vm)
            runCurrent()
            assertEquals(
                HostsUiState.Ready(listOf(hostStateHost), emptyList(), true),
                vm.state.value,
            )
            vm.discover()
            runCurrent()
            store.clear()
            runCurrent()
            assertTrue(cancelled)
            assertFalse("clearing the view model ends the scope it was given", scope.isActive)
        } finally {
            store.clear()
            scope.cancel()
        }
    }
}

private val hostStateHost = SavedHost("saved-host", "Saved", "saved-host", user = "user")
private val hostStateSuggestion =
    DeviceSuggestion("fresh-host", "Fresh", "fresh-host", "linux", emptyList())

private class HostStateFixture {
    val hosts = HostStateRepository()
    val tokens = HostStateTokens()
    val passwords = HostStatePasswords()
    val discoveryTokens = mutableListOf<String>()
    var discover: suspend (String) -> List<DeviceSuggestion> = { listOf(hostStateSuggestion) }

    fun create(scope: CoroutineScope): HostsViewModel {
        val discovery =
            object : DiscoveryService {
                override suspend fun discover(token: String): List<DeviceSuggestion> {
                    discoveryTokens += token
                    return this@HostStateFixture.discover(token)
                }
            }
        val keys =
            object : DeviceKeys {
                override suspend fun publicDeviceKey() =
                    error("host state must not make a device key")

                override val savedDeviceKey = flowOf<DeviceKeyInfo?>(null)
            }
        return HostsViewModel(hosts, tokens, passwords, discovery, keys, scope)
    }
}

private class HostStateRepository : HostRepository {
    private val values = MutableStateFlow(HostCatalog(hosts = listOf(hostStateHost)))
    var loadFailure: Exception? = null
    var beforeCatalog: suspend () -> Unit = {}
    var collections = 0
    override val catalog: Flow<HostCatalog> = flow {
        collections++
        beforeCatalog()
        loadFailure?.let { throw it }
        emitAll(values)
    }
    val favorites = mutableListOf<Pair<String, Boolean>>()
    val upserts = mutableListOf<SavedHost>()
    var favoriteAction: suspend (String, Boolean) -> Unit = { _, _ -> }
    var deleteAction: suspend (String) -> Unit = {}
    var upsertFailure: Exception? = null

    override suspend fun snapshot() = values.value

    override suspend fun upsert(host: SavedHost) {
        upserts += host
        upsertFailure?.let { throw it }
    }

    override suspend fun delete(id: String) {
        deleteAction(id)
    }

    override suspend fun setFavorite(id: String, favorite: Boolean) {
        favorites += id to favorite
        favoriteAction(id, favorite)
    }
}

private class HostStateTokens : TokenRepository {
    private var token: String? = "old-token"
    override val configured = MutableStateFlow(true)
    var read: suspend () -> String? = { token }
    var saveFailure: Exception? = null
    var clearFailure: Exception? = null

    override suspend fun readToken() = read()

    override suspend fun saveToken(token: String) {
        saveFailure?.let { throw it }
        this.token = token
        configured.value = true
    }

    override suspend fun clearToken() {
        clearFailure?.let { throw it }
        token = null
        configured.value = false
    }
}

private class HostStatePasswords : PasswordRepository {
    val cleared = mutableListOf<String>()
    val saved = mutableListOf<Pair<String, String>>()
    var clearFailure: Exception? = null

    /** What every read returns: the password a failed change puts back. */
    var stored: String? = null

    override suspend fun readPassword(hostId: String): String? = stored

    override suspend fun savePassword(hostId: String, password: String) {
        saved += hostId to password
    }

    override suspend fun clearPassword(hostId: String) {
        cleared += hostId
        clearFailure?.let { throw it }
    }
}

private suspend inline fun <reified T : Throwable> hostStateExpect(action: suspend () -> Unit): T {
    try {
        action()
    } catch (error: Throwable) {
        if (error is T) return error
        throw error
    }
    throw AssertionError("Expected ${T::class.java.name}")
}
