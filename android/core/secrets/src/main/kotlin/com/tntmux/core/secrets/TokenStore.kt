package com.tntmux.core.secrets

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import com.tntmux.core.data.readBounded
import com.tntmux.core.model.PasswordPolicy
import com.tntmux.core.model.TokenPolicy
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val SECRET_SCHEMA = 1
private const val MAX_SECRET_BYTES = 64 * 1024
private const val MAX_PASSWORD_HOST_ID_CHARS = 128
private const val MAX_KEY_ALIAS_CHARS = 128
private val TOKEN_AAD = "tntmux/tailscale-api-token/v1".toByteArray(Charsets.UTF_8)

private fun passwordAad(hostId: String): ByteArray =
    "tntmux/ssh-password/v1/$hostId".toByteArray(Charsets.UTF_8)

@Serializable
data class SecretSettings(
    val schema: Int = SECRET_SCHEMA,
    val token: EncryptedToken? = null,
    val passwords: Map<String, EncryptedToken> = emptyMap(),
)

object SecretSettingsCodec {
    private val json = Json {
        encodeDefaults = true
        explicitNulls = false
        ignoreUnknownKeys = true
    }

    fun encode(settings: SecretSettings): ByteArray {
        val validated = validateSettings(settings)
        return json.encodeToString(validated).toByteArray(Charsets.UTF_8).also { bytes ->
            require(bytes.size <= MAX_SECRET_BYTES) { "Secret settings are too large" }
        }
    }

    fun decode(bytes: ByteArray): SecretSettings {
        require(bytes.size <= MAX_SECRET_BYTES) { "Secret settings are too large" }
        val settings = json.decodeFromString<SecretSettings>(decodeUtf8(bytes))
        return validateSettings(settings)
    }

    private fun validateSettings(settings: SecretSettings): SecretSettings {
        require(settings.schema == SECRET_SCHEMA) {
            "Unsupported secret-settings schema ${settings.schema}"
        }
        settings.token?.let { token -> validateEncrypted(token, "encrypted-token") }
        settings.passwords.forEach { (hostId, encrypted) ->
            require(
                hostId.isNotBlank() &&
                    hostId.length <= MAX_PASSWORD_HOST_ID_CHARS &&
                    hostId.none { it.isWhitespace() || it.isISOControl() },
            ) {
                "Invalid password host id"
            }
            validateEncrypted(encrypted, "encrypted-password")
        }
        return settings
    }

    /**
     * Checks a secret's form, not which Keystore key sealed it. The cipher reports a secret under
     * another key as lost for good, so the user enters only that secret again, and the store's
     * other secrets stay readable.
     */
    private fun validateEncrypted(
        encrypted: EncryptedToken,
        label: String,
    ) {
        require(
            encrypted.keyAlias.isNotBlank() &&
                encrypted.keyAlias.length <= MAX_KEY_ALIAS_CHARS &&
                encrypted.keyAlias.none(Char::isISOControl),
        ) {
            "Invalid $label key alias"
        }
        val iv = decodeBase64(encrypted.ivBase64, "$label IV")
        val ciphertext = decodeBase64(encrypted.ciphertextBase64, "$label payload")
        require(iv.size == GCM_IV_BYTES) { "Invalid $label IV" }
        require(ciphertext.size >= GCM_TAG_BITS / 8) { "Invalid $label payload" }
    }

    private fun decodeBase64(
        value: String,
        label: String,
    ): ByteArray =
        try {
            Base64.getDecoder().decode(value)
        } catch (error: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid $label", error)
        }

    private fun decodeUtf8(bytes: ByteArray): String =
        try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (error: Exception) {
            throw IllegalArgumentException("Secret settings are not valid UTF-8", error)
        }
}

object SecretSettingsSerializer : Serializer<SecretSettings> {
    override val defaultValue: SecretSettings = SecretSettings()

