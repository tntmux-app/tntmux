package com.tntmux.core.discovery

import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercise the real request/stream adapter; the network boundary is the stand-in. */
class TailscaleDiscoveryAdapterTest {
    @Test
    fun discoveryPreservesRequestAndResultAcrossInlineAndSuspendedTransportDelivery() = runTest {
        val body =
            """{"devices":[{"name":"node.tail.ts.net","hostname":"Node","os":"linux","tags":["tag:ssh"]}]}"""
                .toByteArray()
        for (suspended in listOf(false, true)) {
            val release = CompletableDeferred<Unit>()
            val requests = mutableListOf<HttpRequest>()
            val discovery =
                TailscaleApiDiscovery(
                    HttpTransport { request ->
                        requests += request
                        if (suspended) release.await()
                        HttpResponse(200, body)
                    },
                    parseDispatcher = Dispatchers.Unconfined,
                )
            val result =
                async(start = CoroutineStart.UNDISPATCHED) { discovery.discover(" token ") }
            assertEquals(
                listOf(
                    HttpRequest(
                        "https://api.tailscale.com/api/v2/tailnet/-/devices",
                        mapOf(
                            "Accept" to "application/json",
                            "Authorization" to "Bearer token",
                            "User-Agent" to "tntmux-android",
                        ),
                    ),
                ),
                requests,
            )
            if (suspended) {
                assertFalse("A blocked transport must not publish a result", result.isCompleted)
                release.complete(Unit)
            }
            assertEquals(
                listOf(
                    DeviceSuggestion(
                        "node.tail.ts.net",
                        "Node",
                        "node.tail.ts.net",
                        "linux",
                        listOf("tag:ssh"),
                    ),
                ),
                result.await(),
            )
            assertEquals(1, requests.size)
        }
    }

