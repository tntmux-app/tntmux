package com.tntmux.core.discovery

import com.tntmux.core.model.HostValidator
import com.tntmux.core.model.SavedHost
import com.tntmux.core.model.TokenPolicy
import com.tntmux.core.model.key
import com.tntmux.core.model.text.isDisplaySafe
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private const val DEVICES_URL = "https://api.tailscale.com/api/v2/tailnet/-/devices"
private const val CONNECT_TIMEOUT_MILLIS = 10_000
private const val READ_TIMEOUT_MILLIS = 10_000
private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024

data class DeviceSuggestion(
    private val id: String,
    val displayName: String,
    val address: String,
    val os: String,
    private val tags: List<String>,
)

data class HttpRequest(
    val url: String,
    val headers: Map<String, String>,
)

data class HttpResponse(
    val status: Int,
    val body: ByteArray,
)

fun interface HttpTransport {
    suspend fun get(request: HttpRequest): HttpResponse
}

class HttpsUrlConnectionTransport(
    private val openConnection: (URL) -> HttpsURLConnection = {
        it.openConnection() as HttpsURLConnection
    },
) : HttpTransport {
    override suspend fun get(request: HttpRequest): HttpResponse =
        withContext(Dispatchers.IO) {
            val url = URL(request.url)
            require(url.protocol == "https") { "Discovery requires HTTPS" }
            val connection = openConnection(url)
            try {
                connection.requestMethod = "GET"
                connection.instanceFollowRedirects = false
                connection.connectTimeout = CONNECT_TIMEOUT_MILLIS
                connection.readTimeout = READ_TIMEOUT_MILLIS
                connection.useCaches = false
                request.headers.forEach(connection::setRequestProperty)

                val status = connection.responseCode
                val declaredLength = connection.contentLengthLong
                if (declaredLength > MAX_RESPONSE_BYTES) {
                    throw ResponseTooLargeException()
                }
                val stream =
                    if (status in 200..299) {
                        connection.inputStream
                    } else {
                        connection.errorStream
                    }
                val body = stream?.use { it.readBounded(MAX_RESPONSE_BYTES) } ?: ByteArray(0)
                HttpResponse(status, body)
            } finally {
                connection.disconnect()
            }
        }
}

sealed class DiscoveryFailure(override val message: String) : Exception(message) {
    class MissingToken : DiscoveryFailure("Configure a Tailscale API token to discover devices")

    class Unauthorized :
        DiscoveryFailure(
            "Tailscale rejected the API token. It may have expired or lack device access.",
        )

    class InvalidToken : DiscoveryFailure("The stored Tailscale API token is invalid; replace it")

    class Http(status: Int) : DiscoveryFailure("Tailscale device discovery failed (HTTP $status)")

    class Network : DiscoveryFailure("Tailscale device discovery could not reach the network")

    class Malformed : DiscoveryFailure("Tailscale returned malformed device data")

    class Oversized : DiscoveryFailure("Tailscale returned an unexpectedly large response")
}

interface DiscoveryService {
    suspend fun discover(token: String): List<DeviceSuggestion>
}

