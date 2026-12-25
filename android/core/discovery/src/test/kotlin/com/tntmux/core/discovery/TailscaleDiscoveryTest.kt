package com.tntmux.core.discovery

import com.tntmux.core.model.SavedHost
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test

class TailscaleDiscoveryTest {
    private fun saved(
        id: String,
        name: String,
        address: String,
        favorite: Boolean = false,
    ): SavedHost =
        SavedHost(
            id = id,
            displayName = name,
            address = address,
            user = "tntmux",
            favorite = favorite,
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

    private suspend inline fun <reified T : Throwable> expectSuspendThrows(
        crossinline block: suspend () -> Unit,
    ): T =
        try {
            block()
            throw AssertionError("expected ${T::class.java.simpleName}")
        } catch (error: Throwable) {
            if (error is T) error else throw error
        }

    @Test
    fun deviceParsingAndMerge() {
        val fixture =
            requireNotNull(javaClass.getResource("/tailscale-devices.json")) {
                    "tailscale devices fixture missing"
                }
                .readText()
        val parsed = parseDeviceSuggestions(fixture.toByteArray())
        assertEquals(2, parsed.size, "device dedup/filter")
        assertEquals(
            DeviceSuggestion(
                "alpha.tail123.ts.net",
                "alpha",
                "alpha.tail123.ts.net",
                "linux",
                listOf("tag:server"),
            ),
            parsed.single { it.address == "alpha.tail123.ts.net" },
            "MagicDNS normalization, the canonical address as its id, and tag dedup",
        )

        val configured = listOf(saved("configured", "alpha", "alpha.tail123.ts.net"))
        val merged = mergeSuggestions(configured, parsed + parsed.last())
        assertEquals(listOf("100.64.0.2"), merged.map { it.address }, "configured/dedup merge")

        expectThrows<DiscoveryFailure.Malformed> { parseDeviceSuggestions("{broken".toByteArray()) }
        expectThrows<DiscoveryFailure.Malformed> {
            parseDeviceSuggestions("""{"wrong":[]}""".toByteArray())
        }
        expectThrows<DiscoveryFailure.Malformed> {
            parseDeviceSuggestions(byteArrayOf(0x7b, 0x22, 0xc3.toByte(), 0x22, 0x7d))
        }
        assertEquals(
            emptyList<DeviceSuggestion>(),
            parseDeviceSuggestions("""{"devices":[{"name":"bad host"}]}""".toByteArray()),
            "unusable devices",
        )
        assertEquals(
            "safe",
            parseDeviceSuggestions(
                    """{"devices":[{"id":"safe","name":"safe.tail.ts.net","hostname":"bad\nname"}]}"""
                        .toByteArray(),
                )
                .single()
                .displayName,
            "untrusted display name fallback",
        )

        val duplicateIds =
            parseDeviceSuggestions(
                """{"devices":[{"id":"same","name":"one.tail.ts.net"},{"id":"same","name":"two.tail.ts.net"}]}"""
                    .toByteArray(),
            )
        assertEquals(
            listOf(
                DeviceSuggestion("one.tail.ts.net", "one", "one.tail.ts.net", "", emptyList()),
                DeviceSuggestion("two.tail.ts.net", "two", "two.tail.ts.net", "", emptyList()),
            ),
            duplicateIds,
            "duplicate upstream ids must not drop distinct addresses, and each keeps its own id",
        )

        val unsafeMetadata =
            parseDeviceSuggestions(
                    """{"devices":[{"name":"safe.tail.ts.net","hostname":"safe\u202eevil","os":"linux\u2028spoof","tags":["tag:safe","tag:\u202eevil"]}]}"""
                        .toByteArray(),
                )
                .single()
        assertEquals(
            DeviceSuggestion(
                "safe.tail.ts.net",
                "safe",
                "safe.tail.ts.net",
                "",
                listOf("tag:safe"),
            ),
            unsafeMetadata,
            "bidi hostname must fall back, and a line-separator OS label and a bidi tag be removed",
        )
    }

    @Test
    fun httpFailures(): Unit = runBlocking {
        val token = "tskey-api-secret-value"
        var capturedAuthorization: String? = null
        val successTransport = HttpTransport { request ->
            capturedAuthorization = request.headers["Authorization"]
            HttpResponse(
                200,
                """{"devices":[{"id":"1","name":"one.tail.ts.net","hostname":"one"}]}"""
                    .toByteArray(),
            )
        }
        val discovered = TailscaleApiDiscovery(successTransport).discover(token)
        assertEquals(1, discovered.size, "HTTP success")
        assertEquals("Bearer $token", capturedAuthorization, "bearer header")

        for (status in listOf(401, 403)) {
            val error =
                expectSuspendThrows<DiscoveryFailure.Unauthorized> {
                    TailscaleApiDiscovery(HttpTransport { HttpResponse(status, ByteArray(0)) })
                        .discover(token)
                }
            assertFalse(error.message.orEmpty().contains(token), "auth error leaked token")
        }
        for (status in listOf(302, 429, 500)) {
            val error =
                expectSuspendThrows<DiscoveryFailure.Http> {
                    TailscaleApiDiscovery(
                            HttpTransport { HttpResponse(status, "echo $token".toByteArray()) },
                        )
                        .discover(token)
                }
            assertEquals(
                "Tailscale device discovery failed (HTTP $status)",
                error.message,
                "HTTP status",
            )
            assertFalse(error.message.orEmpty().contains(token), "HTTP error leaked token")
        }
        expectSuspendThrows<DiscoveryFailure.Network> {
            TailscaleApiDiscovery(HttpTransport { throw IOException("offline $token") })
                .discover(token)
        }
        expectSuspendThrows<DiscoveryFailure.Oversized> {
            TailscaleApiDiscovery(
                    HttpTransport { HttpResponse(200, ByteArray(2 * 1024 * 1024 + 1)) },
                )
                .discover(token)
        }
        expectSuspendThrows<DiscoveryFailure.Oversized> {
            TailscaleApiDiscovery(
                    HttpTransport { HttpResponse(500, ByteArray(2 * 1024 * 1024 + 1)) },
                )
                .discover(token)
        }
        expectSuspendThrows<DiscoveryFailure.MissingToken> {
            TailscaleApiDiscovery(successTransport).discover(" ")
        }
        expectSuspendThrows<DiscoveryFailure.InvalidToken> {
            TailscaleApiDiscovery(successTransport).discover("token\nheader")
        }
    }

    @Test
    fun largeResponsesLeaveTheCallerResponsive() = runBlocking {
        val uiDispatcher =
            Executors.newSingleThreadExecutor { Thread(it, "discovery-test-ui") }
                .asCoroutineDispatcher()
        val parseDispatcher =
            Executors.newSingleThreadExecutor { Thread(it, "discovery-test-json") }
                .asCoroutineDispatcher()
        try {
            val devices = buildString {
                append("{\"devices\":[")
                repeat(20_000) { index ->
                    if (index > 0) append(',')
                    append("{\"id\":\"")
                        .append(index)
                        .append("\",\"name\":\"host-")
                        .append(index)
                        .append(".tail.ts.net\",\"os\":\"linux\"}")
                }
                append("]}")
            }
                .toByteArray()
            val parseStarted = CountDownLatch(1)
            val releaseParse = CountDownLatch(1)
            val gatedParseDispatcher =
                object : kotlinx.coroutines.CoroutineDispatcher() {
                    override fun dispatch(
                        context: kotlin.coroutines.CoroutineContext,
                        block: Runnable,
                    ) {
                        parseDispatcher.dispatch(
                            context,
                            Runnable {
                                parseStarted.countDown()
                                check(releaseParse.await(2, TimeUnit.SECONDS)) {
                                    "parse test gate timed out"
                                }
                                block.run()
                            },
                        )
                    }
                }
            val discovery =
                TailscaleApiDiscovery(
                    transport = HttpTransport { HttpResponse(200, devices) },
                    parseDispatcher = gatedParseDispatcher,
                )
            val parse = CoroutineScope(uiDispatcher).async { discovery.discover("valid-token") }
            assertTrue(
                parseStarted.await(1, TimeUnit.SECONDS),
                "large JSON parse never left caller",
            )
            withTimeout(1_000) { withContext(uiDispatcher) { Unit } }
            releaseParse.countDown()
            assertEquals(20_000, parse.await().size, "large JSON parse result")
        } finally {
            uiDispatcher.close()
            parseDispatcher.close()
        }
    }
}
