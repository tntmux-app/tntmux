package com.tntmux.core.ui

import android.content.res.Resources
import com.tntmux.core.connections.signInSite

/** Formats the unsigned tmux counts, including values beyond Android's quantity range. */
fun Resources.windowsText(count: UInt): String =
    getQuantityString(
        R.plurals.session_windows,
        count.coerceAtMost(Int.MAX_VALUE.toUInt()).toInt(),
        count.toLong(),
    )

fun Resources.attachedText(count: UInt): String =
    if (count == 0u) getString(R.string.session_detached)
    else
        getQuantityString(
            R.plurals.session_clients,
            count.coerceAtMost(Int.MAX_VALUE.toUInt()).toInt(),
            count.toLong(),
        )

/** Shows the site where the user can approve the held Tailscale SSH connection. */
fun Resources.signInMessage(url: String): String =
    getString(R.string.tailscale_sign_in, signInSite(url))
