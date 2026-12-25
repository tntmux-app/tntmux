package com.tntmux.core.model

private const val MAX_PASSWORD_CHARS = 1024

object PasswordPolicy {
    fun normalize(password: String): String {
        val normalized = password
        require(normalized.isNotEmpty()) { "SSH password is required" }
        require(normalized.length <= MAX_PASSWORD_CHARS) { "SSH password is too long" }
        require(normalized.none(Char::isISOControl)) { "SSH password contains invalid characters" }
        return normalized
    }
}
