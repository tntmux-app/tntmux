package com.tntmux.diagnostics

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SentryCrashReporterTest {
    private val sampleDsn =
        parseSentryDsn("https://0123456789abcdef@o12345.ingest.de.sentry.io/67890")!!

    @Test
    fun parsesValidHttpsSentryDsnsAndRejectsInvalidOrUnsafeInputs() {
        assertEquals(
            "https://o12345.ingest.de.sentry.io/api/67890/envelope/",
            sampleDsn.envelopeUrl,
        )
        assertEquals(
            "Sentry sentry_version=7, sentry_client=tntmux-android/1.0, sentry_key=0123456789abcdef",
            sampleDsn.authHeader,
        )
        assertEquals(
            "https://0123456789abcdef@o12345.ingest.de.sentry.io/67890",
            sampleDsn.dsnString,
        )

        val prefixed =
            parseSentryDsn("https://abc123:ignored@sentry.example.org:8443/sub/path/42")!!
        assertEquals(
            "https://sentry.example.org:8443/sub/path/api/42/envelope/",
            prefixed.envelopeUrl,
        )
        assertEquals(
            "Sentry sentry_version=7, sentry_client=tntmux-android/1.0, sentry_key=abc123",
            prefixed.authHeader,
        )
        assertEquals("https://abc123@sentry.example.org:8443/sub/path/42", prefixed.dsnString)

        for (bad in
            listOf(
                "",
                "   ",
                "http://abc123@sentry.example.org/42",
                "https://sentry.example.org/42",
                "https://:secret@sentry.example.org/42",
                "https://bad_key@sentry.example.org/42",
                "https://\u00e9@sentry.example.org/42",
                "https://abc123@/42",
                "https://abc123@sentry.example.org/",
                "https://abc123@sentry.example.org/notanumber",
                "https://abc123@sentry.example.org/\u0661\u0662",
                "https://abc123@sentry.example.org/./42",
                "https://abc123@sentry.example.org/../42",
                "https://abc123@sentry.example.org/%2e%2e/42",
                "https://abc123@sentry.example.org:0/42",
                "https://abc123@sentry.example.org:70000/42",
                "https://abc123@sentry.example.org/42?foo=bar",
                "https://abc123@sentry.example.org/42#frag",
                "not a uri at all",
            )) {
            assertNull("Expected rejection for: $bad", parseSentryDsn(bad))
        }
    }

    @Test
    fun buildsStructuredJvmNativeAndAnrEnvelopesWithoutPii() {
        val env =
            DiagnosticEnvironment(
                versionName = "0.2.0",
                versionCode = 1430L,
                androidRelease = "16",
                sdkInt = 36,
                deviceModel = "Google Pixel",
                supportedAbis = listOf("arm64-v8a"),
                refreshRateHz = 120,
                platformState = null,
                tileCount = 3,
                workspacePhase = "active",
            )

        // JVM crash with chained cause, frames, and breadcrumbs.
        val dir = Files.createTempDirectory("sentry-jvm-test").toFile()
        try {
            val store = CrashStore(dir, clock = { 1_700_000_000_000L })
            val root = IllegalArgumentException("tskey-secret-value")
            val top =
                IllegalStateException("render exploded", root).apply {
                    stackTrace =
                        arrayOf(
                            StackTraceElement(
                                "com.tntmux.feature.desktop.DesktopView",
                                "draw",
                                "DesktopView.kt",
                                88,
                            ),
                            StackTraceElement("android.view.View", "draw", "View.java", -2),
                        )
                }
            val jvmId =
                store.recordJvmCrash(
                    threadName = "main",
                    throwable = top,
                    versionName = "0.2.0",
                    versionCode = 1430L,
                    sdkInt = 36,
                    abis = listOf("arm64-v8a"),
                    breadcrumbs = BreadcrumbSnapshot(listOf("+1.200s activity.start"), 0L),
                    pid = 1001,
                )!!
            val jvmReport = store.readReport(jvmId)!!
            val jvmEnv =
                buildSentryEnvelope(
                    dsn = sampleDsn,
                    crashId = jvmId,
                    crashReportText = jvmReport,
                    environment = env,
                    automatic = false,
                    sentAtMs = 1_700_000_005_000L,
                )
            val expectedEventId = sentryEventIdForCrash(jvmId)
            assertEquals(32, expectedEventId.length)
            assertNotEquals(expectedEventId, sentryEventIdForCrash("1700000000001-jvm-1002.txt"))

            val lines = jvmEnv.decodeToString().trimEnd().lines()
            assertEquals(3, lines.size)
            val header = Json.parseToJsonElement(lines[0]).jsonObject
            assertEquals(expectedEventId, header["event_id"]!!.jsonPrimitive.content)
            assertEquals(sampleDsn.dsnString, header["dsn"]!!.jsonPrimitive.content)
            val itemHeader = Json.parseToJsonElement(lines[1]).jsonObject
            assertEquals(
                lines[2].toByteArray(Charsets.UTF_8).size,
                itemHeader["length"]!!.jsonPrimitive.int,
            )
            val event = Json.parseToJsonElement(lines[2]).jsonObject
            assertEquals("java", event["platform"]!!.jsonPrimitive.content)
            assertEquals("fatal", event["level"]!!.jsonPrimitive.content)
            assertEquals("com.tntmux@0.2.0+1430", event["release"]!!.jsonPrimitive.content)
            assertEquals(
                "manual",
                event["tags"]!!.jsonObject["report_source"]!!.jsonPrimitive.content,
            )
            assertNull("Must never include user/PII block", event["user"])
            assertFalse(lines[2].contains("tskey-secret-value"))

            val exceptions = event["exception"]!!.jsonObject["values"]!!.jsonArray
            assertEquals(2, exceptions.size)
            // Root cause first, outermost crash last.
            assertEquals(
                "java.lang.IllegalArgumentException",
                exceptions[0].jsonObject["type"]!!.jsonPrimitive.content,
            )
            assertEquals(
                "java.lang.IllegalStateException",
                exceptions[1].jsonObject["type"]!!.jsonPrimitive.content,
            )
            val frames = exceptions[1].jsonObject["stacktrace"]!!.jsonObject["frames"]!!.jsonArray
            assertEquals(2, frames.size)
            // Oldest frame first, crashing frame last; Native Method omits lineno.
            assertEquals(
                "android.view.View",
                frames[0].jsonObject["module"]!!.jsonPrimitive.content,
            )
            assertEquals("false", frames[0].jsonObject["in_app"]!!.jsonPrimitive.content)
            assertNull(frames[0].jsonObject["lineno"])
            assertEquals(
                "com.tntmux.feature.desktop.DesktopView",
                frames[1].jsonObject["module"]!!.jsonPrimitive.content,
            )
            assertEquals("true", frames[1].jsonObject["in_app"]!!.jsonPrimitive.content)
            assertEquals("88", frames[1].jsonObject["lineno"]!!.jsonPrimitive.content)
            assertEquals(
                "+1.200s activity.start",
                event["breadcrumbs"]!!
                    .jsonObject["values"]!!
                    .jsonArray[0]
                    .jsonObject["message"]!!
                    .jsonPrimitive
                    .content,
            )

            // Native tombstone crash handles stripped release frames (BuildId without function),
            // demangled C++/Rust signatures with parens, duplicate libraries, libjni_cb_term.so
            // in-app detection, and short/invalid BuildIds.
            val buildId = "0102030405060708090a0b0c0d0e0f1011121314"
            assertEquals("04030201-0605-0807-090a-0b0c0d0e0f10-0", elfDebugId(buildId))
            assertNull(elfDebugId("short"))
            assertNull(elfDebugId("z".repeat(40)))
            val nativeRecord =
                CrashExitRecord(
                    timestampMs = 1_700_000_010_000L,
                    pid = 2002,
                    kind = "native",
                    status = 11,
                    importance = 100,
                    description = "native segfault",
                    processStateSummary = "v=1430 fg=1 p=active t=2 b=4",
                    trace =
                        "ABI: arm64\n" +
                            "Signal: SIGSEGV (11) SEGV_MAPERR (1)\n" +
                            "Cause: null pointer dereference\n" +
                            "Thread: tokio-runtime\n" +
                            "Backtrace:\n" +
                            "  ${'#'}00 pc 0000000000043f10 lib/arm64/libtntmux_ffi.so (BuildId: $buildId)\n" +
                            "  ${'#'}01 pc 0000000000043f90 lib/arm64/libtntmux_ffi.so (tntmux_drive+16) (BuildId: $buildId)\n" +
                            "  ${'#'}02 pc 0000000000021000 lib/arm64/libjni_cb_term.so (vterm_push(void*)+32) (BuildId: abcd)\n" +
                            "  ${'#'}03 pc 0000000000010000 /system/lib64/libutils.so (android::Looper::pollInner(int)+128)\n" +
                            "  ${'#'}04 pc 0000000000000100\n" +
                            "  ${'#'}unparseable line\n",
                )
            assertTrue(store.recordExitCrash(nativeRecord, "0.2.0", 1430L, 36, listOf("arm64-v8a")))
            val nativeId = store.listSummaries().first { it.kind == "native" }.id
            val nativeEnv =
                buildSentryEnvelope(
                    dsn = sampleDsn,
                    crashId = nativeId,
                    crashReportText = store.readReport(nativeId)!!,
                    environment = env,
                    automatic = true,
                    sentAtMs = 1_700_000_015_000L,
                )
            val nativeEvent =
                Json.parseToJsonElement(nativeEnv.decodeToString().lines()[2]).jsonObject
            assertEquals("native", nativeEvent["platform"]!!.jsonPrimitive.content)
            assertEquals(
                "auto",
                nativeEvent["tags"]!!.jsonObject["report_source"]!!.jsonPrimitive.content,
            )
            val nativeEx = nativeEvent["exception"]!!.jsonObject["values"]!!.jsonArray[0].jsonObject
            assertEquals("SIGSEGV", nativeEx["type"]!!.jsonPrimitive.content)
            assertEquals("null pointer dereference", nativeEx["value"]!!.jsonPrimitive.content)
            val nativeFrames = nativeEx["stacktrace"]!!.jsonObject["frames"]!!.jsonArray
            assertEquals(5, nativeFrames.size)
            // Oldest first: frames 4 down to 0.
            assertNull(nativeFrames[0].jsonObject["package"])
            assertEquals("false", nativeFrames[0].jsonObject["in_app"]!!.jsonPrimitive.content)
            assertEquals(
                "android::Looper::pollInner(int)",
                nativeFrames[1].jsonObject["function"]!!.jsonPrimitive.content,
            )
            assertEquals("false", nativeFrames[1].jsonObject["in_app"]!!.jsonPrimitive.content)
            assertEquals(
                "vterm_push(void*)",
                nativeFrames[2].jsonObject["function"]!!.jsonPrimitive.content,
            )
            assertEquals("true", nativeFrames[2].jsonObject["in_app"]!!.jsonPrimitive.content)
            assertNull("Short BuildId must not emit rel:N", nativeFrames[2].jsonObject["addr_mode"])
            assertEquals(
                "tntmux_drive",
                nativeFrames[3].jsonObject["function"]!!.jsonPrimitive.content,
            )
            assertEquals("rel:0", nativeFrames[3].jsonObject["addr_mode"]!!.jsonPrimitive.content)
            // Frame 0 stripped release frame has BuildId without function name and reuses rel:0.
            assertEquals(
                "0x0000000000043f10",
                nativeFrames[4].jsonObject["instruction_addr"]!!.jsonPrimitive.content,
            )
            assertEquals("rel:0", nativeFrames[4].jsonObject["addr_mode"]!!.jsonPrimitive.content)
            assertNull(nativeFrames[4].jsonObject["function"])
            assertEquals("true", nativeFrames[4].jsonObject["in_app"]!!.jsonPrimitive.content)
            val images = nativeEvent["debug_meta"]!!.jsonObject["images"]!!.jsonArray
            assertEquals(1, images.size)
            assertEquals("elf", images[0].jsonObject["type"]!!.jsonPrimitive.content)
            assertEquals(buildId, images[0].jsonObject["code_id"]!!.jsonPrimitive.content)
            assertEquals(
                "04030201-0605-0807-090a-0b0c0d0e0f10-0",
                images[0].jsonObject["debug_id"]!!.jsonPrimitive.content,
            )

            // ANR isolates only the "main" thread stacktrace instead of flattening all threads,
            // and bounds oversized traces cleanly.
            val anrRecord =
                CrashExitRecord(
                    timestampMs = 1_700_000_020_000L,
                    pid = 3003,
                    kind = "anr",
                    status = 0,
                    importance = 100,
                    description = "Input dispatching timed out",
                    processStateSummary = "v=1430 fg=1 p=active t=1 b=0",
                    trace =
                        "\"Signal Catcher\" tid=5 Runnable\n" +
                            "  at android.os.Binder.signal(Binder.java:10)\n\n" +
                            "\"main\" tid=1 Blocked\n\n" +
                            "  at com.tntmux.Main.wait(Main.kt:12)\n" +
                            "  at android.os.Looper.loop(Looper.java:99)\n" +
                            "\"Binder:1\" tid=9 Waiting\n" +
                            "  at android.os.Binder.wait(Binder.java:42)\n" +
                            "Kind: spoof-must-stay-in-trace\n" +
                            "x".repeat(26 * 1024),
                )
            assertTrue(store.recordExitCrash(anrRecord, "0.2.0", 1430L, 36, listOf("arm64-v8a")))
            val anrId = store.listSummaries().first { it.kind == "anr" }.id
            val anrEnv =
                buildSentryEnvelope(
                    dsn = sampleDsn,
                    crashId = anrId,
                    crashReportText = store.readReport(anrId)!!,
                    environment = null,
                    automatic = false,
                    sentAtMs = 1_700_000_025_000L,
                )
            val anrEvent = Json.parseToJsonElement(anrEnv.decodeToString().lines()[2]).jsonObject
            assertEquals("error", anrEvent["level"]!!.jsonPrimitive.content)
            val anrEx = anrEvent["exception"]!!.jsonObject["values"]!!.jsonArray[0].jsonObject
            assertEquals("ANR", anrEx["type"]!!.jsonPrimitive.content)
            val anrFrames = anrEx["stacktrace"]!!.jsonObject["frames"]!!.jsonArray
            assertEquals(2, anrFrames.size)
            assertEquals(
                "android.os.Looper",
                anrFrames[0].jsonObject["module"]!!.jsonPrimitive.content,
            )
            assertEquals(
                "com.tntmux.Main",
                anrFrames[1].jsonObject["module"]!!.jsonPrimitive.content,
            )
            val anrExtraTrace = anrEvent["extra"]!!.jsonObject["trace"]!!.jsonPrimitive.content
            assertTrue(anrExtraTrace.contains("Main.wait"))
            assertTrue(anrExtraTrace.endsWith("\n[truncated]"))

            // Edge cases: JVM truncation markers / causes without messages / negative line numbers,
            // ANR without a "main" thread header, bare native/exit crashes, and fallback
            // timestamps.
            val edgeJvmEnv =
                buildSentryEnvelope(
                    dsn = sampleDsn,
                    crashId = "non-standard-id",
                    crashReportText =
                        "TNTmux crash report\n" +
                            "Kind: jvm\n" +
                            "Timestamp: not-a-timestamp\n" +
                            "Version: 0.2.0\n" +
                            "Exception:\n" +
                            "java.lang.RuntimeException\n" +
                            "  at com.tntmux.App.run(App.kt:-1)\n" +
                            "  at malformed frame\n" +
                            "  ... 6 more\n" +
                            "Caused by: java.io.EOFException\n" +
                            "[truncated]\n",
                    environment =
                        DiagnosticEnvironment(
                            versionName = "0.2.0",
                            versionCode = 0L,
                            androidRelease = "",
                            sdkInt = 36,
                            deviceModel = "",
                            supportedAbis = emptyList(),
                            refreshRateHz = 60,
                            platformState = null,
                            tileCount = 0,
                            workspacePhase = "idle",
                        ),
                    automatic = false,
                    sentAtMs = 1_700_000_035_000L,
                )
            val edgeJvmEvent =
                Json.parseToJsonElement(edgeJvmEnv.decodeToString().lines()[2]).jsonObject
            assertEquals("com.tntmux@0.2.0", edgeJvmEvent["release"]!!.jsonPrimitive.content)
            assertNull(edgeJvmEvent["dist"])
            assertEquals(
                "2023-11-14T22:13:55Z",
                edgeJvmEvent["timestamp"]!!.jsonPrimitive.content,
            )
            val edgeExceptions = edgeJvmEvent["exception"]!!.jsonObject["values"]!!.jsonArray
            assertEquals(2, edgeExceptions.size)
            assertEquals(
                "java.io.EOFException",
                edgeExceptions[0].jsonObject["type"]!!.jsonPrimitive.content,
            )
            assertNull(edgeExceptions[0].jsonObject["value"])
            assertNull(edgeExceptions[0].jsonObject["stacktrace"])

            val minimalJvmEnv =
                buildSentryEnvelope(
                    dsn = sampleDsn,
                    crashId = "1700000030000-jvm-4004.txt",
                    crashReportText = "TNTmux crash report\nKind: jvm\n",
                    environment = null,
                    automatic = false,
                    sentAtMs = 1_700_000_035_000L,
                )
            val minimalJvmEvent =
                Json.parseToJsonElement(minimalJvmEnv.decodeToString().lines()[2]).jsonObject
            assertNull(minimalJvmEvent["release"])
            assertEquals(
                "2023-11-14T22:13:50Z",
                minimalJvmEvent["timestamp"]!!.jsonPrimitive.content,
            )
            assertEquals(
                "UnexpectedCrash",
                minimalJvmEvent["exception"]!!
                    .jsonObject["values"]!!
                    .jsonArray[0]
                    .jsonObject["type"]!!
                    .jsonPrimitive
                    .content,
            )

            // Generic exit crash (non-ANR) and ANR without "main" + bare native without frames.
            val exitCrashEnv =
                buildSentryEnvelope(
                    dsn = sampleDsn,
                    crashId = "1700000031000-crash-4005.txt",
                    crashReportText =
                        "TNTmux crash report\nTrace:\n  at com.tntmux.Crash.go(Crash.kt:7)\n",
                    environment = null,
                    automatic = false,
                    sentAtMs = 1_700_000_035_000L,
                )
            val exitCrashEx =
                Json.parseToJsonElement(exitCrashEnv.decodeToString().lines()[2])
                    .jsonObject["exception"]!!
                    .jsonObject["values"]!!
                    .jsonArray[0]
                    .jsonObject
            assertEquals("ApplicationExitCrash", exitCrashEx["type"]!!.jsonPrimitive.content)
            assertEquals(1, exitCrashEx["stacktrace"]!!.jsonObject["frames"]!!.jsonArray.size)

            val anrNoMainEnv =
                buildSentryEnvelope(
                    dsn = sampleDsn,
                    crashId = "1700000032000-anr-4006.txt",
                    crashReportText =
                        "TNTmux crash report\nKind: anr\nTrace:\n  at com.tntmux.Worker.run(W.kt:5)\n\n  at ignored.Other.run(O.kt:1)\n",
                    environment = null,
                    automatic = false,
                    sentAtMs = 1_700_000_035_000L,
                )
            val anrNoMainFrames =
                Json.parseToJsonElement(anrNoMainEnv.decodeToString().lines()[2])
                    .jsonObject["exception"]!!
                    .jsonObject["values"]!!
                    .jsonArray[0]
                    .jsonObject["stacktrace"]!!
                    .jsonObject["frames"]!!
                    .jsonArray
            assertEquals(1, anrNoMainFrames.size)

            val bareNativeEnv =
                buildSentryEnvelope(
                    dsn = sampleDsn,
                    crashId = "1700000033000-native-4007.txt",
                    crashReportText = "TNTmux crash report\nKind: native\nABIs: arm64-v8a, \n",
                    environment = env,
                    automatic = false,
                    sentAtMs = 1_700_000_035_000L,
                )
            val bareNativeEvent =
                Json.parseToJsonElement(bareNativeEnv.decodeToString().lines()[2]).jsonObject
            assertNull(bareNativeEvent["debug_meta"])
            assertEquals(
                "com.tntmux@0.2.0+1430",
                bareNativeEvent["release"]!!.jsonPrimitive.content,
            )
            assertEquals(
                "NativeCrash",
                bareNativeEvent["exception"]!!
                    .jsonObject["values"]!!
                    .jsonArray[0]
                    .jsonObject["type"]!!
                    .jsonPrimitive
                    .content,
            )

            // Fallback summary/description branches for native, generic exit, and empty ANR thread.
            val summaryNativeEnv =
                buildSentryEnvelope(
                    dsn = sampleDsn,
                    crashId = "1700000034000-native-4008.txt",
                    crashReportText =
                        "TNTmux crash report\nKind: native\nSummary: SIGABRT\nDescription: abort called\n",
                    environment = null,
                    automatic = false,
                    sentAtMs = 1_700_000_035_000L,
                )
            val summaryNativeEx =
                Json.parseToJsonElement(summaryNativeEnv.decodeToString().lines()[2])
                    .jsonObject["exception"]!!
                    .jsonObject["values"]!!
                    .jsonArray[0]
                    .jsonObject
            assertEquals("SIGABRT", summaryNativeEx["type"]!!.jsonPrimitive.content)
            assertEquals("abort called", summaryNativeEx["value"]!!.jsonPrimitive.content)

            val summaryExitEnv =
                buildSentryEnvelope(
                    dsn = sampleDsn,
                    crashId = "1700000035000-crash-4009.txt",
                    crashReportText =
                        "TNTmux crash report\nKind: crash\nSummary: OutOfMemoryError\n",
                    environment = null,
                    automatic = false,
                    sentAtMs = 1_700_000_035_000L,
                )
            val summaryExitEx =
                Json.parseToJsonElement(summaryExitEnv.decodeToString().lines()[2])
                    .jsonObject["exception"]!!
                    .jsonObject["values"]!!
                    .jsonArray[0]
                    .jsonObject
            assertEquals("OutOfMemoryError", summaryExitEx["type"]!!.jsonPrimitive.content)
            assertEquals("OutOfMemoryError", summaryExitEx["value"]!!.jsonPrimitive.content)
            assertNull(summaryExitEx["stacktrace"])

            val emptyAnrThreadEnv =
                buildSentryEnvelope(
                    dsn = sampleDsn,
                    crashId = "1700000036000-anr-4010.txt",
                    crashReportText =
                        "TNTmux crash report\nKind: anr\nTrace:\n\"main\" tid=1 Blocked\n  held mutexes= \"mutator lock\"\n\"Binder:1\" tid=2 Waiting\n  at android.os.Binder.transact(Binder.java:10)\n",
                    environment = null,
                    automatic = false,
                    sentAtMs = 1_700_000_035_000L,
                )
            assertNull(
                Json.parseToJsonElement(emptyAnrThreadEnv.decodeToString().lines()[2])
                    .jsonObject["exception"]!!
                    .jsonObject["values"]!!
                    .jsonArray[0]
                    .jsonObject["stacktrace"],
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun httpTransportHandlesSuccessRateLimitErrorAndRedirectRefusal() {
        var nextStatus = 200
        var nextRetryAfter: String? = null
        var receivedAuth: String? = null
        var receivedContentType: String? = null
        var receivedBody: String? = null

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/67890/envelope/") { exchange ->
            receivedAuth = exchange.requestHeaders.getFirst("X-Sentry-Auth")
            receivedContentType = exchange.requestHeaders.getFirst("Content-Type")
            receivedBody = exchange.requestBody.readBytes().decodeToString()
            if (nextRetryAfter != null) {
                exchange.responseHeaders.add("Retry-After", nextRetryAfter!!)
            }
            if (nextStatus == 302) {
                exchange.responseHeaders.add(
                    "Location",
                    "http://127.0.0.1:${server.address.port}/other",
                )
            }
            val resp = """{"id":"ok"}""".toByteArray()
            exchange.sendResponseHeaders(nextStatus, resp.size.toLong())
            exchange.responseBody.use { it.write(resp) }
        }
        server.start()
        val endpoint = "http://127.0.0.1:${server.address.port}/api/67890/envelope/"
        try {
            val payload = "{}\n{}\n{}\n".toByteArray()
            val ok = HttpSentryTransport.post(endpoint, sampleDsn.authHeader, payload)
            assertEquals(SentryUploadResult.Sent, ok)
            assertEquals(sampleDsn.authHeader, receivedAuth)
            assertEquals("application/x-sentry-envelope", receivedContentType)
            assertEquals("{}\n{}\n{}\n", receivedBody)

            nextStatus = 429
            nextRetryAfter = "60"
            assertEquals(
                SentryUploadResult.RateLimited(60),
                HttpSentryTransport.post(endpoint, sampleDsn.authHeader, payload),
            )

            nextRetryAfter = null
            assertEquals(
                SentryUploadResult.RateLimited(null),
                HttpSentryTransport.post(endpoint, sampleDsn.authHeader, payload),
            )

            nextStatus = 302
            assertEquals(
                SentryUploadResult.Failed("HTTP 302"),
                HttpSentryTransport.post(endpoint, sampleDsn.authHeader, payload),
            )

            nextStatus = 500
            assertEquals(
                SentryUploadResult.Failed("HTTP 500"),
                HttpSentryTransport.post(endpoint, sampleDsn.authHeader, payload),
            )
        } finally {
            server.stop(0)
        }

        // Closed port produces a clean Failed result without throwing.
        val failed = HttpSentryTransport.post(endpoint, sampleDsn.authHeader, "{}".toByteArray())
        assertTrue(failed is SentryUploadResult.Failed)

        // Reporter propagates transport results and enforces the 128 KiB envelope size cap.
        val reporter =
            SentryCrashReporter(
                transport = { _, _, _ -> SentryUploadResult.Sent },
                clock = { 1_700_000_000_000L },
            )
        val sent =
            reporter.send(
                sampleDsn,
                "1700000000000-jvm-1.txt",
                "TNTmux crash report\nKind: jvm\nSummary: Boom\n",
                null,
                automatic = false,
            )
        assertEquals(SentryUploadResult.Sent, sent)

        val limited =
            SentryCrashReporter(transport = { _, _, _ -> SentryUploadResult.RateLimited(30) })
                .send(sampleDsn, "1700000000000-jvm-1.txt", "Kind: jvm\n", null, automatic = true)
        assertEquals(SentryUploadResult.RateLimited(30), limited)

        val oversizedBreadcrumbs =
            "TNTmux crash report\nKind: jvm\nSummary: Huge\nBreadcrumbs (2000)\n" +
                (1..2000).joinToString("\n") { "+0.001s " + "x".repeat(120) }
        val oversized =
            reporter.send(
                sampleDsn,
                "1700000000000-jvm-1.txt",
                oversizedBreadcrumbs,
                null,
                automatic = false,
            )
        assertEquals(SentryUploadResult.Failed("Envelope too large"), oversized)
    }
}
