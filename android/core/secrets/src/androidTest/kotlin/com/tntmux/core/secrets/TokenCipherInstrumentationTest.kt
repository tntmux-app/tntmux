package com.tntmux.core.secrets

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tntmux.core.connections.TokenSecurityException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

private const val TOKEN = "tskey-api-instrumentation-plaintext"

@RunWith(AndroidJUnit4::class)
class TokenCipherInstrumentationTest {
    @Test
    fun encryptionUsesFreshIvsAndRejectsAlteredCiphertextAndIvs() {
        val cipher = AndroidKeyStoreTokenCipher()
        val aad = "tntmux/tailscale-api-token/v1".toByteArray(Charsets.UTF_8)
        val first = cipher.encrypt(TOKEN.toByteArray(), aad)
        val second = cipher.encrypt(TOKEN.toByteArray(), aad)
        assertNotEquals("AES-GCM IV was reused", first.ivBase64, second.ivBase64)
        assertNotEquals(
            "AES-GCM ciphertext was reused",
            first.ciphertextBase64,
            second.ciphertextBase64,
        )
        assertEquals(TOKEN, cipher.decrypt(first, aad).toString(Charsets.UTF_8))

        val ciphertext = Base64.decode(first.ciphertextBase64, Base64.NO_WRAP)
        ciphertext[0] = (ciphertext[0].toInt() xor 1).toByte()
        val tamperedCiphertext =
            EncryptedToken(
                keyAlias = first.keyAlias,
                ivBase64 = first.ivBase64,
                ciphertextBase64 = Base64.encodeToString(ciphertext, Base64.NO_WRAP),
            )
        assertThrows(TokenSecurityException::class.java) { cipher.decrypt(tamperedCiphertext, aad) }

        val iv = Base64.decode(first.ivBase64, Base64.NO_WRAP)
        iv[0] = (iv[0].toInt() xor 1).toByte()
        val tamperedIv = first.copy(ivBase64 = Base64.encodeToString(iv, Base64.NO_WRAP))
        assertThrows(TokenSecurityException::class.java) { cipher.decrypt(tamperedIv, aad) }
    }
}
