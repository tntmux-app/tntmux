package com.tntmux.core.model

import org.junit.Test

class HostValidationTest {
    private fun validDraft(
        displayName: String = "Devbox",
        address: String = "devbox",
        port: String = "22",
        user: String = "tntmux",
        authFlavor: AuthFlavor = AuthFlavor.TAILSCALE_SSH,
        keyId: String? = null,
    ): HostDraft =
        HostDraft(
            displayName = displayName,
            address = address,
            port = port,
            user = user,
            authFlavor = authFlavor,
            keyId = keyId,
        )

    @Test
    fun validatesAndNormalizesHostDrafts() {
        val invalidAddresses =
            listOf(
                "",
                "ssh://host",
                "user@host",
                "host/path",
                "host name",
                "host..name",
                "-host",
                "host-",
                "[::1",
                "999.1.1.1",
                "host#fragment",
                "host%zone",
            )
        invalidAddresses.forEach { address ->
            val result = HostValidator.validate(validDraft(address = address))
            assertFalse(result.isValid, "address should fail: $address")
            assertTrue(HostField.ADDRESS in result.errors, "address error missing: $address")
        }

        val validAddresses =
            listOf(
                "devbox" to "devbox",
                "HOST.tail123.ts.net." to "host.tail123.ts.net",
                "100.064.001.002" to "100.64.1.2",
                "[::1]" to "0:0:0:0:0:0:0:1",
                "2001:db8::1" to "2001:db8:0:0:0:0:0:1",
            )
        validAddresses.forEach { (address, normalized) ->
            val result =
                HostValidator.validate(validDraft(address = address), idFactory = { "fixed" })
            assertTrue(result.isValid, "address should pass: $address")
            assertEquals(normalized, result.value?.address, "address normalization")
            assertEquals("fixed", result.value?.id, "stable id factory")
        }

        assertFieldError(validDraft(displayName = "  "), HostField.DISPLAY_NAME)
        assertFieldError(validDraft(displayName = "safe\u202eevil"), HostField.DISPLAY_NAME)
        assertFieldError(validDraft(displayName = "safe\u2028evil"), HostField.DISPLAY_NAME)
        assertFieldError(validDraft(displayName = "unpaired-\ud800"), HostField.DISPLAY_NAME)
        assertFieldError(validDraft(port = "0"), HostField.PORT)
        assertFieldError(validDraft(port = "65536"), HostField.PORT)
        assertFieldError(validDraft(user = ""), HostField.USER)
        assertFieldError(validDraft(user = "root;rm"), HostField.USER)
        assertFieldError(
            validDraft(authFlavor = AuthFlavor.SSH_KEY, keyId = "key safe\u202eevil"),
            HostField.SSH_KEY,
        )

        assertTrue(
            HostValidator.validate(validDraft(displayName = "Unicode rocket \ud83d\ude80")).isValid,
            "valid supplementary Unicode should remain usable",
        )

        val edge =
            HostValidator.validate(
                validDraft(
                    port = "65535",
                    user = "alice+password",
                    authFlavor = AuthFlavor.SSH_KEY,
                    keyId = "key-0123456789abcdef",
                ),
            )
        assertTrue(edge.isValid, "legal edge values should pass")
        val firstPort = HostValidator.validate(validDraft(port = "1"))
        assertTrue(firstPort.isValid, "port 1 should pass")

        val noneWithKey =
            HostValidator.validate(
                validDraft(
                    authFlavor = AuthFlavor.TAILSCALE_SSH,
                    keyId = "key-0123456789abcdef",
                ),
            )
        assertEquals(null, noneWithKey.value?.keyId, "none auth must discard the key")
        assertFalse(
            HostValidator.validate(validDraft().copy(id = "bad id")).isValid,
            "stored id whitespace should fail",
        )
        expectThrows<IllegalArgumentException> {
            HostValidator.validate(validDraft(), idFactory = { "" })
        }
    }

    private fun assertFieldError(
        draft: HostDraft,
        field: HostField,
    ) {
        val validation = HostValidator.validate(draft)
        assertTrue(field in validation.errors, "expected field error $field")
    }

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
}
