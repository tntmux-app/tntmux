package com.tntmux.core.connections

import com.tntmux.core.model.AuthFlavor
import com.tntmux.core.model.HostDraft
import com.tntmux.core.model.HostField
import com.tntmux.core.model.HostValidator
import com.tntmux.core.model.SavedHost
import org.junit.Test

class HostConnectionConfigTest {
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
    fun forwardsValidatedHostAddressPortUserAndKey() {
        val edge =
            HostValidator.validate(
                HostDraft(
                    displayName = "Agent VM",
                    address = "devbox",
                    port = "65535",
                    user = "alice+password",
                    authFlavor = AuthFlavor.SSH_KEY,
                    keyId = "key-0123456789abcdef",
                ),
            )
        val coreHost = checkNotNull(edge.value).toCoreHostConfig()
        assertEquals("devbox", coreHost.name, "FFI host address")
        assertEquals(65535.toUShort(), coreHost.port, "FFI host port")
        assertEquals("alice+password", coreHost.user, "Android must pass an explicit remote user")
        assertEquals("key-0123456789abcdef", coreHost.keyId, "FFI key id")
    }

    @Test
    fun rejectsMissingUserAndUnchosenKey() {
        val withoutUser = SavedHost("id", "Host", "host")
        validationExpect<IllegalArgumentException> { withoutUser.toCoreHostConfig() }
        validationExpect<IllegalArgumentException> {
            withoutUser.copy(user = "user", authFlavor = AuthFlavor.SSH_KEY).toCoreHostConfig()
        }
    }

    @Test
    fun mapsImportedKeysAcrossTheBindingsBoundary() {
        val draft =
            passwordDraft(password = "")
                .copy(authFlavor = AuthFlavor.SSH_KEY, keyId = "key-0123456789abcdef")
        val host = checkNotNull(HostValidator.validate(draft).value)
        val config = host.toCoreHostConfig()
        assertEquals("key-0123456789abcdef", config.keyId, "the core gets the key's id")
        assertEquals(null, config.passwordId, "no password asked for")
        assertFalse(config.allowDeviceKey, "only its own key")
        // Without a key it still loads, as a host that asks for one; the core can't connect it.
        val keyless = checkNotNull(HostValidator.validate(draft.copy(keyId = null)).value)
        assertEquals(null, keyless.keyId, "no key yet")
        val unusable =
            expectThrows<com.tntmux.core.connections.UnusableHostSettings> {
                keyless.toCoreHostConfig()
            }
        assertEquals("Choose an SSH key for this host", unusable.message, "what it needs")
        assertEquals(
            mapOf(HostField.SSH_KEY to "Stored SSH key id is invalid"),
            HostValidator.validate(draft.copy(keyId = "key one")).errors,
            "a malformed id",
        )
        // Another flavor keeps no key, and the core gets none.
        for (flavor in AuthFlavor.entries - AuthFlavor.SSH_KEY) {
            val other =
                checkNotNull(
                    HostValidator.validate(draft.copy(authFlavor = flavor, password = "pw")).value,
                )
            assertEquals(null, other.keyId, "$flavor keeps no key")
            assertEquals(null, other.toCoreHostConfig().keyId, "$flavor names no key")
        }
    }

    @Test
    fun credentialMessagesMatchTheAuthenticationType() {
        val host = savedHost(AuthFlavor.SSH_KEY).copy(keyId = "key-0123456789abcdef")
        // A key the core couldn't read says it's the key, and how to recover; any other host's is
        // its password.
        assertEquals(
            com.tntmux.core.connections.SAVED_KEY_LOST,
            com.tntmux.core.connections.credentialUnavailableMessage(host, lost = true),
            "key lost",
        )
        assertEquals(
            com.tntmux.core.connections.SAVED_KEY_BUSY,
            com.tntmux.core.connections.credentialUnavailableMessage(host, lost = false),
            "key busy",
        )
        val passwordHost = savedHost(authFlavor = AuthFlavor.PASSWORD)
        assertEquals(
            com.tntmux.core.connections.SAVED_PASSWORD_LOST,
            com.tntmux.core.connections.credentialUnavailableMessage(passwordHost, true),
            "lost",
        )
        assertEquals(
            com.tntmux.core.connections.SAVED_PASSWORD_BUSY,
            com.tntmux.core.connections.credentialUnavailableMessage(passwordHost, false),
            "busy",
        )
    }

