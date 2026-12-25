package com.tntmux.core.workspace

import com.tntmux.core.model.SessionBarColor
import com.tntmux.core.model.rememberedName

/**
 * The color [colors] give the session named [session] (live, else remembered) on the host with
 * [hostId], if any.
 */
fun List<SessionBarColor>.colorOf(hostId: String, session: String): String? =
    rememberedName(session)?.let { name ->
        firstOrNull { it.hostId == hostId && it.session == name }?.color
    }
