package com.tntmux.feature.sessions

import androidx.lifecycle.ViewModel
import com.tntmux.core.connections.SessionService
import com.tntmux.core.connections.SessionSummary
import com.tntmux.core.model.SavedHost
import com.tntmux.core.testing.host
import com.tntmux.core.testing.stateHost
import com.tntmux.core.testing.unavailableSessionRecovery
import com.tntmux.ffi.HostKeyFirstContact
import com.tntmux.ffi.HostPin
import kotlinx.coroutines.CoroutineScope

internal val stateSummary = SessionSummary(42u, "session", 1u, 0u, "1970-01-01T00:00:00Z")

internal val stateContact =
    HostKeyFirstContact(
        "old-host",
        22u,
        "ssh-ed25519",
        "SHA256:first",
        "ssh-ed25519 key",
        emptyList(),
    )

internal class StateOtherViewModel : ViewModel()

internal class StateSessionFixture(private val scope: CoroutineScope) {
    val requests = mutableListOf<SavedHost>()
    val effects = mutableListOf<String>()
    var list: suspend (SavedHost) -> List<SessionSummary> = { listOf(stateSummary) }
    val trust = StateTrustService(effects)

    fun create(withRecovery: Boolean = true) =
        SessionListViewModel(
            stateHost,
            SessionService { host ->
                requests += host
                effects += "list"
                list(host)
            },
            scope,
            trust,
            if (withRecovery) trust::suspendConnections else ::unavailableSessionRecovery,
        )
}

internal class StateTrustService(private val effects: MutableList<String>) :
    com.tntmux.core.connections.HostTrustService {
    val accepted = mutableListOf<HostKeyFirstContact>()
    var suspensions = 0
    var acceptAction: suspend (HostKeyFirstContact) -> Boolean = { true }
    var suspendAction: suspend () -> Unit = {}

    override suspend fun acceptHostKey(contact: HostKeyFirstContact): Boolean {
        accepted += contact
        return acceptAction(contact)
    }

    suspend fun suspendConnections() {
        suspensions++
        effects += "suspend"
        suspendAction()
    }

    override suspend fun listHostPins(host: SavedHost): List<HostPin> =
        error("unexpected pin listing")

    override suspend fun removeHostPin(pin: HostPin) = error("unexpected pin removal")
}
