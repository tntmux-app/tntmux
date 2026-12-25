package com.tntmux.core.tmux

import com.tntmux.core.connections.TokenSecurityException
import com.tntmux.core.keyvault.DEVICE_KEY_ALIAS
import com.tntmux.core.keyvault.DEVICE_KEY_ID
import com.tntmux.core.keyvault.FakeKeystoreOps
import com.tntmux.core.keyvault.ImportedSshKey
import com.tntmux.core.keyvault.KeyImportResult
import com.tntmux.core.keyvault.SealingCipher
import com.tntmux.core.keyvault.SshKeyGoneException
import com.tntmux.core.keyvault.inMemorySshKeyVault
import com.tntmux.core.keyvault.rsaKey
import com.tntmux.core.secrets.PasswordRepository
import com.tntmux.ffi.CredentialFailure
import com.tntmux.ffi.ImportedKey
import com.tntmux.ffi.ImportedKeyMaterial
import com.tntmux.ffi.KeyHolding
import com.tntmux.ffi.SavedKey
import java.io.IOException
import java.security.KeyStoreException
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppCredentialsTest {
    @Test
    fun appCredentialsHandTheCoreItsKeysAndDropOnesGoneForGood(): Unit = runBlocking {
        val keystore = FakeKeystoreOps()
        val cipher = SealingCipher()
        val vault = inMemorySshKeyVault(keystore, cipher)
        val credentials = AppCredentials(NoPasswords, vault)
        assertNull(credentials.key(DEVICE_KEY_ID))
        val held = vault.deviceKey()
        assertEquals(SavedKey(held.publicKey, KeyHolding.HELD), credentials.key(DEVICE_KEY_ID))
        assertArrayEquals(
            byteArrayOf(9, 4),
            credentials.sign(DEVICE_KEY_ID, "ssh-ed25519", byteArrayOf(4)),
        )
        // An algorithm no key here signs with is a fault that may pass, never a lost key.
        assertTrue(
            runCatching { credentials.sign(DEVICE_KEY_ID, "ssh-dss", byteArrayOf(4)) }
                .exceptionOrNull() is CredentialFailure.Busy,
        )
        assertEquals("refused before the Keystore", 1, keystore.signed.size)
        assertEquals(held, vault.existingDeviceKey())

        // Failures are typed for the core; errors that may pass keep the key, and one the Keystore
        // no longer has
        // drops it, so the next sign-in skips it.
        keystore.signFailure = KeyStoreException("busy")
        assertTrue(
            runCatching { credentials.sign(DEVICE_KEY_ID, "ssh-ed25519", byteArrayOf(4)) }
                .exceptionOrNull() is CredentialFailure.Busy,
        )
        assertEquals(held, vault.existingDeviceKey())
        keystore.signFailure = java.security.InvalidKeyException("Keystore operation failed")
        assertTrue(
            runCatching { credentials.sign(DEVICE_KEY_ID, "ssh-ed25519", byteArrayOf(4)) }
                .exceptionOrNull() is CredentialFailure.Lost,
        )
        assertEquals(held, vault.existingDeviceKey())
        keystore.signFailure = SshKeyGoneException(DEVICE_KEY_ALIAS)
        assertTrue(
            runCatching { credentials.sign(DEVICE_KEY_ID, "ssh-ed25519", byteArrayOf(4)) }
                .exceptionOrNull() is CredentialFailure.Lost,
        )
        assertNull(credentials.key(DEVICE_KEY_ID))
        assertEquals(listOf(DEVICE_KEY_ALIAS), keystore.deleted)

        keystore.hardware = false
        val sealed = vault.deviceKey()
        assertEquals(SavedKey(sealed.publicKey, KeyHolding.SEALED), credentials.key(DEVICE_KEY_ID))
        assertArrayEquals(byteArrayOf(1, 2, 3), credentials.unseal(DEVICE_KEY_ID))
        cipher.decryptFailure =
            TokenSecurityException("AndroidKeyStore is unavailable", KeyStoreException("busy"))
        assertTrue(
            runCatching { credentials.unseal(DEVICE_KEY_ID) }.exceptionOrNull()
                is CredentialFailure.Busy,
        )
        assertEquals(sealed, vault.existingDeviceKey())
        cipher.decryptFailure =
            TokenSecurityException("Stored secret cannot be decrypted", AEADBadTagException("tag"))
        assertTrue(
            runCatching { credentials.unseal(DEVICE_KEY_ID) }.exceptionOrNull()
                is CredentialFailure.Lost,
        )
        assertNull(credentials.key(DEVICE_KEY_ID))
        // A malformed envelope is as certainly gone.
        vault.deviceKey()
        cipher.decryptFailure =
            TokenSecurityException(
                "Stored secret cannot be decrypted",
                IllegalArgumentException("alias"),
            )
        assertTrue(
            runCatching { credentials.unseal(DEVICE_KEY_ID) }.exceptionOrNull()
                is CredentialFailure.Lost,
        )
        assertNull(credentials.key(DEVICE_KEY_ID))
    }

    @Test
    fun aHostsOwnKeyThatsGoneIsLostAndTheImportedKeysListLeavesOutTheDeviceKey(): Unit =
        runBlocking {
            val vault = inMemorySshKeyVault()
            val credentials = AppCredentials(NoPasswords, vault)
            // A device key not made yet is skipped; a host's own key that's gone (deleted, or
            // dropped once it couldn't
            // be used) ends its sign-in as lost, so the host asks for another.
            assertNull(credentials.key(DEVICE_KEY_ID))
            assertTrue(
                runCatching { credentials.key("key-0123456789abcdef") }.exceptionOrNull()
                    is CredentialFailure.Lost,
            )
            vault.deviceKey()
            val imported =
                ImportedKey(
                    "ssh-ed25519",
                    256u,
                    "ssh-ed25519 AAAAed laptop",
                    "SHA256:test",
                    byteArrayOf(7, 7),
                    ImportedKeyMaterial.Ed25519(byteArrayOf(8)),
                )
            val id = (vault.importKey(imported, "laptop") as KeyImportResult.Imported).id
            assertEquals(listOf(ImportedSshKey(id, vault.key(id)!!)), vault.importedKeys.first())
            assertEquals(
                SavedKey("ssh-ed25519 AAAAed laptop", KeyHolding.SEALED),
                credentials.key(id),
            )
            vault.delete(id)
            assertEquals(emptyList<ImportedSshKey>(), vault.importedKeys.first())
            assertTrue(
                runCatching { credentials.key(id) }.exceptionOrNull() is CredentialFailure.Lost,
            )
        }

    @Test
    fun appCredentialsForwardBothRsaSha2NegotiationsToTheImportedKey() = runBlocking {
        val keystore = FakeKeystoreOps()
        val vault = inMemorySshKeyVault(keystore)
        val credentials = AppCredentials(NoPasswords, vault)
        val id = (vault.importKey(rsaKey(2048).first, "RSA key") as KeyImportResult.Imported).id
        val alias = "tntmux-ssh-key-$id"
        assertEquals(alias, keystore.imports.single().alias)

        for (algorithm in listOf("rsa-sha2-256", "rsa-sha2-512")) {
            val data = algorithm.encodeToByteArray()
            assertArrayEquals(byteArrayOf(9) + data, credentials.sign(id, algorithm, data))
        }
        assertEquals(listOf(alias, alias), keystore.signed)
        assertEquals(listOf("SHA256withRSA", "SHA512withRSA"), keystore.algorithms)
    }

    @Test
    fun appCredentialsHandOverTheExactSavedPasswordOrATypedFailure() = runBlocking {
        var failure: Exception? = null
        val store =
            object : PasswordRepository by NoPasswords {
                override suspend fun readPassword(hostId: String): String? {
                    failure?.let { throw it }
                    return " exact café ".takeIf { hostId == "host-1" }
                }
            }
        val credentials = AppCredentials(store, inMemorySshKeyVault())
        assertEquals("exact secret", " exact café ", credentials.password("host-1"))
        assertNull("none saved", credentials.password("host-2"))
        // A key or ciphertext gone for good is lost; a busy keystore may pass.
        failure = TokenSecurityException("Stored secret", AEADBadTagException("tag"))
        assertTrue(
            "lost",
            runCatching { credentials.password("host-1") }.exceptionOrNull()
                is CredentialFailure.Lost,
        )
        failure =
            TokenSecurityException("AndroidKeyStore is unavailable", KeyStoreException("busy"))
        assertTrue(
            "busy",
            runCatching { credentials.password("host-1") }.exceptionOrNull()
                is CredentialFailure.Busy,
        )
        // Anything else reaches the bindings as is, which hand it to the core as busy.
        val other = IOException("store unavailable")
        failure = other
        assertTrue(
            "other failures as is",
            runCatching { credentials.password("host-1") }.exceptionOrNull() === other,
        )
    }
}

private object NoPasswords : PasswordRepository {
    override suspend fun readPassword(hostId: String): String? = null

    override suspend fun savePassword(
        hostId: String,
        password: String,
    ) = Unit

    override suspend fun clearPassword(hostId: String) = Unit
}
