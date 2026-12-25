package com.tntmux.core.model

/** UI/binding value: generated FFI records have mutable fields. */
@kotlinx.serialization.Serializable
data class SessionTargetIdentity(
    val serverPid: ULong,
    val serverStarted: ULong,
    val sessionCreated: ULong,
)
