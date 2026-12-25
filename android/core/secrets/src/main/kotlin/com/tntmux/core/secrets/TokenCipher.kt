package com.tntmux.core.secrets

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.tntmux.core.connections.TokenSecurityException
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.Serializable

internal const val KEY_ALIAS = "tntmux-secrets-v1"
internal const val GCM_TAG_BITS = 128
internal const val GCM_IV_BYTES = 12

@Serializable
data class EncryptedToken(
    val keyAlias: String,
    val ivBase64: String,
    val ciphertextBase64: String,
)

interface TokenCipher {
    fun encrypt(
        plaintext: ByteArray,
        aad: ByteArray,
    ): EncryptedToken

    fun decrypt(
        token: EncryptedToken,
        aad: ByteArray,
    ): ByteArray
}

/**
 * AES-GCM with a Keystore key under [alias]: by default [KEY_ALIAS], which the Tailscale token and
 * passwords use.
 */
class AndroidKeyStoreTokenCipher
internal constructor(
    private val openKeyStore: () -> KeyStore,
    private val createKey: (String) -> SecretKey,
    private val alias: String = KEY_ALIAS,
) : TokenCipher {
    constructor(
        alias: String = KEY_ALIAS,
    ) : this(::openAndroidKeyStore, ::generateAndroidSecretKey, alias)

    private val keyLock = Any()

    override fun encrypt(
        plaintext: ByteArray,
        aad: ByteArray,
    ): EncryptedToken =
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            cipher.updateAAD(aad)
            val iv = cipher.iv
            check(iv.size == GCM_IV_BYTES) { "AndroidKeyStore returned an unexpected GCM IV" }
            val ciphertext = cipher.doFinal(plaintext)
            EncryptedToken(
                keyAlias = alias,
                ivBase64 = Base64.getEncoder().encodeToString(iv),
                ciphertextBase64 = Base64.getEncoder().encodeToString(ciphertext),
            )
        } catch (error: TokenSecurityException) {
            throw error
        } catch (error: Exception) {
            throw TokenSecurityException("Unable to protect the secret", error)
        }

    /**
     * Opens [token], or throws [TokenSecurityException]. A token under another alias is refused
     * before the Keystore opens, and its `lostForGood` is true. The stored alias is only compared,
     * never looked up.
     */
    override fun decrypt(
        token: EncryptedToken,
        aad: ByteArray,
    ): ByteArray =
        try {
            require(token.keyAlias == alias) { "Unexpected token-key alias" }
            val iv = Base64.getDecoder().decode(token.ivBase64)
            val ciphertext = Base64.getDecoder().decode(token.ciphertextBase64)
            require(iv.size == GCM_IV_BYTES) { "Invalid encrypted-token IV" }
            require(ciphertext.size >= GCM_TAG_BITS / 8) { "Invalid encrypted-token payload" }

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(aad)
            cipher.doFinal(ciphertext)
        } catch (error: TokenSecurityException) {
            throw error
        } catch (error: Exception) {
            throw TokenSecurityException(
                "Stored secret cannot be decrypted; clear and replace it",
                error,
            )
        }

    private fun key(): SecretKey =
        synchronized(keyLock) {
            try {
                val keyStore = openKeyStore()
                (keyStore.getKey(alias, null) as? SecretKey) ?: createKey(alias)
            } catch (error: Exception) {
                throw TokenSecurityException("AndroidKeyStore is unavailable", error)
            }
        }
}

private fun openAndroidKeyStore(): KeyStore =
    KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

private fun generateAndroidSecretKey(alias: String): SecretKey {
    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
    generator.init(
        KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build(),
    )
    return generator.generateKey()
}
