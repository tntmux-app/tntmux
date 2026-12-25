package com.tntmux.feature.sessions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.tntmux.core.connections.HostTrustService
import com.tntmux.core.connections.SessionFailureKind
import com.tntmux.core.connections.SessionListFailure
import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.connections.SessionTrustHardFail
import com.tntmux.core.connections.SessionTrustRequired
import com.tntmux.core.connections.userMessage
import com.tntmux.core.model.SavedHost
import com.tntmux.core.ui.UiMessage
import com.tntmux.ffi.HostKeyFirstContact
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

sealed interface SessionListUiState {
    data object Loading : SessionListUiState

    data class Content(
        val host: SavedHost,
        val sessions: List<SessionSummary>,
        val refreshing: Boolean = false,
        val refreshError: String? = null,
        val refreshFailureKind: SessionFailureKind? = null,
    ) : SessionListUiState

    data class Failed(
        val host: SavedHost,
        val kind: SessionFailureKind,
        val message: UiMessage,
    ) : SessionListUiState

    data class TrustPrompt(
        val host: SavedHost,
        val contact: HostKeyFirstContact,
    ) : SessionListUiState

    data class TrustHardFail(
        val host: SavedHost,
        val failure: SessionTrustHardFail,
    ) : SessionListUiState
}

class SessionListViewModel(
    initialHost: SavedHost,
    private val service: SessionService,
    /** The view model's own scope for its work, which clearing the view model cancels. */
    scope: CoroutineScope,
    private val trustService: HostTrustService,
    private val recoverConnections: suspend () -> Unit,
) : ViewModel(scope) {
    private var host = initialHost
    private var requestGeneration = 0L
    private var requestJob: Job? = null

    private val mutableState = MutableStateFlow<SessionListUiState>(SessionListUiState.Loading)
    val state: StateFlow<SessionListUiState> = mutableState

    init {
        load(retainContent = false)
    }

    fun updateHost(updated: SavedHost) {
        if (updated == host) return
        host = updated
        requestGeneration += 1
        requestJob?.cancel()
        requestJob = null
        mutableState.value = SessionListUiState.Loading
        load(retainContent = false)
    }

    fun retry() {
        if (requestJob?.isActive == true) return
        val failed = mutableState.value as? SessionListUiState.Failed
        load(
            retainContent = false,
            recoverBoundary = failed?.kind == SessionFailureKind.CLOSED,
        )
    }

    fun routeEntered() {
        if (
            mutableState.value is SessionListUiState.TrustHardFail && requestJob?.isActive != true
        ) {
            load(retainContent = false)
        }
    }

    fun refresh() {
        if (requestJob?.isActive == true) return
        val current = mutableState.value
        val content = current as? SessionListUiState.Content
        val failed = current as? SessionListUiState.Failed
        load(
            retainContent = content != null,
            recoverBoundary =
                content?.refreshFailureKind == SessionFailureKind.CLOSED ||
                    failed?.kind == SessionFailureKind.CLOSED,
        )
    }

    fun dismissRefreshError() {
        val current = mutableState.value as? SessionListUiState.Content ?: return
        mutableState.value = current.copy(refreshError = null)
    }

    fun acceptHostKey() {
        val prompt = mutableState.value as? SessionListUiState.TrustPrompt ?: return
        val trust = trustService
        if (requestJob?.isActive == true) return
        val requestedHost = host
        val generation = ++requestGeneration
        mutableState.value = SessionListUiState.Loading
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    trust.acceptHostKey(prompt.contact)
                    if (!isCurrent(generation, requestedHost)) return@launch
                    requestJob = null
                    load(retainContent = false)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    if (isCurrent(generation, requestedHost)) {
                        mutableState.value =
                            SessionListUiState.Failed(
                                requestedHost,
                                SessionFailureKind.INTERNAL,
                                UiMessage.Resource(R.string.sessions_pin_failed),
                            )
                    }
                } finally {
                    if (generation == requestGeneration) requestJob = null
                }
            }
        // Publish ownership before a Main.immediate/inline launch can retry.
        requestJob = job
        job.start()
    }

    fun cancelHostKey() {
        val prompt = mutableState.value as? SessionListUiState.TrustPrompt ?: return
        mutableState.value =
            SessionListUiState.Failed(
                prompt.host,
                SessionFailureKind.AUTHENTICATION,
                UiMessage.Resource(R.string.sessions_cancelled),
            )
    }

    override fun onCleared() {
        // A clear has cancelled the scope's work already. A newer generation keeps a request that
        // finishes anyway from publishing its result.
        requestGeneration += 1
        super.onCleared()
    }

    private fun load(
        retainContent: Boolean,
        recoverBoundary: Boolean = false,
    ) {
        val requestedHost = host
        val generation = ++requestGeneration
        val previous = mutableState.value as? SessionListUiState.Content
        mutableState.value =
            if (retainContent && previous != null) {
                previous.copy(refreshing = true, refreshError = null)
            } else {
                SessionListUiState.Loading
            }

        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    if (recoverBoundary) {
                        try {
                            recoverConnections()
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Exception) {
                            throw SessionListFailure(SessionFailureKind.CLOSED)
                        }
                    }
                    val sessions = service.listSessions(requestedHost)
                    if (!isCurrent(generation, requestedHost)) return@launch
                    mutableState.value =
                        SessionListUiState.Content(
                            host = requestedHost,
                            sessions = sessions,
                        )
                } catch (error: CancellationException) {
                    throw error
                } catch (error: SessionTrustRequired) {
                    if (!isCurrent(generation, requestedHost)) return@launch
                    mutableState.value =
                        SessionListUiState.TrustPrompt(requestedHost, error.contact)
                } catch (error: SessionTrustHardFail) {
                    if (!isCurrent(generation, requestedHost)) return@launch
                    mutableState.value = SessionListUiState.TrustHardFail(requestedHost, error)
                } catch (error: SessionListFailure) {
                    if (!isCurrent(generation, requestedHost)) return@launch
                    publishFailure(
                        previous,
                        retainContent,
                        requestedHost,
                        error.kind,
                        error.message.orEmpty(),
                    )
                } catch (_: Exception) {
                    if (!isCurrent(generation, requestedHost)) return@launch
                    val kind = SessionFailureKind.INTERNAL
                    publishFailure(previous, retainContent, requestedHost, kind, kind.userMessage())
                } finally {
                    if (generation == requestGeneration) requestJob = null
                }
            }
        requestJob = job
        job.start()
    }

    private fun publishFailure(
        previous: SessionListUiState.Content?,
        retainContent: Boolean,
        requestedHost: SavedHost,
        kind: SessionFailureKind,
        message: String,
    ) {
        mutableState.value =
            if (retainContent && previous?.host == requestedHost) {
                previous.copy(
                    refreshing = false,
                    refreshError = message,
                    refreshFailureKind = kind,
                )
            } else {
                SessionListUiState.Failed(
                    host = requestedHost,
                    kind = kind,
                    message = UiMessage.Literal(message),
                )
            }
    }

    private fun isCurrent(
        generation: Long,
        requestedHost: SavedHost,
    ): Boolean = generation == requestGeneration && requestedHost == host
}

class SessionListViewModelFactory(
    private val initialHost: SavedHost,
    private val service: SessionService,
    private val trustService: HostTrustService,
    private val recoverConnections: suspend () -> Unit,
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(
        modelClass: Class<T>,
        extras: CreationExtras,
    ): T {
        require(modelClass.isAssignableFrom(SessionListViewModel::class.java)) {
            "Unsupported ViewModel ${modelClass.name}"
        }
        @Suppress("UNCHECKED_CAST")
        return SessionListViewModel(
            initialHost,
            service,
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            trustService = trustService,
            recoverConnections = recoverConnections,
        )
            as T
    }
}
