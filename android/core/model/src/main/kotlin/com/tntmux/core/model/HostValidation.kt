package com.tntmux.core.model

import com.tntmux.core.model.text.isDisplaySafe
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Locale
import java.util.UUID

data class HostDraft(
    val id: String? = null,
    val displayName: String = "",
    val address: String = "",
    val port: String = "22",
    val user: String = "",
    val authFlavor: AuthFlavor = AuthFlavor.TAILSCALE_SSH,
    val favorite: Boolean = false,
    val password: String = "",
    val passwordSaved: Boolean = false,
    /** Its title bar color as typed or chosen: blank for none. */
    val barColor: String = "",
    /** The imported key chosen for [AuthFlavor.SSH_KEY], if any. */
    val keyId: String? = null,
)

enum class HostField {
    ID,
    DISPLAY_NAME,
    ADDRESS,
    PORT,
    USER,
    PASSWORD,
    BAR_COLOR,
    SSH_KEY,
}

data class HostValidation(
    val value: SavedHost?,
    val errors: Map<HostField, String>,
) {
    val isValid: Boolean
        get() = value != null
}

/** Why a typed title bar color can't be saved. */
const val BAR_COLOR_PROBLEM = "Use a color like #5D86CF"

fun SavedHost.toDraft(): HostDraft =
    HostDraft(
        id = id,
        displayName = displayName,
        address = address,
        port = port.toString(),
        user = user.orEmpty(),
        authFlavor = authFlavor,
        favorite = favorite,
        passwordSaved = passwordSaved,
        barColor = barColor.orEmpty(),
        keyId = keyId,
    )

fun sortedHosts(hosts: Iterable<SavedHost>): List<SavedHost> =
    hosts.sortedWith(
        compareByDescending<SavedHost> { it.favorite }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.displayName }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.address }
            .thenBy { it.port }
            .thenBy { it.user.orEmpty() }
            .thenBy { it.id },
    )

object HostValidator {
    private const val MAX_ID = 128
    private const val MAX_DISPLAY_NAME = 80
    private const val MAX_ADDRESS = 253
    private const val MAX_USER = 64
    private val userPattern = Regex("[A-Za-z0-9._+-]+")

    fun validate(
        draft: HostDraft,
        idFactory: () -> String = { UUID.randomUUID().toString() },
    ): HostValidation {
        val errors = linkedMapOf<HostField, String>()

        val requestedId = draft.id?.trim()
        if (draft.id != null && !validId(requestedId)) {
            errors[HostField.ID] = "Stored host id is invalid"
        }

        val displayName =
            try {
                normalizeDisplayName(draft.displayName)
            } catch (error: IllegalArgumentException) {
                errors[HostField.DISPLAY_NAME] = error.message ?: "Invalid name"
                null
            }

        val address =
            try {
                normalizeAddress(draft.address)
            } catch (error: IllegalArgumentException) {
                errors[HostField.ADDRESS] = error.message ?: "Invalid host address"
                null
            }

        val port = draft.port.trim().toIntOrNull()
        if (port == null || port !in 1..65535) {
            errors[HostField.PORT] = "Port must be between 1 and 65535"
        }

        val user = draft.user.trim().ifEmpty { null }
        if (user == null) {
            errors[HostField.USER] = "SSH user is required on Android"
        } else if (user.length > MAX_USER || !userPattern.matches(user)) {
            errors[HostField.USER] =
                "User may contain letters, digits, dot, underscore, plus, and hyphen"
        }

        // A saved host may have no key yet: it loads, and the editor asks for one ([keyProblem]).
        // The reserved `"device"` id names this device's own key, never an imported host key.
        val keyId = draft.keyId.takeIf { draft.authFlavor == AuthFlavor.SSH_KEY }
        if (keyId != null && (!validId(keyId) || keyId == RESERVED_DEVICE_KEY_ID)) {
            errors[HostField.SSH_KEY] = "Stored SSH key id is invalid"
        }

        val barColor =
            draft.barColor
                .takeIf { it.isNotBlank() }
                ?.let { typed ->
                    barHex(typed).also {
                        if (it == null) errors[HostField.BAR_COLOR] = BAR_COLOR_PROBLEM
                    }
                }

        var passwordPresent = false
        if (draft.authFlavor == AuthFlavor.PASSWORD) {
            if (draft.password.isEmpty()) {
                if (!draft.passwordSaved) {
                    errors[HostField.PASSWORD] = "An SSH password is required"
                }
            } else {
                try {
                    PasswordPolicy.normalize(draft.password)
                    passwordPresent = true
                } catch (error: IllegalArgumentException) {
                    errors[HostField.PASSWORD] = error.message ?: "Invalid SSH password"
                }
            }
        }

        if (
            errors.isNotEmpty() ||
                displayName == null ||
                address == null ||
                port == null ||
                user == null
        ) {
            return HostValidation(null, errors)
        }

        val id = requestedId ?: idFactory()
        require(validId(id)) { "Host id factory returned an invalid id" }
        val host =
            SavedHost(
                id = id,
                displayName = displayName,
                address = address,
                port = port,
                user = user,
                authFlavor = draft.authFlavor,
                favorite = draft.favorite,
                passwordSaved =
                    draft.authFlavor == AuthFlavor.PASSWORD &&
                        (draft.passwordSaved || passwordPresent),
                barColor = barColor,
                keyId = keyId,
            )
        return HostValidation(host, emptyMap())
    }

