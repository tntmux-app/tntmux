package com.tntmux.feature.hosts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tntmux.core.connections.TokenSecurityException
import com.tntmux.core.connections.deviceKeyInstallCommand
import com.tntmux.core.connections.recoversByItself
import com.tntmux.core.data.HostRepository
import com.tntmux.core.discovery.DeviceSuggestion
import com.tntmux.core.discovery.DiscoveryFailure
import com.tntmux.core.discovery.DiscoveryService
import com.tntmux.core.discovery.mergeSuggestions
import com.tntmux.core.keyvault.DeviceKeyAvailability
import com.tntmux.core.keyvault.DeviceKeyInfo
import com.tntmux.core.keyvault.DeviceKeys
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.HostCatalog
import com.tntmux.core.model.HostDraft
import com.tntmux.core.model.HostField
import com.tntmux.core.model.HostValidator
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.TokenPolicy
import com.tntmux.core.model.key
import com.tntmux.core.model.sortedHosts
import com.tntmux.core.secrets.PasswordRepository
import com.tntmux.core.secrets.PasswordStoreCorrupt
import com.tntmux.core.secrets.TokenRepository
import com.tntmux.core.ui.UiMessage
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface HostsUiState {
    data object Loading : HostsUiState

    data class Failed(val message: UiMessage) : HostsUiState

    data class Ready(
        val hosts: List<SavedHost>,
        val suggestions: List<DeviceSuggestion>,
        val tokenConfigured: Boolean,
        val discovery: DiscoveryUi = DiscoveryUi.Idle,
        val notice: UiMessage? = null,
        /** The device key's fingerprint and where it's kept, once the key has been made. */
        val deviceKey: DeviceKeyInfo? = null,
    ) : HostsUiState
}

sealed interface DiscoveryUi {
    data object Idle : DiscoveryUi

    data object Loading : DiscoveryUi

    data object MissingToken : DiscoveryUi

    /**
     * Discovery failed, saying why; [replaceToken] when a new API token is the fix (rejected,
     * expired, unreadable).
     */
    data class Failed(val message: UiMessage, val replaceToken: Boolean = false) : DiscoveryUi
}

sealed interface SaveResult {
    data object Saved : SaveResult

    data class Failed(
        val message: UiMessage,
        val fieldErrors: Map<HostField, String> = emptyMap(),
    ) : SaveResult
}

