package com.tntmux.core.secrets

import androidx.datastore.core.DataStoreFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TokenRepositoryResponsivenessTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private fun assertTrue(
        condition: Boolean,
        message: String,
    ) {
        if (!condition) throw AssertionError(message)
    }

    @Test
    fun tokenEncryptionLeavesTheCallerResponsive() = runBlocking {
        val uiDispatcher =
            Executors.newSingleThreadExecutor { Thread(it, "token-test-ui") }
                .asCoroutineDispatcher()
        val cryptoDispatcher =
            Executors.newSingleThreadExecutor { Thread(it, "token-test-crypto") }
                .asCoroutineDispatcher()
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val cipherStarted = CountDownLatch(1)
            val releaseCipher = CountDownLatch(1)
            val cipher =
                object : TokenCipher {
                    override fun encrypt(
                        plaintext: ByteArray,
                        aad: ByteArray,
                    ): EncryptedToken {
                        cipherStarted.countDown()
                        check(releaseCipher.await(2, TimeUnit.SECONDS)) {
                            "cipher test gate timed out"
                        }
                        return EncryptedToken(
                            keyAlias = "tntmux-secrets-v1",
                            ivBase64 = "AAAAAAAAAAAAAAAA",
                            ciphertextBase64 = "AAAAAAAAAAAAAAAAAAAAAA==",
                        )
                    }

                    override fun decrypt(
                        token: EncryptedToken,
                        aad: ByteArray,
                    ): ByteArray = "token".toByteArray()
                }
            val secretFile = temporaryFolder.newFolder("slow-token-store").resolve("secrets.json")
            val tokenRepository =
                DataStoreTokenRepository(
                    DataStoreFactory.create(
                        serializer = SecretSettingsSerializer,
                        scope = dataStoreScope,
                        produceFile = { secretFile },
                    ),
                    cipher,
                    cryptoDispatcher,
                )
            val save =
                CoroutineScope(uiDispatcher).async { tokenRepository.saveToken("valid-token") }
            assertTrue(cipherStarted.await(1, TimeUnit.SECONDS), "slow cipher never started")
            withTimeout(1_000) { withContext(uiDispatcher) { Unit } }
            releaseCipher.countDown()
            save.await()
        } finally {
            dataStoreScope.cancel()
            uiDispatcher.close()
            cryptoDispatcher.close()
        }
    }
}
