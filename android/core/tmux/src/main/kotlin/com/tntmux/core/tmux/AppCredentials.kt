package com.tntmux.core.tmux

import com.tntmux.core.connections.TokenSecurityException
import com.tntmux.core.keyvault.DEVICE_KEY_ID
import com.tntmux.core.keyvault.KeyStorage
import com.tntmux.core.keyvault.SshKeyVault
import com.tntmux.core.secrets.PasswordRepository
import com.tntmux.ffi.CredentialFailure
import com.tntmux.ffi.CredentialSource
import com.tntmux.ffi.KeyHolding
import com.tntmux.ffi.SavedKey
import kotlinx.coroutines.runBlocking

/**
 * The core's source of saved secrets. The core asks only when a host's sign-in reaches the method
 * that needs one, on the thread that asked it to connect: a Kotlin I/O thread, never the main
 * thread, so reading the stores there blocks only that connect. A saved secret whose key or
 * ciphertext is gone for good is [CredentialFailure.Lost]; a busy keystore is
 * [CredentialFailure.Busy], as is anything unexpected.
 */
class AppCredentials(
    private val passwords: PasswordRepository,
    private val keys: SshKeyVault,
) : CredentialSource {
    override fun password(passwordId: String): String? = guarded {
        passwords.readPassword(passwordId)
    }

    /**
     * The key [keyId]. A device key not made yet is none, and the core skips it; a host's own key
     * that's gone (deleted, or dropped once it couldn't be used) is [CredentialFailure.Lost], so
     * the host asks for another.
     */
    override fun key(keyId: String): SavedKey? {
        val key = runBlocking { keys.key(keyId) }
        if (key == null && keyId != DEVICE_KEY_ID) throw CredentialFailure.Lost()
        return key?.let {
            SavedKey(
                it.publicKey,
                if (it.storage == KeyStorage.KEYSTORE) KeyHolding.HELD else KeyHolding.SEALED,
            )
        }
    }

    /**
     * A Keystore key's signature. The vault drops a key certainly gone, so the next sign-in skips
     * it.
     */
    override fun sign(
        keyId: String,
        algorithm: String,
        data: ByteArray,
    ): ByteArray = guarded { keys.sign(keyId, algorithm, data) }

    /** An encrypted key's private half, dropped by the core after one signature. */
    override fun unseal(keyId: String): ByteArray = guarded { keys.unseal(keyId) }

    private fun <T> guarded(block: suspend () -> T): T =
        try {
            runBlocking { block() }
        } catch (error: TokenSecurityException) {
            throw failure(error)
        }

    private fun failure(error: TokenSecurityException): CredentialFailure =
        if (error.lostForGood) CredentialFailure.Lost() else CredentialFailure.Busy()
}
