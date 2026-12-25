package com.tntmux.core.secrets

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import com.tntmux.core.connections.TokenSecurityException
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStore
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.cert.Certificate
import java.util.Base64
import java.util.Collections
import java.util.Date
import javax.crypto.AEADBadTagException
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real JCA AES-GCM; only the Android-specific key lookup/generation boundary is replaced. */
class CryptoOwnershipTest {
    @Test
    fun unavailablePlatformKeyStoreIsAnActionableFailureNotPlaintextFallback() {
        // The direct JVM deliberately has no AndroidKeyStore provider. The
        // production constructor must report that boundary without storing
        // anything or substituting an unprotected key store.
        assertNull(java.security.Security.getProvider("AndroidKeyStore"))
        val error =
            cryptoExpect<TokenSecurityException> {
                AndroidKeyStoreTokenCipher()
                    .encrypt("secret".encodeToByteArray(), "purpose".encodeToByteArray())
            }
        assertEquals("AndroidKeyStore is unavailable", error.message)
        assertTrue(error.cause is java.security.KeyStoreException)
    }

    @Test
    fun realGcmRoundTripsEmptyUnicodeAndLargePayloadsWithFreshNonces() {
        val keys = TestKeyStore()
        val cipher = keys.cipher()
        val aad = "purpose/host-1".encodeToByteArray()
        for (plaintext in
            listOf(
                byteArrayOf(),
                "päss 🌍".encodeToByteArray(),
                ByteArray(65536) { it.toByte() },
            )) {
            val first = cipher.encrypt(plaintext, aad)
            val second = cipher.encrypt(plaintext, aad)
            assertEquals(TEST_ALIAS, first.keyAlias)
            assertEquals(12, decode(first.ivBase64).size)
            assertEquals(plaintext.size + 16, decode(first.ciphertextBase64).size)
            assertNotEquals(first.ivBase64, second.ivBase64)
            assertNotEquals(first.ciphertextBase64, second.ciphertextBase64)
            assertArrayEquals(plaintext, cipher.decrypt(first, aad))
            assertArrayEquals(plaintext, cipher.decrypt(second, aad))
        }
        assertEquals(0, keys.generations)
        assertEquals(12, keys.lookups)
    }

    @Test
    fun ciphertextNonceAadAndKeyAreAllAuthenticated() {
        val keys = TestKeyStore()
        val cipher = keys.cipher()
        val aad = "host-1".encodeToByteArray()
        val encrypted = cipher.encrypt("password".encodeToByteArray(), aad)
        for ((token, purpose) in
            listOf(
                encrypted.copy(ciphertextBase64 = flip(encrypted.ciphertextBase64)) to aad,
                encrypted.copy(ivBase64 = flip(encrypted.ivBase64)) to aad,
                encrypted to "host-2".encodeToByteArray(),
                encrypted to byteArrayOf(),
            )) {
            val error = cryptoExpect<TokenSecurityException> { cipher.decrypt(token, purpose) }
            assertEquals("Stored secret cannot be decrypted; clear and replace it", error.message)
            assertTrue(error.cause is AEADBadTagException)
        }
        keys.key = SecretKeySpec(ByteArray(32) { 42 }, "AES")
        assertTrue(
            cryptoExpect<TokenSecurityException> { cipher.decrypt(encrypted, aad) }.cause
                is AEADBadTagException,
        )
    }

    @Test
    fun malformedEnvelopesAreRejectedBeforeOpeningTheKeyStore() {
        val keys = TestKeyStore()
        val cipher = keys.cipher()
        val encrypted = cipher.encrypt(byteArrayOf(1), byteArrayOf())
        val before = keys.lookups
        for (malformed in
            listOf(
                encrypted.copy(keyAlias = "other"),
                encrypted.copy(ivBase64 = "!"),
                encrypted.copy(ciphertextBase64 = "!"),
                encrypted.copy(ivBase64 = encode(ByteArray(11))),
                encrypted.copy(ciphertextBase64 = encode(ByteArray(15))),
            )) {
            val error =
                cryptoExpect<TokenSecurityException> { cipher.decrypt(malformed, byteArrayOf()) }
            assertTrue(error.cause is IllegalArgumentException)
            assertEquals("Stored secret cannot be decrypted; clear and replace it", error.message)
        }
        assertEquals(before, keys.lookups)
    }

