package com.tntmux.core.secrets

import androidx.datastore.core.CorruptionException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class SecretSettingsFormatTest {
    private inline fun <reified T : Throwable> expectThrows(block: () -> Unit): T =
        try {
            block()
            throw AssertionError("expected ${T::class.java.simpleName}")
        } catch (error: Throwable) {
            if (error is T) error else throw error
        }

    @Test
    fun secretCodecAndSerializerRejectMalformedPayloadsWithActionableErrors() = runTest {
        val base64 = Base64.getEncoder()
        val valid =
            EncryptedToken(
                "tntmux-secrets-v1",
                base64.encodeToString(ByteArray(12)),
                base64.encodeToString(ByteArray(16)),
            )
        for (encrypted in
            listOf(
                valid.copy(ivBase64 = "!"),
                valid.copy(ciphertextBase64 = "!"),
                valid.copy(ciphertextBase64 = base64.encodeToString(ByteArray(15))),
            )) {
            validationExpect<IllegalArgumentException> {
                SecretSettingsCodec.encode(SecretSettings(token = encrypted))
            }
        }
        for (hostId in listOf("", " ", "host\u0001")) {
            assertEquals(
                "Invalid password host id",
                validationExpect<IllegalArgumentException> {
                        SecretSettingsCodec.encode(
                            SecretSettings(passwords = mapOf(hostId to valid)),
                        )
                    }
                    .message,
            )
        }
        assertEquals(
            "Unsupported secret-settings schema 99",
            validationExpect<IllegalArgumentException> {
                    SecretSettingsCodec.encode(SecretSettings(schema = 99))
                }
                .message,
        )
        validationExpect<IllegalArgumentException> {
            SecretSettingsCodec.decode(ByteArray(64 * 1024 + 1))
        }
        validationExpect<IllegalArgumentException> {
            SecretSettingsCodec.encode(
                SecretSettings(passwords = (0..1000).associate { "host-$it" to valid }),
            )
        }
        for ((bytes, message) in
            listOf(
                "{broken".encodeToByteArray() to "Secret settings JSON is malformed",
                byteArrayOf(0xc3.toByte()) to "Secret settings are not valid UTF-8",
                ByteArray(64 * 1024 + 1) to "Secret settings are too large",
            )) {
            val error =
                validationExpectSuspend<CorruptionException> {
                    SecretSettingsSerializer.readFrom(ByteArrayInputStream(bytes))
                }
            assertEquals(message, error.message)
            assertNotNull(error.cause)
        }
        assertEquals(SecretSettings(), SecretSettingsSerializer.defaultValue)
        val settings = SecretSettings(token = valid, passwords = mapOf("host-1" to valid))
        val output = ByteArrayOutputStream()
        SecretSettingsSerializer.writeTo(settings, output)
        assertEquals(
            settings,
            SecretSettingsSerializer.readFrom(ByteArrayInputStream(output.toByteArray())),
        )
    }

    @Test
    fun validatesTheEncryptedTokenEnvelope() {
        val secrets =
            SecretSettings(
                token =
                    EncryptedToken(
                        keyAlias = "tntmux-secrets-v1",
                        ivBase64 = "AAAAAAAAAAAAAAAA",
                        ciphertextBase64 = "AAAAAAAAAAAAAAAAAAAAAA==",
                    ),
            )
        assertEquals(
            "secret round trip",
            secrets,
            SecretSettingsCodec.decode(SecretSettingsCodec.encode(secrets)),
        )
        expectThrows<IllegalArgumentException> {
            SecretSettingsCodec.decode(byteArrayOf(0x7b, 0x22, 0xc3.toByte(), 0x22, 0x7d))
        }
        val blankAlias =
            expectThrows<IllegalArgumentException> {
                SecretSettingsCodec.decode(
                    """{"schema":1,"token":{"keyAlias":" ","ivBase64":"AAAAAAAAAAAAAAAA","ciphertextBase64":"AAAAAAAAAAAAAAAAAAAAAA=="}}"""
                        .toByteArray(),
                )
            }
        assertEquals("blank alias", "Invalid encrypted-token key alias", blankAlias.message)
    }
}

private inline fun <reified T : Throwable> validationExpect(action: () -> Unit): T {
    try {
        action()
    } catch (error: Throwable) {
        if (error is T) return error
        throw error
    }
    throw AssertionError("Expected ${T::class.java.name}")
}

private suspend inline fun <reified T : Throwable> validationExpectSuspend(
    action: suspend () -> Unit,
): T {
    try {
        action()
    } catch (error: Throwable) {
        if (error is T) return error
        throw error
    }
    throw AssertionError("Expected ${T::class.java.name}")
}
