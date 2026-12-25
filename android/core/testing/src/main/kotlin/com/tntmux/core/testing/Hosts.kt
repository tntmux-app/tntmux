package com.tntmux.core.testing

import com.tntmux.core.model.SavedHost

fun host(): SavedHost =
    SavedHost(
        id = "host-id",
        displayName = "Host",
        address = "host",
        port = 2222,
        user = "user",
    )
