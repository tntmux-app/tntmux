package com.tntmux.core.workspace

import com.tntmux.core.connections.TokenSecurityException
import com.tntmux.core.connections.UnusableHostSettings
import com.tntmux.core.connections.recoversByItself
import com.tntmux.core.connections.toCoreHostConfig
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.SavedHost
import com.tntmux.ffi.BusyReason
import com.tntmux.ffi.HostKeyFirstContact
import com.tntmux.ffi.InvalidArgumentReason
import com.tntmux.ffi.RejectionReason
import com.tntmux.ffi.RetryClass
import com.tntmux.ffi.TimeoutOperation
import com.tntmux.ffi.TntmuxException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Test

/** Recovery uses the classification carried by each native failure. */
class RecoveryClassificationTest {
    @Test
    fun onlyTransientNativeFailuresRetry() {
        val contact =
            HostKeyFirstContact(
                "host",
                22u,
                "ssh-ed25519",
                "SHA256:new",
                "ssh-ed25519 AAAA",
                emptyList(),
            )
        val retrying =
            listOf(
                TntmuxException.RetryableTransport(RetryClass.TRANSIENT),
                TntmuxException.Connect(RetryClass.TRANSIENT),
                TntmuxException.Timeout(TimeoutOperation.REQUEST_DEADLINE, RetryClass.TRANSIENT),
                HostCheckFailed(255),
                HostCheckFailed(null),
                IllegalStateException("Connection check was cancelled", CancellationException()),
                TntmuxException.Protocol(RetryClass.TRANSIENT),
                TntmuxException.Internal(RetryClass.TRANSIENT),
                TntmuxException.Rejected(
                    RejectionReason.VISIBILITY_REJECTED,
                    RetryClass.TRANSIENT,
                    null,
                ),
                RuntimeException("unexpected"),
                TntmuxException.CredentialUnavailable(false, RetryClass.TRANSIENT),
            )
        val waiting =
            listOf(
                TntmuxException.Busy(BusyReason.SIZING_PENDING, RetryClass.FATAL),
                TntmuxException.Rejected(RejectionReason.NOT_WINDOW_OWNER, RetryClass.FATAL, null),
                TntmuxException.WindowGone(RetryClass.NEEDS_USER),
                TntmuxException.PaneGone(RetryClass.NEEDS_USER),
                CancellationException(),
                TntmuxException.InvalidArgument(
                    InvalidArgumentReason.INPUT_TOO_LARGE,
                    RetryClass.FATAL,
                ),
                TntmuxException.Connect(RetryClass.FATAL),
                TntmuxException.Auth(RetryClass.NEEDS_USER),
                TntmuxException.CheckReauth("https://login", RetryClass.NEEDS_USER),
                TntmuxException.HostKeyUnknown(contact, RetryClass.NEEDS_USER),
                TntmuxException.HostKeyMismatch(
                    "host",
                    22u,
                    "ssh-ed25519",
                    listOf("SHA256:old"),
                    "SHA256:new",
                    RetryClass.NEEDS_USER,
                ),
                TntmuxException.HostKeyRevoked(
                    "host",
                    22u,
                    "ssh-ed25519",
                    "SHA256:old",
                    RetryClass.NEEDS_USER,
                ),
                TntmuxException.HostKeySource(RetryClass.NEEDS_USER),
                TntmuxException.PinStore(RetryClass.NEEDS_USER),
                TntmuxException.TmuxMissing(RetryClass.NEEDS_USER),
                TntmuxException.TmuxTooOld("3.1", RetryClass.NEEDS_USER),
                TntmuxException.TmuxTooOld(null, RetryClass.NEEDS_USER),
                TntmuxException.SessionNotFound("main", RetryClass.NEEDS_USER),
                TntmuxException.TargetChanged(RetryClass.NEEDS_USER),
                TntmuxException.Closed(RetryClass.FATAL),
                TntmuxException.CredentialUnavailable(true, RetryClass.NEEDS_USER),
            )
        // A saved password retries while the keystore is busy, and waits once its key or ciphertext
        // is gone for good.
        val lost =
            listOf(
                    javax.crypto.AEADBadTagException("tag"),
                    java.security.InvalidKeyException("invalidated"),
                    java.security.KeyStoreException(
                        java.security.UnrecoverableKeyException("unrecoverable"),
                    ),
                    IllegalArgumentException("Invalid encrypted-token IV"),
                )
                .map { TokenSecurityException("Stored secret", it) }
        val busy =
            listOf(
                    java.security.KeyStoreException("busy"),
                    java.security.ProviderException("keystore"),
                    null,
                )
                .map { TokenSecurityException("AndroidKeyStore is unavailable", it) }
        // Host settings the core can't use fail before any connection, and only an edit fixes them.
        val noUser = SavedHost("h", "host", "host.example")
        val unusable =
            listOf(noUser, noUser.copy(user = "user", authFlavor = AuthFlavor.SSH_KEY)).map {
                runCatching { it.toCoreHostConfig() }.exceptionOrNull()!!
            }
        assertEquals((retrying + busy).map { true }, (retrying + busy).map(::recoversByItself))
        assertEquals(
            (waiting + unusable + lost).map { false },
            (waiting + unusable + lost).map(::recoversByItself),
        )
        assertEquals(listOf(true, true), unusable.map { it is UnusableHostSettings })
        assertEquals("The SSH connection check failed (exit 255).", HostCheckFailed(255).message)
        assertEquals(
            "The SSH connection check failed (no exit status).",
            HostCheckFailed(null).message,
        )
    }
}
