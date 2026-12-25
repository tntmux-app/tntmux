package com.tntmux

import android.content.Context
import android.content.ContextWrapper
import com.tntmux.core.connections.TokenSecurityException
import com.tntmux.core.data.DataStoreHostRepository
import com.tntmux.core.discovery.DeviceSuggestion
import com.tntmux.core.discovery.DiscoveryService
import com.tntmux.core.keyvault.androidSshKeyVault
import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.toDraft
import com.tntmux.core.secrets.AndroidKeyStoreTokenCipher
import com.tntmux.core.secrets.DataStoreTokenRepository
import com.tntmux.core.secrets.EncryptedToken
import com.tntmux.core.secrets.PasswordRepository
import com.tntmux.core.secrets.SecretSettings
import com.tntmux.core.secrets.SecretSettingsCodec
import com.tntmux.core.secrets.TokenCipher
import com.tntmux.core.secrets.TokenRepository
import com.tntmux.core.tmux.AppCredentials
import com.tntmux.core.ui.UiMessage
import com.tntmux.feature.hosts.DiscoveryUi
import com.tntmux.feature.hosts.HostsUiState
import com.tntmux.feature.hosts.HostsViewModel
import com.tntmux.feature.hosts.R as HostsR
import com.tntmux.feature.hosts.SaveResult
import com.tntmux.ffi.CredentialFailure
import java.io.File
import java.io.IOException
import java.util.Base64
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class AppCredentialsWiringTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private fun credentialContext(name: String): Context {
        val directory = temporaryFolder.newFolder(name)
        return object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this

            override fun getFilesDir(): File = directory
        }
    }

    private fun savedHost(
        authFlavor: AuthFlavor,
        passwordSaved: Boolean = false,
    ): SavedHost =
        SavedHost(
            id = "host",
            displayName = "Agent VM",
            address = "devbox",
            user = "tntmux",
            authFlavor = authFlavor,
            passwordSaved = passwordSaved,
        )

    private suspend fun awaitReady(viewModel: HostsViewModel): HostsUiState.Ready =
        withTimeout(1_000) { viewModel.state.filterIsInstance<HostsUiState.Ready>().first() }

    @Test
    fun aSecretSealedUnderAnotherKeyIsAskedForAgainAndSavedUnderTheAppsKey(): Unit = runBlocking {
        // Write a token and password sealed under a different key alias.
        val envelope =
            """
            {"keyAlias":"other-secrets-v1","ivBase64":"AAAAAAAAAAAAAAAA",
             "ciphertextBase64":"AAAAAAAAAAAAAAAAAAAAAA=="}
            """
                .trimIndent()
        val context = credentialContext("other-key")
        val secretFile = context.filesDir.resolve("datastore/secrets.json")
        check(secretFile.parentFile!!.mkdirs())
        secretFile.writeText("""{"schema":1,"token":$envelope,"passwords":{"host":$envelope}}""")
        val other =
            EncryptedToken("other-secrets-v1", "AAAAAAAAAAAAAAAA", "AAAAAAAAAAAAAAAAAAAAAA==")
        // The app cipher rejects the alias before it opens the Keystore. Record the replacement
        // writes so the test can run offline on the JVM.
        val sealing = RecordingCipher()
        val cipher =
            object : TokenCipher {
                private val app = AndroidKeyStoreTokenCipher()

                override fun encrypt(plaintext: ByteArray, aad: ByteArray) =
                    sealing.encrypt(plaintext, aad)

                override fun decrypt(token: EncryptedToken, aad: ByteArray) =
                    app.decrypt(token, aad)
            }
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val secrets = DataStoreTokenRepository.create(context, storeScope, cipher)
            val host = savedHost(AuthFlavor.PASSWORD, passwordSaved = true)
            val hosts = DataStoreHostRepository.create(context, storeScope).apply { upsert(host) }
            val keys = androidSshKeyVault(context, storeScope)
            val viewModel = HostsViewModel(hosts, secrets, secrets, EmptyDiscovery, keys, scope)
            assertTrue(awaitReady(viewModel).tokenConfigured)
            viewModel.discover()
            val failed =
                withTimeout(1_000) {
                    viewModel.state.filterIsInstance<HostsUiState.Ready>().first {
                        it.discovery is DiscoveryUi.Failed
                    }
                }
            assertEquals(
                DiscoveryUi.Failed(
                    UiMessage.Literal("Stored secret cannot be decrypted; clear and replace it"),
                    replaceToken = true,
                ),
                failed.discovery,
            )
            val failure = runCatching {
                AppCredentials(secrets, keys).password(host.id)
            }
                .exceptionOrNull()
            assertTrue("Password read returned $failure", failure is CredentialFailure.Lost)
            assertEquals(
                "Reads changed the store",
                SecretSettings(token = other, passwords = mapOf("host" to other)),
                SecretSettingsCodec.decode(secretFile.readBytes()),
            )
            assertEquals(
                SaveResult.Saved,
                viewModel.submitHost(host.toDraft().copy(password = "pw-new")),
            )
            assertEquals(SaveResult.Saved, viewModel.saveToken("tskey-new"))
            assertEquals(
                listOf("tntmux/ssh-password/v1/host", "tntmux/tailscale-api-token/v1"),
                sealing.aads,
            )
            val saved = SecretSettingsCodec.decode(secretFile.readBytes())
            assertEquals(
                listOf("tntmux-secrets-v1", "tntmux-secrets-v1"),
                listOf(saved.passwords.getValue("host").keyAlias, saved.token?.keyAlias),
            )
        } finally {
            scope.cancel()
            storeScope.cancel()
        }
    }

    @Test
    fun aCorruptPasswordStoreStillLetsAHostGoAndStaysAsItWas(): Unit = runBlocking {
        val context = credentialContext("corrupt")
        val secretFile = context.filesDir.resolve("datastore/secrets.json")
        check(secretFile.parentFile!!.mkdirs())
        secretFile.writeText("{broken")
        // Schedule store responses on the next turn of the test's event loop so the delete
        // always suspends before each response.
        val storeScope =
            CoroutineScope(SupervisorJob() + coroutineContext[ContinuationInterceptor]!!)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val passwords =
                LaterTurnPasswords(
                    DataStoreTokenRepository.create(context, storeScope, RecordingCipher()),
                )
            val hosts = DataStoreHostRepository.create(context, storeScope)
            val host = savedHost(AuthFlavor.PASSWORD, passwordSaved = true)
            hosts.upsert(host)
            val keys = androidSshKeyVault(context, storeScope)
            val viewModel = HostsViewModel(hosts, NoTokens, passwords, EmptyDiscovery, keys, scope)
            awaitReady(viewModel)
            assertEquals(SaveResult.Saved, viewModel.deleteHost(host))
            assertEquals(0, hosts.snapshot().hosts.size)
            assertEquals(
                UiMessage.Resource(HostsR.string.hosts_removed_password_unreadable),
                (viewModel.state.value as HostsUiState.Ready).notice,
            )
            assertEquals("The corrupt store was replaced", "{broken", secretFile.readText())
            val kept = hosts.apply { upsert(host) }
            val keeping =
                HostsViewModel(
                    kept,
                    NoTokens,
                    UnavailablePasswordRepository,
                    EmptyDiscovery,
                    keys,
                    scope,
                )
            awaitReady(keeping)
            assertEquals(
                SaveResult.Failed(UiMessage.Resource(HostsR.string.hosts_remove_failed)),
                keeping.deleteHost(host),
            )
            assertEquals("A transient failure removed the host", 1, kept.snapshot().hosts.size)
        } finally {
            scope.cancel()
            storeScope.cancel()
        }
    }

    @Test
    fun tokenEncryptionFailureReachesTheHostEditorWithoutSavingAToken() = runBlocking {
        val context = credentialContext("failing-token-store")
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val viewModelScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val cipher =
                object : TokenCipher {
                    override fun encrypt(
                        plaintext: ByteArray,
                        aad: ByteArray,
                    ): EncryptedToken = throw TokenSecurityException("cipher unavailable")

                    override fun decrypt(
                        token: EncryptedToken,
                        aad: ByteArray,
                    ): ByteArray = throw TokenSecurityException("cipher unavailable")
                }

            val tokenRepository = DataStoreTokenRepository.create(context, dataStoreScope, cipher)
            val viewModel =
                HostsViewModel(
                    DataStoreHostRepository.create(context, dataStoreScope),
                    tokenRepository,
                    tokenRepository,
                    EmptyDiscovery,
                    androidSshKeyVault(context, dataStoreScope),
                    viewModelScope,
                )
            awaitReady(viewModel)
            assertEquals(
                SaveResult.Failed(UiMessage.Resource(HostsR.string.hosts_token_save_failed)),
                viewModel.saveToken("valid-token"),
            )
            assertFalse("Cipher failure persisted a token", tokenRepository.configured.first())
        } finally {
            viewModelScope.cancel()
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

private object UnavailablePasswordRepository : PasswordRepository {
    override suspend fun readPassword(hostId: String): String? = null

    override suspend fun savePassword(hostId: String, password: String) =
        error("Unexpected password save")

    override suspend fun clearPassword(hostId: String) {
        throw IOException("store unavailable")
    }
}

/** Calls [store] on a later turn of the caller's event loop. */
private class LaterTurnPasswords(private val store: PasswordRepository) : PasswordRepository {
    override suspend fun readPassword(hostId: String): String? {
        yield()
        return store.readPassword(hostId)
    }

    override suspend fun savePassword(hostId: String, password: String) {
        yield()
        store.savePassword(hostId, password)
    }

    override suspend fun clearPassword(hostId: String) {
        yield()
        store.clearPassword(hostId)
    }
}

private object NoTokens : TokenRepository {
    override val configured = flowOf(false)

    override suspend fun readToken(): String? = null

    override suspend fun saveToken(token: String) = error("Unexpected token save")

    override suspend fun clearToken() = error("Unexpected token clear")
}

private object EmptyDiscovery : DiscoveryService {
    override suspend fun discover(token: String): List<DeviceSuggestion> = emptyList()
}
