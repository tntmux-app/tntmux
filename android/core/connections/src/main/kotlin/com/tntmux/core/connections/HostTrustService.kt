package com.tntmux.core.connections

import com.tntmux.core.model.SavedHost
import com.tntmux.ffi.HostKeyFirstContact
import com.tntmux.ffi.HostPin

interface HostTrustService {
    suspend fun acceptHostKey(contact: HostKeyFirstContact): Boolean

    suspend fun listHostPins(host: SavedHost): List<HostPin>

    suspend fun removeHostPin(pin: HostPin)
}
