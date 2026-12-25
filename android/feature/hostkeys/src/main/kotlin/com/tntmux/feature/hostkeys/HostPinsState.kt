package com.tntmux.feature.hostkeys

import com.tntmux.core.connections.HostTrustService
import com.tntmux.core.model.SavedHost
import com.tntmux.ffi.HostPin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal sealed interface HostPinsUiState {
    val host: SavedHost

    data class Loading(override val host: SavedHost) : HostPinsUiState

    data class Failed(override val host: SavedHost) : HostPinsUiState

    data class Ready(
        override val host: SavedHost,
        val pins: List<HostPin>,
        val confirming: HostPin? = null,
        val removing: Boolean = false,
        val removeFailed: Boolean = false,
    ) : HostPinsUiState
}

/** Main-thread owner of one route's explicit trust actions; no Android runtime. */
internal class HostPinsState(
    initialHost: SavedHost,
    private val service: HostTrustService,
    private val scope: CoroutineScope,
) {
    private var host = initialHost
    private var generation = 0L
    private var closed = false
    private var worker: Job? = null
    private val mutableState = MutableStateFlow<HostPinsUiState>(HostPinsUiState.Loading(host))
    val state = mutableState.asStateFlow()

    init {
        reload()
    }

    fun updateHost(next: SavedHost) {
        if (closed || next == host) return
        invalidate()
        host = next
        reload()
    }

    fun reload() {
        if (closed || worker != null) return
        val requestedHost = host
        start(HostPinsUiState.Loading(requestedHost)) { load(requestedHost) }
    }

    fun requestRemoval(pin: HostPin) {
        if (closed) return
        val current = state.value as? HostPinsUiState.Ready ?: return
        if (current.removing || pin !in current.pins) return
        mutableState.value = current.copy(confirming = pin, removeFailed = false)
    }

    fun dismissRemoval() {
        if (closed) return
        val current = state.value as? HostPinsUiState.Ready ?: return
        if (!current.removing) mutableState.value = current.copy(confirming = null)
    }

    fun confirmRemoval() {
        if (closed || worker != null) return
        val current = state.value as? HostPinsUiState.Ready ?: return
        val selected = current.confirming ?: return
        start(current.copy(confirming = null, removing = true, removeFailed = false)) {
            try {
                service.removeHostPin(selected)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                return@start current.copy(
                    confirming = null,
                    removeFailed = true,
                )
            }
            // A cancellation-resistant native removal may finish after route
            // replacement. Do not start another request for that old route.
            currentCoroutineContext().ensureActive()
            load(current.host)
        }
    }

    fun close() {
        closed = true
        invalidate()
    }

    private fun invalidate() {
        generation++
        val previous = worker
        worker = null
        previous?.cancel()
    }

    private suspend fun load(requestedHost: SavedHost): HostPinsUiState =
        try {
            HostPinsUiState.Ready(requestedHost, service.listHostPins(requestedHost).toList())
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            HostPinsUiState.Failed(requestedHost)
        }

    private fun start(initial: HostPinsUiState, action: suspend () -> HostPinsUiState) {
        val expected = ++generation
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val result = action()
                    if (!closed && generation == expected) {
                        // Release before publishing: an inline retry/replacement
                        // observer must not be blocked by the completing request.
                        worker = null
                        mutableState.value = result
                    }
                } finally {
                    if (worker === currentCoroutineContext()[Job]) {
                        worker = null
                        val current = state.value
                        if (current is HostPinsUiState.Ready && current.removing) {
                            mutableState.value = current.copy(removing = false)
                        }
                    }
                }
            }
        worker = job
        mutableState.value = initial
        job.start()
    }
}
