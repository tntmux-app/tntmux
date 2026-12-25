package com.tntmux.core.model

private const val MAX_TOKEN_CHARS = 4096

/** Normalizes a Tailscale API token and rejects values unsafe for a request header. */
object TokenPolicy {
    fun normalize(token: String): String {
        val normalized = token.trim()
        require(normalized.isNotEmpty()) { "API token is required" }
        require(normalized.length <= MAX_TOKEN_CHARS) { "API token is too long" }
        require(normalized.none(Char::isISOControl)) { "API token contains invalid characters" }
        return normalized
    }
}