    @Test
    fun discoveryMapsSuspendedNetworkFailureAndPreservesCancellation() = runTest {
        for (failure in
            listOf(IOException("offline"), CancellationException("cancelled request"))) {
            val release = CompletableDeferred<Unit>()
            val discovery =
                TailscaleApiDiscovery(
                    HttpTransport {
                        release.await()
                        throw failure
                    },
                )
            // Capture the expected failure inside the child: an expected IO
            // failure must not cancel the enclosing test before the test inspects it.
            val result =
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { discovery.discover("token") }
                }
            assertFalse(result.isCompleted)
            release.complete(Unit)
            val actual = result.await().exceptionOrNull()
            if (failure is CancellationException) assertSame(failure, actual)
            else assertTrue(actual is DiscoveryFailure.Network)
        }
    }

    @Test
    fun successConfiguresTheExactRequestAndClosesItsStreamAndConnection() = runTest {
        val stream = ObservedStream("response".toByteArray())
        val connection = DiscoveryConnection(200, input = stream)
        val opened = mutableListOf<URL>()
        val transport = HttpsUrlConnectionTransport { url ->
            opened += url
            connection
        }
        val request =
            HttpRequest(
                "https://example.test/devices",
                mapOf("Authorization" to "Bearer token", "Accept" to "application/json"),
            )
        val result = transport.get(request)
        assertEquals(listOf(URL(request.url)), opened)
        assertEquals(200, result.status)
        assertArrayEquals("response".toByteArray(), result.body)
        assertEquals("GET", connection.requestMethod)
        assertEquals(request.headers, connection.requestProperties.mapValues { it.value.single() })
        assertEquals(10_000, connection.connectTimeout)
        assertEquals(10_000, connection.readTimeout)
        assertFalse(connection.instanceFollowRedirects)
        assertFalse(connection.useCaches)
        assertTrue(stream.closed)
        assertTrue(connection.disconnected)
        assertEquals(1, connection.inputReads)
        assertEquals(0, connection.errorReads)
    }

    @Test
    fun successfulStatusesUseInputAndFailuresUseErrorBodiesIncludingNoBody() = runTest {
        for (status in listOf(200, 299, 300, 401, 503)) {
            for (hasBody in listOf(false, true)) {
                val stream = if (hasBody) ObservedStream(byteArrayOf(4, 9)) else null
                val success = status in 200..299
                val connection =
                    DiscoveryConnection(
                        status,
                        input = if (success) stream else null,
                        error = if (success) null else stream,
                    )
                val result = HttpsUrlConnectionTransport {
                    connection
                }
                    .get(HttpRequest("https://example.test/", emptyMap()))
                assertEquals(status, result.status)
                assertArrayEquals(if (hasBody) byteArrayOf(4, 9) else byteArrayOf(), result.body)
                assertEquals(if (success) 1 else 0, connection.inputReads)
                assertEquals(if (success) 0 else 1, connection.errorReads)
                assertTrue(connection.disconnected)
                if (stream != null) assertTrue(stream.closed)
            }
        }
    }

    @Test
    fun declaredOversizeFailsBeforeOpeningStreamAndAlwaysDisconnects() = runTest {
        val connection = DiscoveryConnection(200, length = LIMIT + 1L)
        val failure =
            discoveryExpect<IOException> {
                HttpsUrlConnectionTransport { connection }
                    .get(HttpRequest("https://example.test/", emptyMap()))
            }
        assertEquals("response too large", failure.message)
        assertEquals(0, connection.inputReads)
        assertEquals(0, connection.errorReads)
        assertTrue(connection.disconnected)
    }

    @Test
    fun unknownLengthReadsAreBoundedWithoutTruncatingAnExactLimitResponse() = runTest {
        val bytes = ByteArray(LIMIT) { (it % 251).toByte() }
        for (declared in listOf(-1L, LIMIT.toLong())) {
            val exact = ObservedStream(bytes)
            val connection = DiscoveryConnection(200, input = exact, length = declared)
            val result = HttpsUrlConnectionTransport {
                connection
            }
                .get(HttpRequest("https://example.test/", emptyMap()))
            assertArrayEquals(bytes, result.body)
            assertTrue(exact.closed)
            assertTrue(connection.disconnected)
        }
        val tooMuch = ObservedStream(bytes + byteArrayOf(1))
        val oversized = DiscoveryConnection(200, input = tooMuch, length = -1)
        discoveryExpect<IOException> {
            HttpsUrlConnectionTransport { oversized }
                .get(HttpRequest("https://example.test/", emptyMap()))
        }
        assertTrue(tooMuch.closed)
        assertTrue(oversized.disconnected)
    }

    @Test
    fun ioFailureClosesTheReadStreamAndDisconnectsWithoutInventingAResponse() = runTest {
        val expected = IOException("read failed")
        val stream = ObservedStream(byteArrayOf(1), failure = expected)
        val connection = DiscoveryConnection(200, input = stream)
        val failure =
            discoveryExpect<IOException> {
                HttpsUrlConnectionTransport { connection }
                    .get(HttpRequest("https://example.test/", emptyMap()))
            }
        // Coroutine stack-trace recovery may copy exceptions across dispatchers.
        assertEquals(expected.javaClass, failure.javaClass)
        assertEquals(expected.message, failure.message)
        assertTrue(stream.closed)
        assertTrue(connection.disconnected)
    }

    @Test
    fun responseStatusFailureStillDisconnectsAndCancellationPropagates() = runTest {
        for (expected in
            listOf(IOException("status unavailable"), CancellationException("cancelled request"))) {
            val connection = DiscoveryConnection(200, statusFailure = expected)
            val failure =
                discoveryExpect<Exception> {
                    HttpsUrlConnectionTransport { connection }
                        .get(HttpRequest("https://example.test/", emptyMap()))
                }
            assertEquals(expected.javaClass, failure.javaClass)
            assertEquals(expected.message, failure.message)
            assertTrue(connection.disconnected)
            assertEquals(0, connection.inputReads)
            assertEquals(0, connection.errorReads)
        }
    }

    @Test
    fun nonHttpsRequestNeverOpensAConnection() = runTest {
        discoveryExpect<IllegalArgumentException> {
            HttpsUrlConnectionTransport { error("must not open HTTP") }
                .get(HttpRequest("http://example.test/", emptyMap()))
        }
    }

    @Test
    fun realAdapterOversizeAndIoFailuresMapToTypedDiscoveryFailures() = runTest {
        val tooLarge = DiscoveryConnection(200, length = LIMIT + 1L)
        discoveryExpect<DiscoveryFailure.Oversized> {
            TailscaleApiDiscovery(HttpsUrlConnectionTransport { tooLarge }).discover("token")
        }
        assertTrue(tooLarge.disconnected)
        val failed = DiscoveryConnection(200, statusFailure = IOException("network unavailable"))
        discoveryExpect<DiscoveryFailure.Network> {
            TailscaleApiDiscovery(HttpsUrlConnectionTransport { failed }).discover("token")
        }
        assertTrue(failed.disconnected)
    }

    @Test
    fun absentOptionalDeviceFieldsUseSafeDefaultsAndInvalidDisplayNamesFallBack() {
        val result =
            parseDeviceSuggestions(
                """{"devices":[{"name":"alpha.tail"},{"name":"beta.tail","hostname":"bad\nname","tags":[" ","z","z","a"],"os":" linux "}]}"""
                    .toByteArray(),
            )
        assertEquals(
            listOf(
                DeviceSuggestion("alpha.tail", "alpha", "alpha.tail", "", emptyList()),
                DeviceSuggestion("beta.tail", "beta", "beta.tail", "linux", listOf("a", "z")),
            ),
            result,
        )
    }

    private companion object {
        const val LIMIT = 2 * 1024 * 1024
    }
}

private class ObservedStream(bytes: ByteArray, private val failure: Exception? = null) :
    ByteArrayInputStream(bytes) {
    var closed = false

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        failure?.let { throw it }
        // Deliberately short valid reads verify accumulation, not a single read.
        return super.read(buffer, offset, minOf(length, 997))
    }

    override fun close() {
        closed = true
        super.close()
    }
}

private class DiscoveryConnection(
    private val status: Int,
    private val input: ObservedStream? = null,
    private val error: ObservedStream? = null,
    private val length: Long = -1,
    private val statusFailure: Exception? = null,
) : HttpsURLConnection(URL("https://example.test/")) {
    var disconnected = false
    var inputReads = 0
    var errorReads = 0

    override fun getResponseCode(): Int {
        statusFailure?.let { throw it }
        return status
    }

    override fun getContentLengthLong() = length

    override fun getInputStream(): ObservedStream? {
        inputReads++
        return input
    }

    override fun getErrorStream(): ObservedStream? {
        errorReads++
        return error
    }

    override fun disconnect() {
        disconnected = true
    }

    override fun usingProxy() = false

    override fun connect() = error("unexpected explicit connect")

    override fun getCipherSuite() = "unused-test-cipher"

    override fun getLocalCertificates(): Array<Certificate>? = null

    override fun getServerCertificates(): Array<Certificate> = emptyArray()
}

private suspend inline fun <reified T : Throwable> discoveryExpect(action: suspend () -> Unit): T {
    try {
        action()
    } catch (error: Throwable) {
        if (error is T) return error
        throw error
    }
    throw AssertionError("Expected ${T::class.java.name}")
}