    @Test
    fun missingOrWrongTypeKeyIsGeneratedAndSubsequentlyReused() {
        for (initial in
            listOf(
                null,
                object : Key {
                    override fun getAlgorithm() = "RSA"

                    override fun getFormat() = "RAW"

                    override fun getEncoded() = byteArrayOf(1)
                },
            )) {
            val keys = TestKeyStore().apply { key = initial }
            val cipher = keys.cipher()
            val token = cipher.encrypt(byteArrayOf(7), byteArrayOf(8))
            assertEquals(1, keys.generations)
            assertArrayEquals(byteArrayOf(7), cipher.decrypt(token, byteArrayOf(8)))
            assertEquals(1, keys.generations)
            assertEquals(2, keys.lookups)
        }
    }

    @Test
    fun keyAcquisitionFailuresPreserveTheOriginalCauseForBothOperations() {
        val token = TestKeyStore().cipher().encrypt(byteArrayOf(1), byteArrayOf())
        for (failureAt in listOf("open", "lookup", "generate")) {
            val original = IllegalStateException("failed $failureAt")
            val keys =
                TestKeyStore().apply {
                    key = null
                    lookupError = original.takeIf { failureAt == "lookup" }
                }
            val cipher =
                AndroidKeyStoreTokenCipher(
                    openKeyStore = { if (failureAt == "open") throw original else keys.store },
                    createKey = {
                        if (failureAt == "generate") throw original else keys.generate(it)
                    },
                )
            for (encrypt in listOf(true, false)) {
                val error =
                    cryptoExpect<TokenSecurityException> {
                        if (encrypt) cipher.encrypt(byteArrayOf(1), byteArrayOf())
                        else cipher.decrypt(token, byteArrayOf())
                    }
                assertEquals("AndroidKeyStore is unavailable", error.message)
                assertSame(original, error.cause)
            }
        }
    }

    @Test
    fun aCipherUnderAnotherAliasLabelsItsTokensAndRefusesTheOthers() {
        // The SSH keys' wrap key is a second AES key: its envelopes name it, and neither key opens
        // the other's.
        val wrap = TestKeyStore("tntmux-ssh-key-wrap-v1").cipher()
        val aad = "tntmux/ssh-key/v1/device".encodeToByteArray()
        val token = wrap.encrypt(byteArrayOf(1, 2), aad)
        assertEquals("tntmux-ssh-key-wrap-v1", token.keyAlias)
        assertArrayEquals(byteArrayOf(1, 2), wrap.decrypt(token, aad))
        val other = TestKeyStore().cipher()
        for ((cipher, foreign) in
            listOf(wrap to other.encrypt(byteArrayOf(1), aad), other to token)) {
            val error = cryptoExpect<TokenSecurityException> { cipher.decrypt(foreign, aad) }
            assertEquals("Unexpected token-key alias", error.cause?.message)
            assertTrue(error.lostForGood)
        }
    }

    @Test
    fun theStoreChecksASecretsFormNotWhichKeySealedIt() = runTest {
        val valid = EncryptedToken(TEST_ALIAS, encode(ByteArray(12)), encode(ByteArray(16)))
        for (alias in listOf("other-secrets-v1", "x".repeat(128), "clé 🔑")) {
            val sealed = valid.copy(keyAlias = alias)
            val settings =
                SecretSettings(
                    token = sealed,
                    passwords = mapOf("host-1" to sealed, "host-2" to valid),
                )
            val bytes = SecretSettingsCodec.encode(settings)
            assertEquals(settings, SecretSettingsSerializer.readFrom(ByteArrayInputStream(bytes)))
        }
        for (alias in listOf("", " ", "x".repeat(129), "key\u0000", "key\n")) {
            val malformed = valid.copy(keyAlias = alias)
            for ((settings, label) in
                listOf(
                    SecretSettings(token = malformed) to "encrypted-token",
                    SecretSettings(passwords = mapOf("host-1" to malformed)) to
                        "encrypted-password",
                )) {
                val error =
                    cryptoExpect<IllegalArgumentException> { SecretSettingsCodec.encode(settings) }
                assertEquals("Invalid $label key alias", error.message)
            }
        }
        // A stored one makes the file corrupt, as a malformed IV does.
        val stored =
            """{"schema":1,"token":{"keyAlias":"key\u0007","ivBase64":"${valid.ivBase64}",""" +
                """"ciphertextBase64":"${valid.ciphertextBase64}"}}"""
        val error =
            cryptoExpect<CorruptionException> {
                SecretSettingsSerializer.readFrom(ByteArrayInputStream(stored.encodeToByteArray()))
            }
        assertEquals("Invalid encrypted-token key alias", error.message)
    }

