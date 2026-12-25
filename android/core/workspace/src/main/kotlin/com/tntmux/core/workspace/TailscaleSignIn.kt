package com.tntmux.core.workspace

import com.tntmux.core.model.SavedHost
import com.tntmux.ffi.SignInListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** A connection's address as the core reports a Tailscale sign-in wait. */
data class SignInHost(
    private val address: String,
    private val port: Int,
    private val user: String?,
)

val SavedHost.signInHost: SignInHost
    get() = SignInHost(address, port, user)

/**
 * Tailscale SSH check mode holds a login open until the user signs in through a browser. The core
 * reports each waiting connect's https link here, and tiles for that host offer it. Two connects to
 * one address wait separately; the newer one's link is shown.
 */
class TailscaleSignIns : SignInListener {
    private val waits = HashMap<ULong, Pair<SignInHost, String>>()
    private val pending = MutableStateFlow<Map<SignInHost, String>>(emptyMap())
    val links: StateFlow<Map<SignInHost, String>> = pending

    override fun onSignInRequired(
        wait: ULong,
        host: String,
        port: UShort,
        user: String,
        url: String,
    ) =
        synchronized(waits) {
            waits[wait] = SignInHost(host, port.toInt(), user) to url
            publish()
        }

    override fun onSignInFinished(wait: ULong) =
        synchronized(waits) {
            waits.remove(wait)
            publish()
        }

    private fun publish() {
        pending.value = waits.entries.sortedBy { it.key }.associate { it.value }
    }
}

/**
 * A tile's words for a Tailscale SSH login that ended unconfirmed: the sign-in was refused, or
 * never completed in time.
 */
const val SIGN_IN_UNFINISHED = "The Tailscale sign-in didn't finish. Retry for a new link."