    @Test
    fun coreConfigPassesPasswordOnlyForPasswordFlavor() {
        // The config names the saved password by the host's id; the secret itself never crosses in
        // it.
        val passwordHost = savedHost(authFlavor = AuthFlavor.PASSWORD, passwordSaved = true)
        assertEquals(
            passwordHost.id,
            passwordHost.toCoreHostConfig().passwordId,
            "password host mapping",
        )
        assertEquals(
            passwordHost.id,
            passwordHost.copy(passwordSaved = false).toCoreHostConfig().passwordId,
            "the core asks even when the marker is stale",
        )

        val tailscale = savedHost(authFlavor = AuthFlavor.TAILSCALE_SSH)
        assertEquals(null, tailscale.toCoreHostConfig().passwordId, "none auth names no password")
        val keyed = savedHost(authFlavor = AuthFlavor.SSH_KEY).copy(keyId = "key-1")
        assertEquals(null, keyed.toCoreHostConfig().passwordId, "key auth names no password")
        assertFalse(
            passwordHost.toCoreHostConfig().toString().contains("s3cret"),
            "no secret to print",
        )
        for (flavor in AuthFlavor.entries) {
            val host = savedHost(authFlavor = flavor).copy(keyId = "key-1")
            assertEquals(
                flavor == AuthFlavor.PASSWORD,
                host.toCoreHostConfig().allowDeviceKey,
                "permission independent of secret",
            )
        }
    }

    @Test
    fun deviceKeyInstallCommandIsUniqueAndValidated() {
        val keyLine = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAITest tntmux-android"
        val first = deviceKeyInstallCommand(keyLine)
        val second = deviceKeyInstallCommand(keyLine)
        assertFalse(first == second, "install command must use a unique filename per call")
        val filePattern = Regex("tntmux-device-[0-9a-f]{8}\\.pub")
        assertTrue(filePattern.containsMatchIn(first), "filename pattern missing")
        assertTrue(first.contains(keyLine), "public key line missing from command")

        val fixed = deviceKeyInstallCommand(keyLine, randomSuffix = { "deadbeef" })
        assertEquals(
            "umask 077; mkdir -p ~/.ssh && cat > ~/tntmux-device-deadbeef.pub <<'EOF' && " +
                "{ grep -qxF -f ~/tntmux-device-deadbeef.pub ~/.ssh/authorized_keys 2>/dev/null || " +
                "{ { [ ! -s ~/.ssh/authorized_keys ] || [ -z \"\$(tail -c1 ~/.ssh/authorized_keys)\" ] || " +
                "echo >> ~/.ssh/authorized_keys; } && cat ~/tntmux-device-deadbeef.pub >> ~/.ssh/authorized_keys; }; } && " +
                "chmod 600 ~/.ssh/authorized_keys && rm ~/tntmux-device-deadbeef.pub && " +
                "echo 'TNTmux device key installed'\n" +
                "$keyLine\n" +
                "EOF",
            fixed,
            "install command shape",
        )

        expectThrows<IllegalArgumentException> { deviceKeyInstallCommand("ssh-rsa AAAA test") }
        expectThrows<IllegalArgumentException> { deviceKeyInstallCommand("garbage") }
        expectThrows<IllegalArgumentException> {
            deviceKeyInstallCommand("ssh-ed25519 AAAA\nrm -rf ~")
        }
        expectThrows<IllegalArgumentException> {
            deviceKeyInstallCommand("ssh-ed25519 AAAA\rrm -rf ~")
        }
        expectThrows<IllegalArgumentException> {
            deviceKeyInstallCommand(keyLine, randomSuffix = { "../../../../etc/cron.d/x" })
        }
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