    @Test
    fun aSecretUnderAnotherAliasIsLostAloneUntilItIsClearedOrSavedUnderTheCipherKey() = runTest {
        val keys = TestKeyStore()
        val store = CryptoMemoryStore()
        val repository =
            DataStoreTokenRepository(store, keys.cipher(), StandardTestDispatcher(testScheduler))
        repository.savePassword("host-current", "current")
        // The same key material under another alias, with the right purposes: only the alias stops
        // these.
        val other = TestKeyStore("other-secrets-v1").cipher()
        val token =
            other.encrypt(
                "old token".encodeToByteArray(),
                "tntmux/tailscale-api-token/v1".encodeToByteArray(),
            )
        val password =
            other.encrypt(
                "old".encodeToByteArray(),
                "tntmux/ssh-password/v1/host-old".encodeToByteArray(),
            )
        val held =
            store.data.value.let {
                it.copy(token = token, passwords = it.passwords + ("host-old" to password))
            }
        // The whole store reads.
        store.data.value =
            SecretSettingsSerializer.readFrom(
                ByteArrayInputStream(SecretSettingsCodec.encode(held)),
            )
        assertEquals(held, store.data.value)
        val lookups = keys.lookups
        for (read in
            listOf<suspend () -> String?>(
                { repository.readToken() },
                { repository.readPassword("host-old") },
            )) {
            val error = cryptoExpect<TokenSecurityException> { read() }
            assertEquals("Stored secret cannot be decrypted; clear and replace it", error.message)
            assertEquals("Unexpected token-key alias", cryptoRootCause(error).message)
            assertTrue(error.lostForGood)
        }
        assertEquals("another alias opened the Keystore", lookups, keys.lookups)
        assertTrue(repository.configured.first())
        assertEquals("current", repository.readPassword("host-current"))
        // Clearing one removes it, and saving the other again replaces it under the cipher's own
        // key. No key is made
        // or deleted for the other alias.
        repository.clearToken()
        assertFalse(repository.configured.first())
        assertNull(repository.readToken())
        repository.savePassword("host-old", "again")
        val saved = store.data.value
        assertEquals(List(2) { TEST_ALIAS }, saved.passwords.values.map { it.keyAlias })
        assertEquals("again", repository.readPassword("host-old"))
        assertEquals("current", repository.readPassword("host-current"))
        assertEquals(0, keys.generations)
    }

    @Test
    fun invalidKeyMaterialProducesAnActionableEncryptionFailure() {
        val cipher = TestKeyStore().apply { key = SecretKeySpec(ByteArray(7), "AES") }.cipher()
        val error =
            cryptoExpect<TokenSecurityException> { cipher.encrypt(byteArrayOf(1), byteArrayOf()) }
        assertEquals("Unable to protect the secret", error.message)
        assertNotNull(error.cause)
    }

    @Test
    fun repositoryBindsCiphertextToItsPurposeAndHostAndClearsOnlyTheRequestedSecret() = runTest {
        val store = CryptoMemoryStore()
        val repository =
            DataStoreTokenRepository(
                store,
                TestKeyStore().cipher(),
                StandardTestDispatcher(testScheduler),
            )
        assertFalse(repository.configured.first())
        assertNull(repository.readToken())
        assertNull(repository.readPassword("host-1"))
        repository.saveToken(" token ")
        repository.savePassword("host-1", " päss 🌍 ")
        repository.savePassword("host-2", "other")
        assertTrue(repository.configured.first())
        assertEquals("token", repository.readToken())
        assertEquals(" päss 🌍 ", repository.readPassword("host-1"))
        val valid = store.data.value
        // Swapping otherwise well-formed envelopes must not yield another secret.
        store.data.value = valid.copy(token = valid.passwords.getValue("host-1"))
        val tokenError =
            try {
                repository.readToken()
                error("cross-purpose ciphertext accepted")
            } catch (error: TokenSecurityException) {
                error
            }
        assertTrue(cryptoRootCause(tokenError) is AEADBadTagException)
        store.data.value =
            valid.copy(
                passwords = valid.passwords + ("host-2" to valid.passwords.getValue("host-1")),
            )
        val hostError =
            try {
                repository.readPassword("host-2")
                error("cross-host ciphertext accepted")
            } catch (error: TokenSecurityException) {
                error
            }
        assertTrue(cryptoRootCause(hostError) is AEADBadTagException)
        store.data.value = valid
        repository.clearPassword("host-1")
        assertNull(repository.readPassword("host-1"))
        assertEquals("other", repository.readPassword("host-2"))
        assertEquals("token", repository.readToken())
        repository.clearToken()
        assertFalse(repository.configured.first())
        assertNull(repository.readToken())
        assertEquals("other", repository.readPassword("host-2"))
    }
}

