package com.tntmux.core.model

import com.tntmux.core.model.text.isDisplaySafe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostInputBoundariesTest {
    @Test
    fun validationRejectsEachFieldBoundaryWithoutChangingOtherValidFields() {
        val valid = HostDraft(displayName = "Host", address = "host", port = "22", user = "user")
        for ((draft, field) in
            listOf(
                valid.copy(displayName = "x".repeat(81)) to HostField.DISPLAY_NAME,
                valid.copy(displayName = "") to HostField.DISPLAY_NAME,
                valid.copy(address = "x".repeat(254)) to HostField.ADDRESS,
                valid.copy(port = "not-numeric") to HostField.PORT,
                valid.copy(user = "u".repeat(65)) to HostField.USER,
                valid.copy(id = "x".repeat(129)) to HostField.ID,
                valid.copy(id = "hidden\u0001") to HostField.ID,
                valid.copy(id = " ") to HostField.ID,
                valid.copy(authFlavor = AuthFlavor.SSH_KEY, keyId = "k".repeat(129)) to
                    HostField.SSH_KEY,
            )) {
            val result = HostValidator.validate(draft) { "new-host" }
            assertFalse("expected $field: $draft", result.isValid)
            assertNull(result.value)
            assertEquals(setOf(field), result.errors.keys)
            assertTrue(result.errors.getValue(field).isNotBlank())
        }
        val maximum =
            valid.copy(
                displayName = "x".repeat(80),
                user = "u".repeat(64),
                id = "i".repeat(128),
                authFlavor = AuthFlavor.SSH_KEY,
                keyId = "k".repeat(128),
                port = "65535",
            )
        val accepted = HostValidator.validate(maximum) { error("existing id must be retained") }
        assertTrue(accepted.isValid)
        assertEquals(maximum, accepted.value!!.toDraft())
    }

    @Test
    fun addressNormalizationRejectsAmbiguousNumericAndMalformedBracketInputs() {
        val invalid =
            listOf(
                ".",
                "1.2.3",
                "1..2.3",
                "9999999999999.1.2.3",
                "[::invalid]",
                "::ffff:192.0.2.1",
                "[[::1]",
                "[::1]]",
                "host]",
                "host[",
                "host\\path",
                "host?query",
                "host\u0001name",
                "a".repeat(64) + ".host",
                "høst",
                "host_name",
            )
        for (address in invalid) {
            val error =
                validationExpect<IllegalArgumentException> {
                    HostValidator.normalizeAddress(address)
                }
            assertTrue("message missing for $address", error.message!!.isNotBlank())
        }
        assertEquals("255.0.1.2", HostValidator.normalizeAddress("255.000.001.002."))
        assertEquals(
            "a".repeat(63) + ".host",
            HostValidator.normalizeAddress("A".repeat(63) + ".HOST."),
        )
        assertEquals("node-1", HostValidator.normalizeAddress(" node-1 "))
    }

    @Test
    fun displaySafetyRejectsInvisibleAndUnstableCodePointsButKeepsOrdinaryUnicode() {
        for (codePoint in listOf(0x0001, 0x202e, 0x2028, 0x2029, 0xd800, 0xe000, 0x0378)) {
            val text = "before" + String(Character.toChars(codePoint)) + "after"
            assertFalse("unsafe U+${codePoint.toString(16)}", text.isDisplaySafe())
        }
        assertTrue("".isDisplaySafe())
        assertTrue("Host 🌍 café".isDisplaySafe())
        val withoutUser = SavedHost("id", "Host", "host")
        assertEquals("", withoutUser.toDraft().user)
    }

    @Test
    fun tokenLengthAndControlBoundariesHaveExactCanonicalResults() {
        assertEquals("x".repeat(4096), TokenPolicy.normalize(" " + "x".repeat(4096) + " "))
        assertEquals(
            "API token is too long",
            validationExpect<IllegalArgumentException> { TokenPolicy.normalize("x".repeat(4097)) }
                .message,
        )
        assertEquals(
            "API token is required",
            validationExpect<IllegalArgumentException> { TokenPolicy.normalize(" ") }.message,
        )
        assertEquals(
            "API token contains invalid characters",
            validationExpect<IllegalArgumentException> { TokenPolicy.normalize("a\u0001b") }
                .message,
        )
        validationExpect<IllegalArgumentException> { TokenPolicy.normalize("token\nheader") }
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