    /**
     * Why the editor won't save [draft] while [imported] are the app's keys, or null when it may:
     * an SSH-key host needs one of them.
     */
    fun keyProblem(
        draft: HostDraft,
        imported: Set<String>,
    ): String? =
        when {
            draft.authFlavor != AuthFlavor.SSH_KEY -> null
            draft.keyId == null -> "Choose or import an SSH key"
            draft.keyId !in imported -> "This host's key is gone. Choose or import another."
            else -> null
        }

    fun normalizeDisplayName(raw: String): String {
        val displayName = raw.trim()
        require(displayName.isNotEmpty()) { "Name is required" }
        require(displayName.length <= MAX_DISPLAY_NAME && displayName.isDisplaySafe()) {
            "Name must be at most $MAX_DISPLAY_NAME printable characters"
        }
        return displayName
    }

    fun normalizeAddress(raw: String): String {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "Host address is required" }
        require(trimmed.length <= MAX_ADDRESS) { "Host address is too long" }
        require(trimmed.none { it.isWhitespace() || it.isISOControl() }) {
            "Host address cannot contain whitespace or controls"
        }
        require(
            "://" !in trimmed &&
                trimmed.none {
                    it == '@' || it == '/' || it == '\\' || it == '?' || it == '#' || it == '%'
                },
        ) {
            "Enter a host or MagicDNS name, not a URI"
        }

        val unbracketed =
            if (trimmed.startsWith("[")) {
                require(
                    trimmed.endsWith("]") &&
                        trimmed.count { it == '[' } == 1 &&
                        trimmed.count { it == ']' } == 1,
                ) {
                    "Invalid bracketed IPv6 address"
                }
                trimmed.substring(1, trimmed.length - 1)
            } else {
                require('[' !in trimmed && ']' !in trimmed) { "Invalid host address brackets" }
                trimmed
            }

        if (':' in unbracketed) {
            val parsed = runCatching {
                InetAddress.getByName(unbracketed)
            }
                .getOrElse { throw IllegalArgumentException("Invalid IPv6 address") }
            require(parsed is Inet6Address) { "Invalid IPv6 address" }
            return requireNotNull(parsed.hostAddress).substringBefore('%').lowercase(Locale.ROOT)
        }

        val withoutDot = unbracketed.removeSuffix(".")
        require(withoutDot.isNotEmpty()) { "Host address is required" }

        if (withoutDot.all { it.isDigit() || it == '.' }) {
            val parts = withoutDot.split('.')
            require(
                parts.size == 4 &&
                    parts.all { part ->
                        part.isNotEmpty() && part.all(Char::isDigit) && part.toIntOrNull() in 0..255
                    },
            ) {
                "Invalid IPv4 address"
            }
            return parts.joinToString(".") { it.toInt().toString() }
        }

        require(withoutDot.length <= MAX_ADDRESS) { "Host address is too long" }
        val labels = withoutDot.split('.')
        require(labels.all(::validHostnameLabel)) {
            "Host names use letters, digits, and interior hyphens"
        }
        return withoutDot.lowercase(Locale.ROOT)
    }

    private fun validHostnameLabel(label: String): Boolean =
        label.isNotEmpty() &&
            label.length <= 63 &&
            label.first().isLetterOrDigit() &&
            label.last().isLetterOrDigit() &&
            label.all { it.isLetterOrDigit() || it == '-' } &&
            label.all { it.code < 128 }

    private fun validId(id: String?): Boolean =
        id != null &&
            id.isNotEmpty() &&
            id.length <= MAX_ID &&
            id.isDisplaySafe() &&
            id.none(Char::isWhitespace)
}
