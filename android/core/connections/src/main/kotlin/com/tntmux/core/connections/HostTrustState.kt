package com.tntmux.core.connections

import com.tntmux.ffi.HostKeyFirstContact

data class TrustPromptState(val contact: HostKeyFirstContact) {
    val isAlgorithmWarning: Boolean
        get() = contact.knownOtherAlgorithms.isNotEmpty()
}

data class HostKeyFailureState(
    val host: String,
    val port: UShort,
    val algorithm: String,
    val expected: List<String>,
    val presented: String,
    val revoked: Boolean = false,
)
