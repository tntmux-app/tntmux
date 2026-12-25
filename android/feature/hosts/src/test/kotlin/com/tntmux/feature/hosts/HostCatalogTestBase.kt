package com.tntmux.feature.hosts

import com.tntmux.core.data.HostRepository
import com.tntmux.core.discovery.DeviceSuggestion
import com.tntmux.core.discovery.DiscoveryFailure
import com.tntmux.core.discovery.DiscoveryService
import com.tntmux.core.keyvault.DeviceKeyAvailability
import com.tntmux.core.keyvault.DeviceKeyInfo
import com.tntmux.core.keyvault.DeviceKeys
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.HostDraft
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.sortedHosts
import com.tntmux.core.secrets.PasswordRepository
import com.tntmux.core.secrets.TokenRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

abstract class HostCatalogTestBase {

    protected suspend fun awaitReady(
        viewModel: HostsViewModel,
        predicate: (HostsUiState.Ready) -> Boolean = { true },
    ): HostsUiState.Ready =
        withTimeout(1_000) {
            viewModel.state.first { state -> state is HostsUiState.Ready && predicate(state) }
        }
            as HostsUiState.Ready

    protected fun validDraft(
        displayName: String = "Agent VM",
        address: String = "devbox",
        port: String = "22",
        user: String = "tntmux",
        authFlavor: AuthFlavor = AuthFlavor.TAILSCALE_SSH,
        keyId: String? = null,
    ): HostDraft =
        HostDraft(
            displayName = displayName,
            address = address,
            port = port,
            user = user,
            authFlavor = authFlavor,
            keyId = keyId,
        )

    protected fun saved(
        id: String,
        name: String,
        address: String,
        favorite: Boolean = false,
    ): SavedHost =
        SavedHost(
            id = id,
            displayName = name,
            address = address,
            user = "tntmux",
            favorite = favorite,
        )

    protected fun assertTrue(
        condition: Boolean,
        message: String,
    ) {
        if (!condition) throw AssertionError(message)
    }

    protected fun assertFalse(
        condition: Boolean,
        message: String,
    ) = assertTrue(!condition, message)

    protected fun assertEquals(
        expected: Any?,
        actual: Any?,
        message: String,
    ) {
        if (expected != actual) {
            throw AssertionError("$message: expected <$expected>, got <$actual>")
        }
    }
}

internal class CatalogInMemoryHostRepository : HostRepository {
    private val mutex = Mutex()
    private val mutableCatalog = MutableStateFlow(HostCatalog())
    override val catalog: Flow<HostCatalog> = mutableCatalog

    override suspend fun snapshot(): HostCatalog = mutableCatalog.value

    override suspend fun upsert(host: SavedHost) {
        mutex.withLock {
            val current = mutableCatalog.value
            require(current.hosts.none { it.id != host.id && it.address == host.address }) {
                "A host with this address, port, and user already exists"
            }
            mutableCatalog.value =
                current.copy(
                    hosts = sortedHosts(current.hosts.filterNot { it.id == host.id } + host),
                )
        }
    }

    override suspend fun delete(id: String) {
        mutex.withLock {
            mutableCatalog.value =
                mutableCatalog.value.copy(
                    hosts = mutableCatalog.value.hosts.filterNot { it.id == id },
                )
        }
    }

    override suspend fun setFavorite(
        id: String,
        favorite: Boolean,
    ) {
        mutex.withLock {
            mutableCatalog.value =
                mutableCatalog.value.copy(
                    hosts =
                        sortedHosts(
                            mutableCatalog.value.hosts.map {
                                if (it.id == id) it.copy(favorite = favorite) else it
                            },
                        ),
                )
        }
    }
}

internal object CatalogNoDeviceKeys : DeviceKeys {
    override suspend fun publicDeviceKey() = DeviceKeyAvailability.Unavailable

    override val savedDeviceKey: Flow<DeviceKeyInfo?> = flowOf(null)
}

internal class CatalogInMemoryPasswordRepository : PasswordRepository {
    private val passwords = mutableMapOf<String, String>()
    val cleared = mutableListOf<String>()

    override suspend fun readPassword(hostId: String): String? = passwords[hostId]

    override suspend fun savePassword(
        hostId: String,
        password: String,
    ) {
        passwords[hostId] = password
    }

    override suspend fun clearPassword(hostId: String) {
        cleared += hostId
        passwords.remove(hostId)
    }
}

internal class CatalogInMemoryTokenRepository : TokenRepository {
    private var token: String? = null
    private val mutableConfigured = MutableStateFlow(false)
    var saveCalls: Int = 0
        private set

    override val configured: Flow<Boolean> = mutableConfigured

    override suspend fun readToken(): String? = token

    override suspend fun saveToken(token: String) {
        saveCalls += 1
        this.token = token
        mutableConfigured.value = true
    }

    override suspend fun clearToken() {
        token = null
        mutableConfigured.value = false
    }
}

internal class CatalogFakeDiscovery : DiscoveryService {
    var result: List<DeviceSuggestion> = emptyList()
    var failure: DiscoveryFailure? = null

    override suspend fun discover(token: String): List<DeviceSuggestion> {
        failure?.let { throw it }
        return result
    }
}

internal class CatalogStubbornDiscovery : DiscoveryService {
    val firstStarted = CompletableDeferred<Unit>()
    val releaseFirst = CompletableDeferred<Unit>()
    val firstReturning = CompletableDeferred<Unit>()
    val tokens = mutableListOf<String>()

    override suspend fun discover(token: String): List<DeviceSuggestion> {
        tokens += token
        if (tokens.size == 1) {
            firstStarted.complete(Unit)
            // Simulate an HTTP implementation that ignores cancellation and
            // still returns after the token has been replaced or cleared.
            withContext(NonCancellable) { releaseFirst.await() }
            firstReturning.complete(Unit)
            return listOf(
                DeviceSuggestion("stale", "stale", "stale.tail.ts.net", "linux", emptyList()),
            )
        }
        return listOf(
            DeviceSuggestion("fresh", "fresh", "fresh.tail.ts.net", "linux", emptyList()),
        )
    }
}

internal class CatalogRecordingDiscovery : DiscoveryService {
    val tokens = mutableListOf<String>()

    override suspend fun discover(token: String): List<DeviceSuggestion> {
        tokens += token
        return listOf(
            DeviceSuggestion("recorded", "recorded", "recorded.tail.ts.net", "linux", emptyList()),
        )
    }
}

internal class CatalogBlockingTokenRepository(initialToken: String) : TokenRepository {
    private val mutableConfigured = MutableStateFlow(true)
    private var token: String? = initialToken
    val saveStarted = CompletableDeferred<Unit>()
    val releaseSave = CompletableDeferred<Unit>()
    val clearStarted = CompletableDeferred<Unit>()
    val releaseClear = CompletableDeferred<Unit>()
    override val configured: Flow<Boolean> = mutableConfigured

    override suspend fun readToken(): String? = token

    override suspend fun saveToken(token: String) {
        saveStarted.complete(Unit)
        releaseSave.await()
        this.token = token
        mutableConfigured.value = true
    }

    override suspend fun clearToken() {
        clearStarted.complete(Unit)
        releaseClear.await()
        token = null
        mutableConfigured.value = false
    }
}
