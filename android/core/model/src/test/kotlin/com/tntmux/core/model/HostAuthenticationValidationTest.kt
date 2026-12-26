package com.tntmux.core.model

import org.junit.Test

class HostAuthenticationValidationTest {
    private fun passwordDraft(
        password: String,
        passwordSaved: Boolean = false,
        address: String = "devbox",
    ): HostDraft =
        HostDraft(
            displayName = "Agent VM",
            address = address,
            user = "tntmux",
            authFlavor = AuthFlavor.PASSWORD,
            password = password,
            passwordSaved = passwordSaved,
        )

    private fun assertPasswordError(
        draft: HostDraft,
        message: String,
    ) {
        val validation = HostValidator.validate(draft)
        assertTrue(HostField.PASSWORD in validation.errors, "expected password error: $message")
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

    @Test
    fun passwordsPreserveExactContent() {
        for (secret in
            listOf(
                " leading",
                "trailing ",
                " both ",
                " ",
                "\u2003",
                " café e\u0301 🌍 ",
                "x".repeat(1024),
            )) {
            assertEquals(
                secret,
                com.tntmux.core.model.PasswordPolicy.normalize(secret),
                "exact password",
            )
            assertTrue(
                HostValidator.validate(passwordDraft(password = secret)).isValid,
                "nonempty password",
            )
        }
        for (secret in listOf("", "\t", "\n", "\u0000", "x".repeat(1025))) {
            expectThrows<IllegalArgumentException> {
                com.tntmux.core.model.PasswordPolicy.normalize(secret)
            }
        }
        assertPasswordError(
            passwordDraft(password = "\t", passwordSaved = true),
            "invalid replacement",
        )
    }

    @Test
    fun validatorPasswordRules() {
        val missing = HostValidator.validate(passwordDraft(password = ""))
        assertFalse(missing.isValid, "password flavor must require a password on add")
        assertTrue(HostField.PASSWORD in missing.errors, "missing password field error")

        val kept = HostValidator.validate(passwordDraft(password = "", passwordSaved = true))
        assertTrue(kept.isValid, "blank password must keep the saved password while editing")
        assertEquals(true, kept.value?.passwordSaved, "kept password marker")

        val added = HostValidator.validate(passwordDraft(password = "  correct horse  "))
        assertTrue(added.isValid, "surrounding whitespace must be preserved")
        assertEquals(true, added.value?.passwordSaved, "new password marker")

        assertTrue(
            HostValidator.validate(passwordDraft(password = " ")).isValid,
            "spaces are a password",
        )
        assertPasswordError(passwordDraft(password = "x".repeat(1025)), "over-long password")
        assertPasswordError(passwordDraft(password = "pass\nword"), "control characters")
        assertEquals(
            null,
            HostValidator.validate(passwordDraft(password = "x".repeat(1024)))
                .errors[HostField.PASSWORD],
            "boundary length",
        )

        val noneAuth =
            HostValidator.validate(
                HostDraft(
                    displayName = "Agent VM",
                    address = "devbox",
                    user = "tntmux",
                    authFlavor = AuthFlavor.TAILSCALE_SSH,
                    passwordSaved = true,
                ),
            )
        assertTrue(noneAuth.isValid, "non-password flavor must not require a password")
        assertEquals(false, noneAuth.value?.passwordSaved, "password marker leaked to none auth")
    }

    @Test
    fun importedKeyValidationHandlesMissingAndMalformedKeys() {
        val draft =
            passwordDraft(password = "")
                .copy(authFlavor = AuthFlavor.SSH_KEY, keyId = "key-0123456789abcdef")
        val host = checkNotNull(HostValidator.validate(draft).value)
        assertEquals("key-0123456789abcdef", host.keyId, "the chosen key")
        assertEquals(false, host.passwordSaved, "no password")
        val keyless = checkNotNull(HostValidator.validate(draft.copy(keyId = null)).value)
        assertEquals(null, keyless.keyId, "no key yet")
        assertEquals(
            mapOf(HostField.SSH_KEY to "Stored SSH key id is invalid"),
            HostValidator.validate(draft.copy(keyId = "key one")).errors,
            "a malformed id",
        )
        assertEquals(
            mapOf(HostField.SSH_KEY to "Stored SSH key id is invalid"),
            HostValidator.validate(draft.copy(keyId = RESERVED_DEVICE_KEY_ID)).errors,
            "the reserved device key id",
        )
        // Other authentication types keep no key.
        for (flavor in AuthFlavor.entries - AuthFlavor.SSH_KEY) {
            val other =
                checkNotNull(
                    HostValidator.validate(draft.copy(authFlavor = flavor, password = "pw")).value,
                )
            assertEquals(null, other.keyId, "$flavor keeps no key")
        }
        // The editor saves an SSH-key host only with one of the app's keys.
        val imported = setOf("key-0123456789abcdef")
        assertEquals(null, HostValidator.keyProblem(draft, imported), "a key the app has")
        assertEquals(
            "Choose or import an SSH key",
            HostValidator.keyProblem(draft.copy(keyId = null), imported),
            "none chosen",
        )
        assertEquals(
            "This host's key is gone. Choose or import another.",
            HostValidator.keyProblem(draft, emptySet()),
            "gone",
        )
        assertEquals(
            null,
            HostValidator.keyProblem(
                draft.copy(authFlavor = AuthFlavor.PASSWORD, keyId = null),
                emptySet(),
            ),
            "another flavor needs none",
        )
    }
}
