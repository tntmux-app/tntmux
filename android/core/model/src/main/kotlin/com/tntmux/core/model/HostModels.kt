package com.tntmux.core.model

import java.security.MessageDigest
import java.util.Locale
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNames

const val HOST_CATALOG_SCHEMA = 1
const val MAX_HOSTS = 4096
const val MAX_HOST_CATALOG_BYTES = 1024 * 1024
/** Reserved by the key vault for this device's own SSH key; never a host's imported key id. */
const val RESERVED_DEVICE_KEY_ID = "device"

@OptIn(ExperimentalSerializationApi::class)
@Serializable
enum class AuthFlavor {
    TAILSCALE_SSH,
    PASSWORD,

    /**
     * A key imported into the app ([SavedHost.keyId]). A host an earlier build saved with an
     * identity file reads as one without a key, which asks for one; the file's path is ignored, as
     * any field this build doesn't have is.
     */
    @JsonNames("IDENTITY_FILE") SSH_KEY,
}

@Serializable
data class SavedHost(
    val id: String,
    val displayName: String,
    val address: String,
    val port: Int = 22,
    val user: String? = null,
    val authFlavor: AuthFlavor = AuthFlavor.TAILSCALE_SSH,
    val favorite: Boolean = false,
    val passwordSaved: Boolean = false,
    /** Its tiles' title bar color, "#RRGGBB" ([barHex]), or null for the theme's. */
    val barColor: String? = null,
    /** An [AuthFlavor.SSH_KEY] host's imported key; none until one is chosen. */
    val keyId: String? = null,
)

@Serializable
data class HostCatalog(
    val schema: Int = HOST_CATALOG_SCHEMA,
    val hosts: List<SavedHost> = emptyList(),
)

data class HostKey(
    private val address: String,
    private val port: Int,
    private val user: String?,
)

fun SavedHost.key(): HostKey = HostKey(address.lowercase(Locale.ROOT), port, user)

/** Field order is part of the stored connection fingerprint. */
private fun SavedHost.connectionFields(): List<String?> =
    listOf(id, address, port.toString(), user, authFlavor.name, keyId, passwordSaved.toString())

/** Presentation-only edits must not invalidate an established SSH binding. */
fun SavedHost.hasSameConnectionSettings(other: SavedHost): Boolean =
    this === other || connectionFields() == other.connectionFields()

/**
 * Identifies the connection a tile was bound to, including across a process restart. The stored
 * digest covers a UTF-8 JSON array in this fixed field order; JSON distinguishes an absent field
 * value from an empty string.
 */
fun SavedHost.connectionFingerprint(): String {
    return MessageDigest.getInstance("SHA-256")
        .digest(Json.encodeToString(connectionFields()).encodeToByteArray())
        .toHexString()
}

fun SavedTile.matchesHost(host: SavedHost): Boolean =
    hostId == host.id && hostFingerprint == host.connectionFingerprint()

/** Recovery buckets group connections across changes to presentation metadata. */
fun SavedHost.connectionOnly(): SavedHost =
    copy(displayName = "", favorite = false, barColor = null)

/**
 * [text] as a title bar color, "#RRGGBB" in capitals, or null when it isn't one: "5d86cf" and
 * "#5D86CF" both read.
 */
fun barHex(text: String?): String? {
    val digits = text?.trim()?.removePrefix("#") ?: return null
    if (digits.length != 6 || !digits.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' })
        return null
    return "#" + digits.uppercase()
}

/** Whether [color] is a color as saved: `#RRGGBB`, in capitals. */
fun validBarColor(color: String): Boolean = barHex(color) == color

/** Returns the normalized bar color, or null when the theme supplies the color. */
fun barColorChoice(color: String): String? =
    if (color.isBlank()) null else requireNotNull(barHex(color)) { BAR_COLOR_PROBLEM }