class HostsViewModel(
    private val hostRepository: HostRepository,
    private val tokenRepository: TokenRepository,
    private val passwordRepository: PasswordRepository,
    private val discoveryService: DiscoveryService,
    private val deviceKeys: DeviceKeys,
    /** The view model's own scope for its work, which clearing the view model cancels. */
    scope: CoroutineScope,
) : ViewModel(scope) {
    private var loadJob: Job? = null
    private var discoveryJob: Job? = null
    private var discoveryGeneration = 0L
    private val tokenMutations = AtomicInteger(0)
    private val tokenMutationMutex = Mutex()
    // combine emits one complete settings snapshot, never half-loaded state.
    private var latestSettings: Pair<HostCatalog, Boolean>? = null
    private var discovered: List<DeviceSuggestion> = emptyList()
    private var discoveryUi: DiscoveryUi = DiscoveryUi.Idle
    private var notice: UiMessage? = null
    private var deviceKey: DeviceKeyInfo? = null

    private val mutableState =
        kotlinx.coroutines.flow.MutableStateFlow<HostsUiState>(HostsUiState.Loading)
    val state: kotlinx.coroutines.flow.StateFlow<HostsUiState> = mutableState

    init {
        startObserving()
        viewModelScope.launch {
            deviceKeys.savedDeviceKey
                .catch { emit(null) }
                .collect { key ->
                    deviceKey = key
                    render()
                }
        }
    }

    fun retryLoad() {
        invalidateDiscovery()
        latestSettings = null
        discovered = emptyList()
        discoveryUi = DiscoveryUi.Idle
        mutableState.value = HostsUiState.Loading
        startObserving()
    }

    suspend fun submitHost(draft: HostDraft): SaveResult {
        val validation = HostValidator.validate(draft)
        if (!validation.isValid) {
            return SaveResult.Failed(
                message = UiMessage.Resource(R.string.hosts_invalid_fields),
                fieldErrors = validation.errors,
            )
        }
        val host = checkNotNull(validation.value)
        // A password change goes first, so a saved Password host never lacks its password. If the
        // host then fails
        // to save, the store gets its previous password back: a new host's would otherwise outlive
        // it, unreachable.
        val newPassword =
            when {
                host.authFlavor == AuthFlavor.PASSWORD && draft.password.isNotEmpty() ->
                    draft.password
                host.authFlavor != AuthFlavor.PASSWORD -> null
                else -> return saveHost(host, draft, undo = null)
            }
        // The change, the host write and any put-back finish together: cancelled midway, as a
        // rotation cancels the
        // dialog's scope, they would strand or lose a password.
        return withContext(NonCancellable) {
            val undo = if (draft.id == null) PasswordUndo(null) else readUndo(host.id)
            try {
                if (newPassword != null) {
                    passwordRepository.savePassword(host.id, newPassword)
                } else {
                    passwordRepository.clearPassword(host.id)
                }
            } catch (error: Exception) {
                error.rethrowCancellation()
                return@withContext SaveResult.Failed(
                    UiMessage.Resource(R.string.hosts_password_save_failed),
                )
            }
            saveHost(host, draft, undo)
        }
    }

    private suspend fun saveHost(
        host: SavedHost,
        draft: HostDraft,
        undo: PasswordUndo?,
    ): SaveResult =
        try {
            hostRepository.upsert(host)
            notice =
                if (draft.id == null) UiMessage.Resource(R.string.hosts_added)
                else UiMessage.Resource(R.string.hosts_updated)
            render()
            SaveResult.Saved
        } catch (error: Exception) {
            undo?.let { putBack(host.id, it) }
            error.rethrowCancellation()
            SaveResult.Failed(
                (error as? IllegalArgumentException)?.message?.let(UiMessage::Literal)
                    ?: UiMessage.Resource(R.string.hosts_save_failed),
            )
        }

    /**
     * How to undo a change to [hostId]'s password, or null when its previous password can't be
     * read: then a failed change leaves the store as the change left it, rather than clearing a
     * password that may be fine.
     */
    private suspend fun readUndo(hostId: String): PasswordUndo? =
        try {
            PasswordUndo(passwordRepository.readPassword(hostId))
        } catch (error: Exception) {
            error.rethrowCancellation()
            null
        }

    /** Best effort: the change has already failed, and its own error is the one to report. */
    private suspend fun putBack(
        hostId: String,
        undo: PasswordUndo,
    ) {
        try {
            if (undo.password == null) {
                passwordRepository.clearPassword(hostId)
            } else {
                passwordRepository.savePassword(hostId, undo.password)
            }
        } catch (error: Exception) {
            error.rethrowCancellation()
        }
    }

    fun toggleFavorite(host: SavedHost) {
        viewModelScope.launch {
            try {
                hostRepository.setFavorite(host.id, !host.favorite)
            } catch (error: Exception) {
                error.rethrowCancellation()
                notice = UiMessage.Resource(R.string.hosts_favorite_failed)
                render()
            }
        }
    }

    /**
     * The password goes first: once the host is gone nothing would ever clear it. If the host then
     * fails to go, its password is put back. Like a save, the steps finish together.
     */
    suspend fun deleteHost(host: SavedHost): SaveResult =
        withContext(NonCancellable) {
            val undo = readUndo(host.id)
            var removed = UiMessage.Resource(R.string.hosts_removed)
            try {
                passwordRepository.clearPassword(host.id)
            } catch (_: PasswordStoreCorrupt) {
                // The corrupt store stays intact for an explicit retry, including any saved
                // password.
                // See "Saved passwords" in docs/security/host-keys-and-auth.md.
                removed = UiMessage.Resource(R.string.hosts_removed_password_unreadable)
            } catch (error: Exception) {
                error.rethrowCancellation()
                return@withContext SaveResult.Failed(
                    UiMessage.Resource(R.string.hosts_remove_failed),
                )
            }
            try {
                hostRepository.delete(host.id)
                notice = removed
                render()
                SaveResult.Saved
            } catch (error: Exception) {
                undo?.let { putBack(host.id, it) }
                error.rethrowCancellation()
                SaveResult.Failed(UiMessage.Resource(R.string.hosts_remove_failed))
            }
        }

    /**
     * Ready-to-paste shell command authorizing the app device key on a host, making the key the
     * first time, or null when the device key cannot be produced. The public key is deliberately
     * never logged.
     */
    suspend fun deviceKeyInstallCommand(): String? =
        withContext(Dispatchers.IO) {
            try {
                when (val result = deviceKeys.publicDeviceKey()) {
                    is DeviceKeyAvailability.Available -> deviceKeyInstallCommand(result.publicKey)
                    DeviceKeyAvailability.Unavailable -> null
                }
            } catch (error: Exception) {
                error.rethrowCancellation()
                null
            }
        }

    fun showNotice(message: UiMessage) {
        notice = message
        render()
    }

    fun discover() {
        if (tokenMutations.get() > 0) return
        if (discoveryJob?.isActive == true) return
        val generation = ++discoveryGeneration
        discoveryUi = DiscoveryUi.Loading
        notice = null
        render()
        discoveryJob = viewModelScope.launch {
            try {
                val token = tokenRepository.readToken()
                if (token == null) {
                    if (generation != discoveryGeneration) return@launch
                    discoveryUi = DiscoveryUi.MissingToken
                } else {
                    val suggestions = discoveryService.discover(token)
                    if (generation != discoveryGeneration) return@launch
                    discovered = suggestions
                    discoveryUi = DiscoveryUi.Idle
                    if (discovered.isEmpty()) {
                        notice = UiMessage.Resource(R.string.hosts_empty_discovery)
                    }
                }
            } catch (error: DiscoveryFailure.MissingToken) {
                if (generation != discoveryGeneration) return@launch
                discoveryUi = DiscoveryUi.MissingToken
            } catch (error: DiscoveryFailure) {
                if (generation != discoveryGeneration) return@launch
                discoveryUi =
                    DiscoveryUi.Failed(
                        UiMessage.Literal(error.message),
                        replaceToken =
                            error is DiscoveryFailure.Unauthorized ||
                                error is DiscoveryFailure.InvalidToken,
                    )
            } catch (error: TokenSecurityException) {
                if (generation != discoveryGeneration) return@launch
                // A busy keystore passes; a token whose key or ciphertext is gone for good needs
                // replacing.
                discoveryUi =
                    DiscoveryUi.Failed(
                        UiMessage.Literal(error.message),
                        replaceToken = !recoversByItself(error),
                    )
            } catch (error: Exception) {
                error.rethrowCancellation()
                if (generation != discoveryGeneration) return@launch
                discoveryUi =
                    DiscoveryUi.Failed(UiMessage.Resource(R.string.hosts_discovery_failed))
            }
            render()
        }
    }

    suspend fun saveToken(token: String): SaveResult {
        val normalized =
            try {
                TokenPolicy.normalize(token)
            } catch (error: IllegalArgumentException) {
                return SaveResult.Failed(
                    error.message?.let(UiMessage::Literal)
                        ?: UiMessage.Resource(R.string.hosts_token_save_failed),
                )
            }
        return tokenMutationMutex.withLock {
            beginTokenMutation()
            try {
                tokenRepository.saveToken(normalized)
                discovered = emptyList()
                notice = UiMessage.Resource(R.string.hosts_token_saved)
                render()
                SaveResult.Saved
            } catch (error: IllegalArgumentException) {
                SaveResult.Failed(
                    error.message?.let(UiMessage::Literal)
                        ?: UiMessage.Resource(R.string.hosts_token_save_failed),
                )
            } catch (error: Exception) {
                error.rethrowCancellation()
                SaveResult.Failed(UiMessage.Resource(R.string.hosts_token_save_failed))
            } finally {
                endTokenMutation()
            }
        }
    }

    suspend fun clearToken(): SaveResult = tokenMutationMutex.withLock {
        beginTokenMutation()
        try {
            tokenRepository.clearToken()
            discovered = emptyList()
            notice = UiMessage.Resource(R.string.hosts_token_cleared)
            render()
            SaveResult.Saved
        } catch (error: Exception) {
            error.rethrowCancellation()
            SaveResult.Failed(UiMessage.Resource(R.string.hosts_token_clear_failed))
        } finally {
            endTokenMutation()
        }
    }

    fun dismissNotice() {
        notice = null
        render()
    }

    private fun startObserving() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            try {
                combine(hostRepository.catalog, tokenRepository.configured) { catalog, configured ->
                        catalog to configured
                    }
                    .collect { settings ->
                        latestSettings = settings
                        render()
                    }
            } catch (error: Exception) {
                error.rethrowCancellation()
                mutableState.value =
                    HostsUiState.Failed(
                        error.message?.let(UiMessage::Literal)
                            ?: UiMessage.Resource(R.string.hosts_load_failed),
                    )
            }
        }
    }

    private fun render() {
        val (catalog, tokenConfigured) = latestSettings ?: return
        mutableState.value =
            HostsUiState.Ready(
                hosts = sortedHosts(catalog.hosts),
                suggestions = mergeSuggestions(catalog.hosts, discovered),
                tokenConfigured = tokenConfigured,
                discovery = discoveryUi,
                notice = notice,
                deviceKey = deviceKey,
            )
    }

    private fun invalidateDiscovery() {
        discoveryGeneration += 1
        discoveryJob?.cancel()
        discoveryJob = null
    }

    private fun beginTokenMutation() {
        tokenMutations.incrementAndGet()
        invalidateDiscovery()
        discovered = emptyList()
        discoveryUi = DiscoveryUi.Idle
        notice = null
        render()
    }

    private fun endTokenMutation() {
        // Invalidate again after persistence: a discover call that raced with
        // a blocked repository implementation must not publish the old token's
        // result under the new generation.
        invalidateDiscovery()
        check(tokenMutations.decrementAndGet() >= 0) { "Unbalanced token mutation" }
        render()
    }
}

/** A host's password before a change: [password], or none when null. */
private class PasswordUndo(val password: String?)

private fun Exception.rethrowCancellation() {
    if (this is CancellationException) throw this
}
