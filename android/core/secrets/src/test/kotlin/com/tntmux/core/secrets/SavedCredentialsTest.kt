package com.tntmux.core.secrets

import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import java.util.Base64
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SavedCredentialsTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private fun assertTrue(
        condition: Boolean,
        message: String,
    ) {
        if (!condition) throw AssertionError(message)
    }

    private fun assertFalse(
        condition: Boolean,
        message: String,
    ) = assertTrue(!condition, message)

    private fun assertEquals(
        expected: Any?,
        actual: Any?,
        message: String,
    ) {
        if (expected != actual) {
            throw AssertionError("$message: expected <$expected>, got <$actual>")
        }
    }

    private inline fun <reified T : Throwable> expectThrows(block: () -> Unit): T =
        try {
            block()
            throw AssertionError("expected ${T::class.java.simpleName}")
        } catch (error: Throwable) {
            if (error is T) error else throw error
        }

    private suspend inline fun <reified T : Throwable> expectSuspendThrows(
        crossinline block: suspend () -> Unit,
    ): T =
        try {
            block()
            throw AssertionError("expected ${T::class.java.simpleName}")
        } catch (error: Throwable) {
            if (error is T) error else throw error
        }

    @Test
    fun persistedPasswordSurvivesReopeningExactly() = runBlocking {
        val secretFile = temporaryFolder.newFolder("reopen").resolve("secrets.json")
        val secret = " café e\u0301 🌍 "
        val firstScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val first =
            DataStoreTokenRepository(
                DataStoreFactory.create(
                    serializer = SecretSettingsSerializer,
                    scope = firstScope,
                    produceFile = { secretFile },
                ),
                RecordingCipher(),
            )
        try {
            first.savePassword("host-a", secret)
        } finally {
            firstScope.cancel()
            firstScope.coroutineContext[kotlinx.coroutines.Job]!!.join()
        }
        val secondScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val second =
                DataStoreTokenRepository(
                    DataStoreFactory.create(
                        serializer = SecretSettingsSerializer,
                        scope = secondScope,
                        produceFile = { secretFile },
                    ),
                    RecordingCipher(),
                )
            assertEquals(secret, second.readPassword("host-a"), "exact persisted secret")
        } finally {
            secondScope.cancel()
        }
    }

    @Test
    fun secretSettingsCodecPasswordEntries() {
        val entry =
            EncryptedToken(
                keyAlias = "tntmux-secrets-v1",
                ivBase64 = "AAAAAAAAAAAAAAAA",
                ciphertextBase64 = "AAAAAAAAAAAAAAAAAAAAAA==",
            )
        val settings =
            SecretSettings(
                token = entry,
                passwords =
                    mapOf("host-a" to entry, "host-b" to entry.copy(ivBase64 = "AQAAAAAAAAAAAAAA")),
            )
        assertEquals(
            settings,
            SecretSettingsCodec.decode(SecretSettingsCodec.encode(settings)),
            "password map round trip",
        )

        val legacy =
            """{"schema":1,"token":{"keyAlias":"tntmux-secrets-v1","ivBase64":"AAAAAAAAAAAAAAAA","ciphertextBase64":"AAAAAAAAAAAAAAAAAAAAAA=="}}"""
        val decoded = SecretSettingsCodec.decode(legacy.toByteArray())
        assertEquals(entry, decoded.token, "schema-1 file without passwords must still decode")
        assertEquals(
            emptyMap<String, EncryptedToken>(),
            decoded.passwords,
            "legacy passwords default",
        )

        val controlAlias =
            expectThrows<IllegalArgumentException> {
                SecretSettingsCodec.decode(
                    """{"schema":1,"passwords":{"host-a":{"keyAlias":"key\u0007","ivBase64":"AAAAAAAAAAAAAAAA","ciphertextBase64":"AAAAAAAAAAAAAAAAAAAAAA=="}}}"""
                        .toByteArray(),
                )
            }
        assertEquals(
            "Invalid encrypted-password key alias",
            controlAlias.message,
            "control character in an alias",
        )
        expectThrows<IllegalArgumentException> {
            SecretSettingsCodec.decode(
                """{"schema":1,"passwords":{"host-a":{"keyAlias":"tntmux-secrets-v1","ivBase64":"AAAA","ciphertextBase64":"AAAAAAAAAAAAAAAAAAAAAA=="}}}"""
                    .toByteArray(),
            )
        }
        expectThrows<IllegalArgumentException> {
            SecretSettingsCodec.decode(
                """{"schema":1,"passwords":{"bad host":{"keyAlias":"tntmux-secrets-v1","ivBase64":"AAAAAAAAAAAAAAAA","ciphertextBase64":"AAAAAAAAAAAAAAAAAAAAAA=="}}}"""
                    .toByteArray(),
            )
        }
        expectThrows<IllegalArgumentException> {
            SecretSettingsCodec.decode(
                """{"schema":1,"passwords":{"${"x".repeat(129)}":{"keyAlias":"tntmux-secrets-v1","ivBase64":"AAAAAAAAAAAAAAAA","ciphertextBase64":"AAAAAAAAAAAAAAAAAAAAAA=="}}}"""
                    .toByteArray(),
            )
        }
    }

    @Test
    fun passwordRepositoryIsolatesHostIdsAndTokenAad(): Unit = runBlocking {
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val cipher = RecordingCipher()
            val secretFile = temporaryFolder.newFolder("password-store").resolve("secrets.json")
            val repository =
                DataStoreTokenRepository(
                    DataStoreFactory.create(
                        serializer = SecretSettingsSerializer,
                        scope = dataStoreScope,
                        produceFile = { secretFile },
                    ),
                    cipher,
                )

            repository.savePassword("host-a", "alpha-secret")
            repository.savePassword("host-b", "beta-secret")
            repository.saveToken("tskey-api-secret")

            assertEquals("alpha-secret", repository.readPassword("host-a"), "host-a password")
            assertEquals("beta-secret", repository.readPassword("host-b"), "host-b password")
            assertEquals(null, repository.readPassword("host-c"), "unknown host id must stay empty")
            assertEquals("tskey-api-secret", repository.readToken(), "token coexistence")

            assertTrue(
                "tntmux/ssh-password/v1/host-a" in cipher.aads,
                "password encryption must bind the host id as AAD",
            )
            assertTrue(
                "tntmux/tailscale-api-token/v1" in cipher.aads,
                "token encryption must keep the original AAD",
            )
            assertFalse(
                secretFile.readText().contains("alpha-secret"),
                "plaintext password reached DataStore",
            )

            for (secret in
                listOf(" leading", "trailing ", " both ", " ", "\u2003", " café e\u0301 🌍 ")) {
                repository.savePassword("host-a", secret)
                assertEquals(secret, repository.readPassword("host-a"), "repository exact content")
            }
            val beforeInvalid = repository.readPassword("host-a")
            expectSuspendThrows<IllegalArgumentException> {
                repository.savePassword("host-a", "\t")
            }
            assertEquals(
                beforeInvalid,
                repository.readPassword("host-a"),
                "invalid save changed stored value",
            )

            repository.clearPassword("host-a")
            assertEquals(null, repository.readPassword("host-a"), "cleared password")
            assertEquals(
                "beta-secret",
                repository.readPassword("host-b"),
                "clear must not touch other hosts",
            )

            expectSuspendThrows<IllegalArgumentException> { repository.savePassword("host-a", "") }
            expectSuspendThrows<IllegalArgumentException> {
                repository.savePassword("host-a", "bad\npassword")
            }
            expectSuspendThrows<IllegalArgumentException> {
                repository.savePassword("host-a", "x".repeat(1025))
            }
        } finally {
            dataStoreScope.cancel()
        }
    }

    @Test
    fun configuredFlowPreservesOrderedPresenceThroughInlineAndBlockedCollectors() = runTest {
        for (blocked in listOf(false, true)) {
            val release = CompletableDeferred<Unit>()
            val observed = mutableListOf<Boolean>()
            var produced = 0
            var finished = false
            val encrypted = EncryptedToken("alias", "iv", "opaque")
            val store =
                object : DataStore<SecretSettings> {
                    override val data = flow {
                        for (settings in
                            listOf(
                                SecretSettings(),
                                SecretSettings(token = encrypted),
                                SecretSettings(),
                            )) {
                            produced++
                            emit(settings)
                        }
                        finished = true
                    }

                    override suspend fun updateData(
                        transform: suspend (SecretSettings) -> SecretSettings,
                    ): SecretSettings = error("Observing configuration must not mutate credentials")
                }
            val cipher = RecordingCipher()
            val repository = DataStoreTokenRepository(store, cipher)
            val collection =
                async(start = CoroutineStart.UNDISPATCHED) {
                    repository.configured.collect { configured ->
                        observed += configured
                        if (blocked && observed.size == 1) release.await()
                    }
                }
            if (blocked) {
                assertEquals(
                    listOf(false),
                    observed,
                    "blocked observer has exactly the first presence state",
                )
                assertEquals(1, produced, "source must respect downstream suspension")
                assertFalse(finished, "source cannot finish while its observer is blocked")
                assertFalse(
                    collection.isCompleted,
                    "configuration stream must wait for its observer",
                )
                release.complete(Unit)
            }
            collection.await()
            assertEquals(listOf(false, true, false), observed, "exact token-presence transitions")
            assertEquals(3, produced, "no lost or duplicated source value")
            assertTrue(finished, "finite source completes after downstream resumes")
            assertTrue(cipher.aads.isEmpty(), "presence observation must not decrypt credentials")
        }
    }

    @Test
    fun tokenAndPasswordResultsSurviveInlineAndSuspendingDependencies() = runTest {
        for (suspendStore in listOf(false, true)) {
            for (suspendCrypto in listOf(false, true)) {
                val mode = "storeSuspends=$suspendStore cryptoSuspends=$suspendCrypto"
                var settings = SecretSettings()
                var storeSuspensions = 0
                var cryptoDispatches = 0
                val store =
                    object : DataStore<SecretSettings> {
                        override val data = flow {
                            if (suspendStore) {
                                storeSuspensions++
                                delay(1) // Virtual time: always suspend, never wait on real I/O.
                            }
                            emit(settings)
                        }

                        override suspend fun updateData(
                            transform: suspend (SecretSettings) -> SecretSettings,
                        ): SecretSettings {
                            if (suspendStore) {
                                storeSuspensions++
                                delay(1)
                            }
                            settings = transform(settings)
                            return settings
                        }
                    }
                val queued = StandardTestDispatcher(testScheduler)
                val cryptoDispatcher =
                    if (suspendCrypto) {
                        object : CoroutineDispatcher() {
                            override fun dispatch(context: CoroutineContext, block: Runnable) {
                                cryptoDispatches++
                                queued.dispatch(context, block)
                            }
                        }
                    } else {
                        checkNotNull(coroutineContext[ContinuationInterceptor])
                            as CoroutineDispatcher
                    }
                val cipher = RecordingCipher()
                val repository = DataStoreTokenRepository(store, cipher, cryptoDispatcher)

                assertEquals(null, repository.readToken(), "$mode empty token")
                assertEquals(null, repository.readPassword("a"), "$mode empty password")
                assertFalse(repository.configured.first(), "$mode empty configured state")
                repository.saveToken("  token  ")
                repository.savePassword("a", "  alpha  ")
                repository.savePassword("b", "beta")
                assertTrue(repository.configured.first(), "$mode saved configured state")
                assertEquals("token", repository.readToken(), "$mode token round trip")
                assertEquals(
                    "  alpha  ",
                    repository.readPassword("a"),
                    "$mode password a round trip",
                )
                assertEquals("beta", repository.readPassword("b"), "$mode password b round trip")
                assertEquals(
                    null,
                    repository.readPassword("missing"),
                    "$mode absent host isolation",
                )
                assertEquals(
                    listOf(
                        "tntmux/tailscale-api-token/v1",
                        "tntmux/ssh-password/v1/a",
                        "tntmux/ssh-password/v1/b",
                        "tntmux/tailscale-api-token/v1",
                        "tntmux/ssh-password/v1/a",
                        "tntmux/ssh-password/v1/b",
                    ),
                    cipher.aads,
                    "$mode token/password AAD separation",
                )
                repository.clearToken()
                assertFalse(repository.configured.first(), "$mode clear token configured state")
                assertEquals(null, repository.readToken(), "$mode cleared token")
                assertEquals(
                    "  alpha  ",
                    repository.readPassword("a"),
                    "$mode clear token preserves password",
                )
                repository.clearPassword("a")
                assertEquals(null, repository.readPassword("a"), "$mode cleared password a")
                assertEquals("beta", repository.readPassword("b"), "$mode clear a preserves b")
                repository.clearPassword("b")
                assertEquals(null, repository.readPassword("b"), "$mode cleared password b")
                assertEquals(
                    listOf(
                        "tntmux/tailscale-api-token/v1",
                        "tntmux/ssh-password/v1/a",
                        "tntmux/ssh-password/v1/b",
                        "tntmux/tailscale-api-token/v1",
                        "tntmux/ssh-password/v1/a",
                        "tntmux/ssh-password/v1/b",
                        "tntmux/ssh-password/v1/a",
                        "tntmux/ssh-password/v1/b",
                    ),
                    cipher.aads,
                    "$mode exact per-operation AAD after clears",
                )
                assertEquals(suspendStore, storeSuspensions > 0, "$mode exercised store scheduling")
                assertEquals(
                    suspendCrypto,
                    cryptoDispatches > 0,
                    "$mode exercised crypto scheduling",
                )
            }
        }
    }

    @Test
    fun retainPasswordsPrunesUnretainedHostsKeepsTokenAndReportsCorruptStore(): Unit = runBlocking {
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val secretFile = temporaryFolder.newFolder("retain-passwords").resolve("secrets.json")
            val repository =
                DataStoreTokenRepository(
                    DataStoreFactory.create(
                        serializer = SecretSettingsSerializer,
                        scope = dataStoreScope,
                        produceFile = { secretFile },
                    ),
                    RecordingCipher(),
                )
            repository.saveToken("tskey-api-secret")
            repository.savePassword("host-a", "alpha-secret")
            repository.savePassword("host-b", "beta-secret")

            // Retaining all existing IDs is a no-op.
            repository.retainPasswords(setOf("host-a", "host-b"))
            assertEquals("alpha-secret", repository.readPassword("host-a"), "host-a kept")
            assertEquals("beta-secret", repository.readPassword("host-b"), "host-b kept")

            // Pruning drops unretained hosts while preserving retained passwords and token.
            repository.retainPasswords(setOf("host-a"))
            assertEquals("alpha-secret", repository.readPassword("host-a"), "retained password")
            assertEquals(null, repository.readPassword("host-b"), "pruned password")
            assertEquals("tskey-api-secret", repository.readToken(), "token preserved")

            // Corrupt store surfaces PasswordStoreCorrupt.
            val corruptStore =
                object : DataStore<SecretSettings> {
                    override val data =
                        flow<SecretSettings> {
                            throw androidx.datastore.core.CorruptionException("corrupt")
                        }

                    override suspend fun updateData(
                        transform: suspend (SecretSettings) -> SecretSettings,
                    ): SecretSettings = throw androidx.datastore.core.CorruptionException("corrupt")
                }
            expectSuspendThrows<PasswordStoreCorrupt> {
                DataStoreTokenRepository(corruptStore, RecordingCipher())
                    .retainPasswords(emptySet())
            }

            // Default interface implementation is a no-op.
            val stub =
                object : PasswordRepository {
                    override suspend fun readPassword(hostId: String): String? = null

                    override suspend fun savePassword(hostId: String, password: String) = Unit

                    override suspend fun clearPassword(hostId: String) = Unit
                }
            stub.retainPasswords(emptySet())
        } finally {
            dataStoreScope.cancel()
        }
    }
}

private class RecordingCipher : TokenCipher {
    val aads = mutableListOf<String>()

    override fun encrypt(
        plaintext: ByteArray,
        aad: ByteArray,
    ): EncryptedToken {
        aads += aad.toString(Charsets.UTF_8)
        return EncryptedToken(
            keyAlias = "tntmux-secrets-v1",
            ivBase64 = Base64.getEncoder().encodeToString(ByteArray(12)),
            ciphertextBase64 = Base64.getEncoder().encodeToString(plaintext + ByteArray(16)),
        )
    }

    override fun decrypt(
        token: EncryptedToken,
        aad: ByteArray,
    ): ByteArray {
        aads += aad.toString(Charsets.UTF_8)
        val raw = Base64.getDecoder().decode(token.ciphertextBase64)
        return raw.copyOf(raw.size - 16)
    }
}