    override suspend fun readFrom(input: InputStream): SecretSettings =
        try {
            SecretSettingsCodec.decode(
                input.readBounded(MAX_SECRET_BYTES, "Secret settings are too large"),
            )
        } catch (error: SerializationException) {
            throw CorruptionException("Secret settings JSON is malformed", error)
        } catch (error: IllegalArgumentException) {
            throw CorruptionException(error.message ?: "Secret settings are invalid", error)
        }

    override suspend fun writeTo(
        t: SecretSettings,
        output: OutputStream,
    ) {
        output.write(SecretSettingsCodec.encode(t))
    }
}

interface TokenRepository {
    val configured: Flow<Boolean>

    suspend fun readToken(): String?

    suspend fun saveToken(token: String)

    suspend fun clearToken()
}

/** The password store's contents fail to decode. */
class PasswordStoreCorrupt(cause: Throwable) : IOException(cause.message, cause)

/** Reads and updates saved passwords. A corrupt store throws [PasswordStoreCorrupt]. */
interface PasswordRepository {
    suspend fun readPassword(hostId: String): String?

    suspend fun savePassword(
        hostId: String,
        password: String,
    )

    suspend fun clearPassword(hostId: String)

    /** Removes saved passwords whose host id is not in [hostIds], keeping the Tailscale token. */
    suspend fun retainPasswords(hostIds: Set<String>) = Unit
}

class DataStoreTokenRepository
internal constructor(
    private val store: DataStore<SecretSettings>,
    private val cipher: TokenCipher,
    private val cryptoDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : TokenRepository, PasswordRepository {
    override val configured: Flow<Boolean> = store.data.map { it.token != null }

    override suspend fun readToken(): String? {
        val encrypted = store.data.first().token ?: return null
        return withContext(cryptoDispatcher) {
            cipher.decrypt(encrypted, TOKEN_AAD).toString(Charsets.UTF_8)
        }
    }

    override suspend fun saveToken(token: String) {
        val normalized = TokenPolicy.normalize(token)
        val encrypted =
            withContext(cryptoDispatcher) {
                cipher.encrypt(normalized.toByteArray(Charsets.UTF_8), TOKEN_AAD)
            }
        store.updateData { it.copy(token = encrypted) }
    }

    override suspend fun clearToken() {
        store.updateData { it.copy(token = null) }
    }

    override suspend fun readPassword(hostId: String): String? {
        val encrypted = fromPasswordStore { store.data.first().passwords[hostId] } ?: return null
        return withContext(cryptoDispatcher) {
            cipher.decrypt(encrypted, passwordAad(hostId)).toString(Charsets.UTF_8)
        }
    }

    override suspend fun savePassword(
        hostId: String,
        password: String,
    ) {
        val normalized = PasswordPolicy.normalize(password)
        val encrypted =
            withContext(cryptoDispatcher) {
                cipher.encrypt(normalized.toByteArray(Charsets.UTF_8), passwordAad(hostId))
            }
        fromPasswordStore {
            store.updateData { it.copy(passwords = it.passwords + (hostId to encrypted)) }
        }
    }

    override suspend fun clearPassword(hostId: String) {
        fromPasswordStore { store.updateData { it.copy(passwords = it.passwords - hostId) } }
    }

    override suspend fun retainPasswords(hostIds: Set<String>) {
        fromPasswordStore {
            store.updateData { current ->
                val kept = current.passwords.filterKeys { it in hostIds }
                if (kept.size == current.passwords.size) current else current.copy(passwords = kept)
            }
        }
    }

    private inline fun <T> fromPasswordStore(operation: () -> T): T =
        try {
            operation()
        } catch (error: CorruptionException) {
            throw PasswordStoreCorrupt(error)
        }

    companion object {
        fun create(
            context: Context,
            scope: CoroutineScope,
            cipher: TokenCipher = AndroidKeyStoreTokenCipher(),
        ): DataStoreTokenRepository {
            val appContext = context.applicationContext
            val dataStore =
                DataStoreFactory.create(
                    serializer = SecretSettingsSerializer,
                    scope = scope,
                    produceFile = {
                        File(appContext.filesDir, "datastore/secrets.json")
                    },
                )
            return DataStoreTokenRepository(dataStore, cipher)
        }
    }
}
