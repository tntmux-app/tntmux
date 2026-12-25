package com.tntmux

import com.tntmux.core.connections.HostTrustService
import com.tntmux.core.connections.SessionFailureKind
import com.tntmux.core.connections.SessionListFailure
import com.tntmux.core.model.SavedHost
import com.tntmux.ffi.HostKeyFirstContact
import com.tntmux.ffi.HostPin

/** A listing-only fixture must never silently accept a trust action. */
internal object SessionListTestTrust : HostTrustService {
    override suspend fun acceptHostKey(contact: HostKeyFirstContact): Boolean =
        error("unexpected host-key acceptance")

    override suspend fun listHostPins(host: SavedHost): List<HostPin> =
        error("unexpected pin listing")

    override suspend fun removeHostPin(pin: HostPin) = error("unexpected pin removal")
}

internal suspend fun unavailableSessionRecovery(): Unit =
    throw SessionListFailure(SessionFailureKind.CLOSED)
