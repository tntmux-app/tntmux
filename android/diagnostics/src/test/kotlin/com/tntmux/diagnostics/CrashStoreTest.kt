package com.tntmux.diagnostics

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashStoreTest {
    @Test
    fun recordsJvmCrashAcknowledgesEvictsOldestAndBlocksPathTraversal() {
        val dir = Files.createTempDirectory("crash-store-test").toFile()
        try {
            var now = 1_700_000_000_000L
            val store = CrashStore(dir, clock = { now })
            val ring = DiagnosticRing(elapsedMs = { 1_500L })
            ring.record(BreadcrumbCode.ACTIVITY_START)
            ring.record(BreadcrumbCode.TILE_OPEN, entityId = "secret-tile")

            val root = IllegalArgumentException("tskey-api-secret-leak")
            val top =
                IllegalStateException("boom\nnext", root).apply {
                    stackTrace =
                        Array(70) { i ->
                            StackTraceElement("com.tntmux.Test", "m$i", "Test.kt", i + 1)
                        }
                }
            val id =
                store.recordJvmCrash(
                    threadName = "main",
                    throwable = top,
                    versionName = "0.2.0",
                    versionCode = 2001L,
                    sdkInt = 36,
                    abis = listOf("arm64-v8a"),
                    breadcrumbs = BreadcrumbSnapshot(ring.formatSnapshot(64).lines, dropped = 3L),
                    pid = 1234,
                )
            assertNotNull(id)
            val report = store.readReport(id!!)!!
            assertTrue(report.contains("Kind: jvm"))
            assertTrue(report.contains("Summary: IllegalStateException"))
            assertTrue(report.contains("Version: 0.2.0 (code 2001)"))
            assertTrue(report.contains("java.lang.IllegalStateException: boom next"))
            assertTrue(report.contains("... 6 more"))
            assertTrue(report.contains("Breadcrumbs (2, dropped 3)"))
            assertTrue(report.contains("Caused by: java.lang.IllegalArgumentException: [redacted]"))
            assertFalse(report.contains("tskey-api-secret-leak"))
            assertTrue(report.contains("activity.start"))
            assertFalse(report.contains("secret-tile"))

            val unacked = store.latestUnacknowledged()!!
            assertEquals(id, unacked.id)
            assertEquals("jvm", unacked.kind)
            assertEquals("IllegalStateException", unacked.title)
            assertEquals(id, store.latestUnacknowledged(minTimestampMs = now)!!.id)
            assertNull(store.latestUnacknowledged(minTimestampMs = now + 1L))
            assertEquals(listOf(id), store.listSummaries().map { it.id })
            assertEquals(emptySet<String>(), store.sentIds())
            assertEquals(listOf(id), store.unsentAfter(now).map { it.id })
            assertEquals(emptyList<String>(), store.unsentAfter(now + 1L).map { it.id })
            store.markSent("../evil.txt")
            store.markSent("1700000000999-jvm-1.txt")
            assertEquals(emptySet<String>(), store.sentIds())
            store.markSent(id)
            assertEquals(setOf(id), store.sentIds())
            assertEquals(emptyList<String>(), store.unsentAfter(now))

            store.acknowledge(id)
            assertNull(store.latestUnacknowledged())
            assertEquals(listOf(id), store.listSummaries().map { it.id })

            // Corrupted marker file never permanently silences new crashes, and older IDs never
            // move acknowledgement backward.
            File(dir, "orphaned.tmp").writeText("partial")
            store.pruneOrphanedTempFiles()
            assertFalse(File(dir, "orphaned.tmp").exists())
            File(dir, "acked.txt").writeText("corrupted-not-a-crash-id")
            assertEquals(id, store.latestUnacknowledged()!!.id)
            store.acknowledge(id)
            store.acknowledge("0000000000001-jvm-1.txt")
            assertNull(store.latestUnacknowledged())

            // Path traversal IDs and invalid exit kinds are rejected safely.
            assertNull(store.readReport("../acked.txt"))
            store.acknowledge("../acked.txt")
            assertFalse(
                store.recordExitCrash(
                    CrashExitRecord(now + 500L, 1, "../evil", 0, 100, null, null, null),
                    "0.2.0",
                    1L,
                    36,
                    emptyList(),
                ),
            )

            // Evicts oldest files when exceeding MAX_CRASH_STORE_BYTES even under MAX_CRASH_FILES.
            File(dir, "0000000000002-jvm-2.txt")
                .writeBytes(ByteArray(MAX_CRASH_STORE_BYTES + 1024) { 'x'.code.toByte() })
            // Evicts oldest files beyond MAX_CRASH_FILES.
            repeat(MAX_CRASH_FILES + 2) { index ->
                now += 1_000L
                store.recordJvmCrash(
                    threadName = "worker-$index",
                    throwable = RuntimeException("err $index"),
                    versionName = "0.2.0",
                    versionCode = 2001L,
                    sdkInt = 36,
                    abis = emptyList(),
                    breadcrumbs = BreadcrumbSnapshot(emptyList(), 0L),
                    pid = 2000 + index,
                )
            }
            val summaries = store.listSummaries()
            assertEquals(MAX_CRASH_FILES, summaries.size)
            assertTrue(summaries[0].timestampMs > summaries.last().timestampMs)
            assertNull(store.readReport(id))
            assertEquals(emptySet<String>(), store.sentIds())
            store.markSent(summaries[0].id)
            assertEquals(setOf(summaries[0].id), store.sentIds())
            assertEquals(summaries[0].id, store.latestUnacknowledged()!!.id)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun deduplicatesJvmExitCrashAndPersistsNativeAndAnrRecords() {
        val dir = Files.createTempDirectory("crash-store-exit").toFile()
        try {
            val baseTime = 1_700_000_050_000L
            val store = CrashStore(dir, clock = { baseTime })
            store.recordJvmCrash(
                threadName = "main",
                throwable = IllegalStateException("fatal"),
                versionName = "0.2.0",
                versionCode = 10L,
                sdkInt = 36,
                abis = listOf("arm64-v8a"),
                breadcrumbs = BreadcrumbSnapshot(emptyList(), 0L),
                pid = 5555,
            )

            // Matching REASON_CRASH for the same PID within 60 s is skipped as duplicate.
            val dupCrash =
                CrashExitRecord(
                    timestampMs = baseTime + 2_000L,
                    pid = 5555,
                    kind = "crash",
                    status = 0,
                    importance = 100,
                    description = "IllegalStateException",
                    processStateSummary = "v=10 fg=1 p=active t=2 b=0",
                    trace = null,
                )
            assertFalse(store.recordExitCrash(dupCrash, "0.2.0", 10L, 36, listOf("arm64-v8a")))

            // Native crash and ANR are persisted with signal/description/processStateSummary.
            val nativeExit =
                CrashExitRecord(
                    timestampMs = baseTime + 5_000L,
                    pid = 6666,
                    kind = "native",
                    status = 11,
                    importance = 100,
                    description = "native crash",
                    processStateSummary = "v=10 fg=1 p=active t=1 b=4",
                    trace =
                        "ABI: arm64\nSignal: SIGSEGV (11)\nBacktrace:\n  ${'#'}00 pc 0001 libtntmux_ffi.so",
                )
            assertTrue(store.recordExitCrash(nativeExit, "0.2.0", 10L, 36, listOf("arm64-v8a")))
            // Recording the same exit again is idempotent.
            assertFalse(store.recordExitCrash(nativeExit, "0.2.0", 10L, 36, listOf("arm64-v8a")))

            val anrExit =
                CrashExitRecord(
                    timestampMs = baseTime + 10_000L,
                    pid = 7777,
                    kind = "anr",
                    status = 0,
                    importance = 100,
                    description = "Input dispatching timed out",
                    processStateSummary = "v=10 fg=1 p=active t=1 b=5",
                    trace = "\"main\" tid=1 Blocked",
                )
            assertTrue(store.recordExitCrash(anrExit, "0.2.0", 10L, 36, listOf("arm64-v8a")))

            val nonDupCrash =
                CrashExitRecord(
                    timestampMs = baseTime + 12_000L,
                    pid = 8888,
                    kind = "crash",
                    status = 0,
                    importance = 100,
                    description = null,
                    processStateSummary = null,
                    trace = null,
                )
            assertTrue(store.recordExitCrash(nonDupCrash, "0.2.0", 10L, 36, listOf("arm64-v8a")))

            // Native crash without trace falls back to "Native crash" title; non-dup crash outside
            // 60 s window is retained.
            val bareNative =
                CrashExitRecord(
                    timestampMs = baseTime + 80_000L,
                    pid = 5555,
                    kind = "native",
                    status = 11,
                    importance = 100,
                    description = null,
                    processStateSummary = null,
                    trace = null,
                )
            assertTrue(store.recordExitCrash(bareNative, "0.2.0", 10L, 36, emptyList()))

            val summaries = store.listSummaries()
            assertEquals(
                listOf("native", "crash", "anr", "native", "jvm"),
                summaries.map { it.kind },
            )
            assertEquals("Native crash", summaries[0].title)
            assertEquals("Unexpected crash", summaries[1].title)
            assertEquals("App not responding", summaries[2].title)
            assertEquals("SIGSEGV (11)", summaries[3].title)

            val nativeReport = store.readReport(summaries[3].id)!!
            assertTrue(nativeReport.contains("Process state: v=10 fg=1 p=active t=1 b=4"))
            assertTrue(nativeReport.contains("libtntmux_ffi.so"))

            assertEquals(0L, store.readExitWatermark())
            store.writeExitWatermark(baseTime + 10_000L)
            store.writeExitWatermark(baseTime + 5_000L) // never moves backward
            assertEquals(baseTime + 10_000L, store.readExitWatermark())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun chainingUncaughtHandlerRecordsCrashChainsToPreviousAndGuardsReentrancy() {
        val dir = Files.createTempDirectory("crash-handler-test").toFile()
        try {
            val store = CrashStore(dir, clock = { 1_700_000_100_000L })
            val ring = DiagnosticRing(elapsedMs = { 500L })
            ring.record(BreadcrumbCode.WORKSPACE_FOREGROUND)
            val chained = mutableListOf<Throwable>()
            val previous = Thread.UncaughtExceptionHandler { _, t -> chained += t }
            val handler =
                chainingUncaughtHandler(
                    previous = previous,
                    store = store,
                    ring = ring,
                    versionName = "0.2.0",
                    versionCode = 12L,
                    sdkInt = 36,
                    abis = listOf("arm64-v8a"),
                    pid = 9001,
                )
            val error = IllegalStateException("uncaught test")
            handler.uncaughtException(Thread.currentThread(), error)
            assertEquals(listOf(error), chained)
            assertEquals(1, store.listSummaries().size)

            // Re-entrant call inside previous handler must neither write a duplicate crash nor
            // invoke previous recursively.
            val beforeReentry = store.listSummaries().size
            var previousCalls = 0
            var reentrantHandler: Thread.UncaughtExceptionHandler? = null
            reentrantHandler =
                chainingUncaughtHandler(
                    previous =
                        Thread.UncaughtExceptionHandler { t, _ ->
                            previousCalls++
                            reentrantHandler!!.uncaughtException(t, RuntimeException("nested"))
                        },
                    store = store,
                    ring = ring,
                    versionName = "0.2.0",
                    versionCode = 12L,
                    sdkInt = 36,
                    abis = emptyList(),
                    pid = 9002,
                )
            reentrantHandler.uncaughtException(Thread.currentThread(), RuntimeException("outer"))
            assertEquals(1, previousCalls)
            assertEquals(beforeReentry + 1, store.listSummaries().size)
            val noPrevious =
                chainingUncaughtHandler(null, store, ring, "0.2.0", 12L, 36, emptyList(), 9003)
            noPrevious.uncaughtException(Thread.currentThread(), RuntimeException())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun processStateSummaryAndTraceHelpersRespectByteBounds() {
        val summary =
            formatProcessStateSummary(
                versionCode = 2001L,
                foreground = true,
                phase = "active",
                tileCount = 4,
                lastBreadcrumbCode = 7,
            )
        assertTrue(summary.size <= MAX_PROCESS_STATE_SUMMARY_BYTES)
        assertEquals("v=2001 fg=1 p=active t=4 b=7", String(summary, Charsets.UTF_8))

        val emptyPhase = formatProcessStateSummary(1L, false, "", -1, -1)
        assertEquals("v=1 fg=0 p=unknown t=0 b=-1", String(emptyPhase, Charsets.UTF_8))

        // ASCII string longer than maxBytes/3 still fits under maxBytes without truncation.
        assertEquals("abcdefghij", truncateUtf8("abcdefghij", maxBytes = 12))
        assertEquals("", truncateUtf8("hello", maxBytes = 0))
        val tinyBudget = truncateUtf8("😀".repeat(4), maxBytes = 10)
        assertTrue(tinyBudget.toByteArray(Charsets.UTF_8).size <= 10)
        assertEquals(2, tinyBudget.codePointCount(0, tinyBudget.length))
        val truncated = truncateUtf8("😀".repeat(20), maxBytes = 25)
        assertTrue(truncated.toByteArray(Charsets.UTF_8).size <= 25)
        assertTrue(truncated.contains("[truncated]"))
        assertEquals(3, truncated.substringBefore("\n").codePointCount(0, 6))

        val trace =
            readSanitizedTextTrace(
                ByteArrayInputStream("line1\ntskey-secret-token\nline3\n".toByteArray()),
                maxBytes = 1024,
            )!!
        assertTrue(trace.contains("line1"))
        assertTrue(trace.contains("[redacted]"))
        assertFalse(trace.contains("tskey-secret-token"))

        assertNull(readSanitizedTextTrace(ByteArrayInputStream("abc".toByteArray()), maxBytes = 0))
        assertNull(readSanitizedTextTrace(ByteArrayInputStream(ByteArray(0)), maxBytes = 16))
        assertNull(
            readSanitizedTextTrace(ByteArrayInputStream("   \n\t ".toByteArray()), maxBytes = 16),
        )
        assertEquals(
            "abcd",
            readSanitizedTextTrace(ByteArrayInputStream("abcd".toByteArray()), maxBytes = 4),
        )
        val shortTrace =
            readSanitizedTextTrace(ByteArrayInputStream("abcdefghij".toByteArray()), maxBytes = 4)!!
        assertEquals("abcd\n[truncated]", shortTrace)

        // Multi-byte UTF-8 boundary truncation backs off cleanly without splitting a code point.
        val multiByteBoundary = truncateUtf8("a" + "😀".repeat(8), maxBytes = 20)
        assertTrue(multiByteBoundary.toByteArray(Charsets.UTF_8).size <= 20)
        assertTrue(multiByteBoundary.contains("[truncated]"))

        // Process state summary clamps past 128 bytes when multi-byte phase and max-width numbers
        // exceed the platform budget.
        val hugeSummary =
            formatProcessStateSummary(
                versionCode = Long.MIN_VALUE,
                foreground = true,
                phase = "漢".repeat(24),
                tileCount = Int.MAX_VALUE,
                lastBreadcrumbCode = Int.MIN_VALUE,
            )
        assertEquals(MAX_PROCESS_STATE_SUMMARY_BYTES, hugeSummary.size)
    }

    @Test
    fun handlesEdgeCasesInCausesDedupTempPruningAndFallbackTitles() {
        val dir = Files.createTempDirectory("crash-store-edges").toFile()
        try {
            val baseTime = 1_700_000_000_000L
            val store = CrashStore(dir, clock = { baseTime })

            // Orphaned .tmp file is pruned while a .tmp directory is left alone.
            java.io.File(dir, "orphan.tmp").writeText("stale")
            java.io.File(dir, "dir.tmp").mkdirs()
            store.pruneOrphanedTempFiles()
            assertFalse(java.io.File(dir, "orphan.tmp").exists())
            assertTrue(java.io.File(dir, "dir.tmp").isDirectory)

            // Anonymous exception (empty simpleName), cause chain deeper than MAX_CAUSE_DEPTH,
            // and a cause without a message.
            val deepCause =
                (1..8).fold<Int, Throwable>(RuntimeException()) { acc, idx ->
                    IllegalArgumentException(if (idx % 2 == 0) null else "level $idx", acc)
                }
            val anon = object : RuntimeException("anon failure", deepCause) {}
            val anonId =
                store.recordJvmCrash(
                    threadName = "   ",
                    throwable = anon,
                    versionName = "0.2.0",
                    versionCode = 1L,
                    sdkInt = 36,
                    abis = listOf("arm64-v8a"),
                    breadcrumbs = BreadcrumbSnapshot(emptyList(), 0L),
                    pid = 2001,
                )!!
            val anonReport = store.readReport(anonId)!!
            assertTrue(anonReport.contains("anon failure"))
            assertTrue(anonReport.contains("Caused by:"))

            // Self-referencing cause cycle stops cleanly without looping.
            val c1 = RuntimeException("cycle-1")
            val c2 = RuntimeException("cycle-2", c1)
            c1.initCause(c2)
            assertNotNull(
                store.recordJvmCrash(
                    "main",
                    c1,
                    "0.2.0",
                    1L,
                    36,
                    emptyList(),
                    BreadcrumbSnapshot(emptyList(), 0L),
                    pid = 2002,
                ),
            )

            // Exit crash with same PID outside 60 s dedup window and with null/blank trace is
            // saved.
            assertTrue(
                store.recordExitCrash(
                    CrashExitRecord(
                        timestampMs = baseTime + 120_000L,
                        pid = 2001,
                        kind = "crash",
                        status = 1,
                        importance = 100,
                        description = "   ",
                        processStateSummary = "",
                        trace = null,
                    ),
                    "0.2.0",
                    1L,
                    36,
                    emptyList(),
                ),
            )
            assertTrue(
                store.recordExitCrash(
                    CrashExitRecord(
                        timestampMs = baseTime + 130_000L,
                        pid = 2003,
                        kind = "anr",
                        status = 0,
                        importance = 100,
                        description = "",
                        processStateSummary = null,
                        trace = "   ",
                    ),
                    "0.2.0",
                    1L,
                    36,
                    emptyList(),
                ),
            )

            // Crash file lacking a Summary line falls back to defaultCrashTitle for ANR.
            val noSummaryId = "1700000200000-anr-2009.txt"
            java.io.File(dir, noSummaryId).writeText("TNTmux crash report\nKind: anr\n")
            val summaries = store.listSummaries()
            assertEquals("App not responding", summaries.first { it.id == noSummaryId }.title)

            // Monotonic acknowledge ignores an older ID after a newer ID is acknowledged.
            store.acknowledge(noSummaryId)
            store.acknowledge(anonId)
            assertNull(store.latestUnacknowledged())
        } finally {
            dir.deleteRecursively()
        }
    }
}
