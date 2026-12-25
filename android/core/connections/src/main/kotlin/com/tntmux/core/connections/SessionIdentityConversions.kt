package com.tntmux.core.connections

import com.tntmux.core.model.SessionTargetIdentity
import com.tntmux.ffi.SessionIdentity

fun SessionTargetIdentity.toCore(): SessionIdentity =
    SessionIdentity(serverPid, serverStarted, sessionCreated)