private const val TEST_ALIAS = "tntmux-secrets-v1"

private fun decode(value: String) = Base64.getDecoder().decode(value)

private fun encode(value: ByteArray) = Base64.getEncoder().encodeToString(value)

private fun flip(value: String) =
    encode(decode(value).apply { this[0] = (this[0].toInt() xor 1).toByte() })

// Coroutine stack recovery may copy the typed wrapper while preserving its causal chain.
private fun cryptoRootCause(error: Throwable): Throwable =
    generateSequence(error) { it.cause }.last()

private class CryptoMemoryStore : DataStore<SecretSettings> {
    override val data = MutableStateFlow(SecretSettings())

    override suspend fun updateData(
        transform: suspend (SecretSettings) -> SecretSettings,
    ): SecretSettings = transform(data.value).also { data.value = it }
}

/** No fake Cipher or authentication outcome: this adapter implements key lookup only. */
private class TestKeyStore(private val expectedAlias: String = TEST_ALIAS) : KeyStoreSpi() {
    var key: Key? = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    var lookupError: Exception? = null
    var lookups = 0
    var generations = 0
    @Suppress("DEPRECATION")
    val store: KeyStore =
        object :
                KeyStore(
                    this@TestKeyStore,
                    object : Provider("test-keys", 1.0, "test key lookup") {},
                    "test-keys",
                ) {}
            .apply { load(null) }

    fun cipher() = AndroidKeyStoreTokenCipher({ store }, ::generate, expectedAlias)

    fun generate(alias: String): javax.crypto.SecretKey =
        SecretKeySpec(ByteArray(32) { it.toByte() }, "AES").also {
            assertEquals("a key made under the cipher's own alias", expectedAlias, alias)
            generations++
            key = it
        }

    override fun engineGetKey(alias: String, password: CharArray?): Key? {
        assertEquals(expectedAlias, alias)
        assertNull(password)
        lookups++
        lookupError?.let { throw it }
        return key
    }

    override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit

    override fun engineStore(stream: OutputStream?, password: CharArray?) =
        error("unexpected store")

    override fun engineGetCertificateChain(alias: String): Array<Certificate>? =
        error("unexpected certificate lookup")

    override fun engineGetCertificate(alias: String): Certificate? =
        error("unexpected certificate lookup")

    override fun engineGetCreationDate(alias: String): Date? = error("unexpected date lookup")

    override fun engineSetKeyEntry(
        alias: String,
        key: Key,
        password: CharArray?,
        chain: Array<Certificate>?,
    ) = error("unexpected key write")

    override fun engineSetKeyEntry(alias: String, key: ByteArray, chain: Array<Certificate>?) =
        error("unexpected key write")

    override fun engineSetCertificateEntry(alias: String, cert: Certificate) =
        error("unexpected certificate write")

    override fun engineDeleteEntry(alias: String) = error("unexpected key deletion")

    override fun engineAliases() = Collections.enumeration(listOf(TEST_ALIAS))

    override fun engineContainsAlias(alias: String) = alias == TEST_ALIAS

    override fun engineSize() = 1

    override fun engineIsKeyEntry(alias: String) = alias == TEST_ALIAS

    override fun engineIsCertificateEntry(alias: String) = false

    override fun engineGetCertificateAlias(cert: Certificate): String? =
        error("unexpected certificate lookup")
}

private inline fun <reified T : Throwable> cryptoExpect(action: () -> Unit): T {
    try {
        action()
    } catch (error: Throwable) {
        if (error is T) return error
        throw error
    }
    throw AssertionError("Expected ${T::class.java.name}")
}
