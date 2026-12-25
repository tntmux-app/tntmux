package com.tntmux.core.connections

import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.SavedHost
import com.tntmux.ffi.RetryClass
import com.tntmux.ffi.TntmuxException
import kotlin.coroutines.cancellation.CancellationException

/** Native failures carry the recovery decision made in Rust. */
val TntmuxException.retryClass: RetryClass
    get() =
        when (this) {
            is TntmuxException.Auth -> retry
            is TntmuxException.Busy -> retry
            is TntmuxException.CheckReauth -> retry
            is TntmuxException.Closed -> retry
            is TntmuxException.Connect -> retry
            is TntmuxException.CredentialUnavailable -> retry
            is TntmuxException.HostKeyMismatch -> retry
            is TntmuxException.HostKeyRevoked -> retry
            is TntmuxException.HostKeySource -> retry
            is TntmuxException.HostKeyUnknown -> retry
            is TntmuxException.Internal -> retry
            is TntmuxException.InvalidArgument -> retry
            is TntmuxException.PaneGone -> retry
            is TntmuxException.PinStore -> retry
            is TntmuxException.Protocol -> retry
            is TntmuxException.Rejected -> retry
            is TntmuxException.RetryableTransport -> retry
            is TntmuxException.SessionNotFound -> retry
            is TntmuxException.TargetChanged -> retry
            is TntmuxException.Timeout -> retry
            is TntmuxException.TmuxMissing -> retry
            is TntmuxException.TmuxTooOld -> retry
            is TntmuxException.WindowGone -> retry
        }

/** Whether a displayed tile may reconnect after this connection attempt failed. */
fun recoversByItself(error: Throwable): Boolean =
    when (error) {
        is TntmuxException -> error.retryClass == RetryClass.TRANSIENT
        is UnusableHostSettings,
        is CancellationException -> false
        is TokenSecurityException -> !error.lostForGood
        else -> true
    }

/**
 * [message], for a host that couldn't be reached: a Tailscale SSH host is reached only over the
 * tailnet, so its message adds that this phone's Tailscale must be on and signed in (it may have
 * been turned off, or its own sign-in expired).
 */
fun tailnetReach(host: SavedHost, message: String): String =
    if (host.authFlavor == AuthFlavor.TAILSCALE_SSH)
        "$message Tailscale must be on and signed in on this phone."
    else message

/** A password host whose saved password is gone for good: only the user can enter it again. */
const val SAVED_PASSWORD_LOST =
    "This host's saved password can't be read. Edit the host and enter it again."

/** A password host whose saved password the keystore couldn't read just now. */
const val SAVED_PASSWORD_BUSY = "This host's saved password can't be read right now. Try again."

/** An SSH-key host whose key is gone for good: only the user can choose or import another. */
const val SAVED_KEY_LOST =
    "This host's SSH key can't be read. Edit the host and choose its key again."

/** An SSH-key host whose key the keystore couldn't use just now. */
const val SAVED_KEY_BUSY = "This host's SSH key can't be read right now. Try again."

/**
 * What a host says when the core couldn't read its own secret: an SSH-key host's key, or else its
 * password. The device key never ends a sign-in, so it's never the one.
 */
fun credentialUnavailableMessage(
    host: SavedHost,
    lost: Boolean,
): String =
    when {
        host.authFlavor == AuthFlavor.SSH_KEY -> if (lost) SAVED_KEY_LOST else SAVED_KEY_BUSY
        else -> if (lost) SAVED_PASSWORD_LOST else SAVED_PASSWORD_BUSY
    }