class TailscaleApiDiscovery(
    private val transport: HttpTransport = HttpsUrlConnectionTransport(),
    private val parseDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : DiscoveryService {
    override suspend fun discover(token: String): List<DeviceSuggestion> {
        if (token.isBlank()) throw DiscoveryFailure.MissingToken()
        val normalizedToken =
            try {
                TokenPolicy.normalize(token)
            } catch (error: IllegalArgumentException) {
                throw DiscoveryFailure.InvalidToken()
            }
        val response =
            try {
                transport.get(
                    HttpRequest(
                        url = DEVICES_URL,
                        headers =
                            mapOf(
                                "Accept" to "application/json",
                                "Authorization" to "Bearer $normalizedToken",
                                "User-Agent" to "tntmux-android",
                            ),
                    ),
                )
            } catch (error: ResponseTooLargeException) {
                throw DiscoveryFailure.Oversized()
            } catch (error: IOException) {
                throw DiscoveryFailure.Network()
            }

        if (response.body.size > MAX_RESPONSE_BYTES) throw DiscoveryFailure.Oversized()
        when (response.status) {
            200 -> Unit
            401,
            403 -> throw DiscoveryFailure.Unauthorized()
            else -> throw DiscoveryFailure.Http(response.status)
        }
        return withContext(parseDispatcher) { parseDeviceSuggestions(response.body) }
    }
}

@Serializable
private data class DevicesEnvelope(
    val devices: List<ApiDevice>,
)

@Serializable
private data class ApiDevice(
    val name: String = "",
    val hostname: String = "",
    val addresses: List<String> = emptyList(),
    val os: String = "",
    val tags: List<String> = emptyList(),
)

private val deviceJson = Json { ignoreUnknownKeys = true }

fun parseDeviceSuggestions(body: ByteArray): List<DeviceSuggestion> {
    if (body.size > MAX_RESPONSE_BYTES) throw DiscoveryFailure.Oversized()
    val text =
        try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(body))
                .toString()
        } catch (error: Exception) {
            throw DiscoveryFailure.Malformed()
        }

    val envelope =
        try {
            deviceJson.decodeFromString<DevicesEnvelope>(text)
        } catch (error: SerializationException) {
            throw DiscoveryFailure.Malformed()
        }

    val seen = mutableSetOf<String>()
    return envelope.devices
        .mapNotNull { device ->
            val address =
                sequenceOf(device.name, device.hostname)
                    .plus(device.addresses.asSequence())
                    .mapNotNull { candidate ->
                        runCatching { HostValidator.normalizeAddress(candidate) }.getOrNull()
                    }
                    .firstOrNull() ?: return@mapNotNull null
            val key = address.lowercase(Locale.ROOT)
            if (!seen.add(key)) return@mapNotNull null
            DeviceSuggestion(
                // The upstream id is untrusted and is not needed by the app.
                // The normalized address is already deduplicated, so it is a
                // stable, unique, and safe local id.
                id = key,
                displayName = suggestionDisplayName(device.hostname, address),
                address = address,
                os = device.os.sanitized(80),
                tags =
                    device.tags
                        .mapNotNull { it.sanitized(128).ifBlank { null } }
                        .distinct()
                        .sorted()
                        .take(100),
            )
        }
        .sortedWith(
            compareBy<DeviceSuggestion, String>(String.CASE_INSENSITIVE_ORDER) { it.displayName }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.address },
        )
}

fun mergeSuggestions(
    configured: Iterable<SavedHost>,
    discovered: Iterable<DeviceSuggestion>,
): List<DeviceSuggestion> {
    val configuredAddresses = configured.map { it.address.lowercase(Locale.ROOT) }.toSet()
    val seen = mutableSetOf<String>()
    return discovered
        .filter { suggestion ->
            val key = suggestion.address.lowercase(Locale.ROOT)
            key !in configuredAddresses && seen.add(key)
        }
        .sortedWith(
            compareBy<DeviceSuggestion, String>(String.CASE_INSENSITIVE_ORDER) { it.displayName }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.address },
        )
}

private fun suggestionDisplayName(
    hostname: String,
    address: String,
): String {
    val fallback = address.substringBefore('.')
    val candidate = hostname.trim().removeSuffix(".")
    if (candidate.isBlank()) return fallback
    return runCatching { HostValidator.normalizeDisplayName(candidate) }.getOrDefault(fallback)
}

private fun String.sanitized(maxLength: Int): String {
    val value = trim()
    return if (value.length <= maxLength && value.isDisplaySafe()) value else ""
}

private class ResponseTooLargeException : IOException("response too large")

private fun java.io.InputStream.readBounded(limit: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var total = 0
    while (true) {
        val read = read(buffer)
        if (read < 0) break
        total += read
        if (total > limit) throw ResponseTooLargeException()
        output.write(buffer, 0, read)
    }
    return output.toByteArray()
}
