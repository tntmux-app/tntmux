package com.tntmux.core.model

import com.tntmux.core.input.DEFAULT_EXTRA_KEY_ROWS
import kotlinx.serialization.Serializable

const val CONFIG_BACKUP_FORMAT = "tntmux-config"
const val CONFIG_BACKUP_SCHEMA = 1
const val MAX_CONFIG_BACKUP_BYTES = 2 * 1024 * 1024

/**
 * Non-secret portable snapshot of saved hosts, open workspace layout, and preferences. Passwords,
 * SSH keys, Tailscale tokens, host-key pins, diagnostics, and crash reports never belong here.
 */
@Serializable
data class ConfigBackup(
    val format: String = CONFIG_BACKUP_FORMAT,
    val schema: Int = CONFIG_BACKUP_SCHEMA,
    val hosts: HostCatalog = HostCatalog(),
    val workspace: SavedCollection = SavedCollection(),
    val preferences: SavedPreferences = SavedPreferences(),
)

/** Counts shown in the import preview before applying a [ConfigBackup]. */
data class ConfigBackupSummary(
    val hostCount: Int,
    val tileCount: Int,
    val sessionColorCount: Int,
    val macroCount: Int,
    val shortcutCount: Int,
    val hasCustomExtraKeys: Boolean,
    val passwordHostCount: Int,
    val sshKeyHostCount: Int,
)

/** Summarizes the non-secret contents of this backup for the import confirmation dialog. */
fun ConfigBackup.summary(): ConfigBackupSummary =
    ConfigBackupSummary(
        hostCount = hosts.hosts.size,
        tileCount = workspace.tiles.size,
        sessionColorCount = workspace.sessionColors.size,
        macroCount = preferences.extraKeyMacros.size,
        shortcutCount = preferences.keyBindings.size,
        hasCustomExtraKeys =
            preferences.extraKeys != null || preferences.extraKeyRows != DEFAULT_EXTRA_KEY_ROWS,
        passwordHostCount = hosts.hosts.count { it.authFlavor == AuthFlavor.PASSWORD },
        sshKeyHostCount = hosts.hosts.count { it.authFlavor == AuthFlavor.SSH_KEY },
    )

/** Typed failure reasons for configuration backup encoding, decoding, and import planning. */
enum class ConfigBackupError {
    TOO_LARGE,
    INVALID_UTF8,
    MALFORMED_JSON,
    UNSUPPORTED_FORMAT,
    UNSUPPORTED_SCHEMA,
    INVALID_HOSTS,
    INVALID_WORKSPACE,
    INVALID_PREFERENCES,
}

/** Raised when a configuration backup fails validation, decoding, or size bounds. */
class ConfigBackupException(
    val reason: ConfigBackupError,
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)
