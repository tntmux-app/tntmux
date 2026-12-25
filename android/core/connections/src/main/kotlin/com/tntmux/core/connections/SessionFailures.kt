package com.tntmux.core.connections

import com.tntmux.ffi.HostKeyFirstContact
import com.tntmux.ffi.TntmuxException

enum class SessionFailureKind {
    CONNECTION,
    AUTHENTICATION,
    /**
     * A Tailscale SSH check-mode login that ended unconfirmed: trying again gets a new sign-in
     * link.
     */
    SIGN_IN,
    PROTOCOL,
    /** The host's shell found no tmux, even in the usual install directories. */
    TMUX_MISSING,
    /** The host's tmux is older than 3.2, or did not report a recognizable version. */
    TMUX_TOO_OLD,
    CLOSED,
    INTERNAL,
}

class SessionListFailure : Exception {
    val kind: SessionFailureKind

    constructor(kind: SessionFailureKind) : super(kind.userMessage()) {
        this.kind = kind
    }

    constructor(kind: SessionFailureKind, message: String) : super(message) {
        this.kind = kind
    }
}

class SessionTrustRequired(val contact: HostKeyFirstContact) : Exception()

data class SessionTrustHardFail(
    val host: String,
    val port: UShort,
    val algorithm: String,
    val expected: List<String>,
    val presented: String,
    val revoked: Boolean,
) : Exception()

fun SessionFailureKind.userMessage(): String =
    when (this) {
        SessionFailureKind.CONNECTION ->
            "Could not reach this host. Check its address, port, and network connection."
        SessionFailureKind.AUTHENTICATION ->
            "SSH authentication or host verification failed. Check the host trust and authentication settings."
        SessionFailureKind.SIGN_IN ->
            "The Tailscale sign-in didn't finish. Try again for a new link."
        SessionFailureKind.PROTOCOL -> "The host returned an invalid tmux response."
        SessionFailureKind.TMUX_MISSING ->
            "tmux was not found on this host. Install it, or put it on the PATH that SSH commands use; " +
                "TNTmux also looks in the usual Homebrew, MacPorts, Nix and ~/.local/bin locations."
        SessionFailureKind.TMUX_TOO_OLD -> tmuxTooOldMessage(found = null)
        SessionFailureKind.CLOSED -> "The SSH connection closed while sessions were loading."
        SessionFailureKind.INTERNAL -> "Sessions could not be loaded because of an internal error."
    }

fun TntmuxException.failureKind(): SessionFailureKind =
    when (this) {
        is TntmuxException.Connect,
        is TntmuxException.RetryableTransport,
        is TntmuxException.Timeout -> SessionFailureKind.CONNECTION
        is TntmuxException.CheckReauth -> SessionFailureKind.SIGN_IN
        is TntmuxException.TargetChanged -> SessionFailureKind.PROTOCOL
        is TntmuxException.Auth,
        is TntmuxException.CredentialUnavailable,
        is TntmuxException.HostKeyUnknown,
        is TntmuxException.HostKeyMismatch,
        is TntmuxException.HostKeyRevoked,
        is TntmuxException.HostKeySource -> SessionFailureKind.AUTHENTICATION
        is TntmuxException.Protocol,
        is TntmuxException.Busy,
        is TntmuxException.InvalidArgument,
        is TntmuxException.Rejected,
        is TntmuxException.WindowGone,
        is TntmuxException.PaneGone,
        is TntmuxException.SessionNotFound -> SessionFailureKind.PROTOCOL
        is TntmuxException.TmuxMissing -> SessionFailureKind.TMUX_MISSING
        is TntmuxException.TmuxTooOld -> SessionFailureKind.TMUX_TOO_OLD
        is TntmuxException.Closed -> SessionFailureKind.CLOSED
        is TntmuxException.Internal,
        is TntmuxException.PinStore -> SessionFailureKind.INTERNAL
    }

/** User-facing message for a host running an unsupported tmux version. */
fun tmuxTooOldMessage(found: String?): String =
    if (found != null)
        "This host runs tmux $found, but TNTmux requires tmux 3.2 or later. Upgrade tmux on the host and try again."
    else
        "TNTmux requires tmux 3.2 or later, and this host's tmux version could not be recognized. Upgrade tmux on the host and try again."
