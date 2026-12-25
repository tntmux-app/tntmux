package com.tntmux.diagnostics

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EnergyCpuTest {
    private fun stat(pid: Int, name: String, utime: Long, stime: Long) =
        "$pid ($name) S 1 2 3 4 5 6 7 8 9 10 $utime $stime 0 0 20 0 1 0 100 200 300\n"

    @Test
    fun statParsingSurvivesAwkwardThreadNamesAndRejectsGarbage() {
        assertEquals(
            ParsedStat(42, "tntmux-core", 7, 3, 100),
            parseStat(stat(42, "tntmux-core", 7, 3)),
        )
        assertEquals("a (b) c", parseStat(stat(5, "a (b) c", 1, 2))!!.name)
        assertNull(parseStat(""))
        assertNull(parseStat("x (y) S"))
        assertNull(parseStat("12 (y) S 1 2 3"))
        assertNull(parseStat("12 (y) S 1 2 3 4 5 6 7 8 9 10 u 1"))
        assertNull(parseStat("12 (y) S 1 2 3 4 5 6 7 8 9 10 1 s"))
        assertEquals(
            "no start time reads as 0",
            0L,
            parseStat("12 (y) S 1 2 3 4 5 6 7 8 9 10 1 1 0 0 20 0 1 0")!!.startTicks,
        )
        assertNull(parseStat("(y) S"))
        val status = "Name:\tx\nvoluntary_ctxt_switches:\t12\nnonvoluntary_ctxt_switches:\t 3\n"
        assertEquals(12L to 3L, parseSwitches(status))
        assertEquals(0L to 0L, parseSwitches("Name: x\nvoluntary_ctxt_switches: lots\n"))
    }

    @Test
    fun readsTheProcessAndEveryReadableThread() {
        val proc = Files.createTempDirectory("proc").toFile()
        try {
            assertNull("no stat file", readCpu(proc))
            File(proc, "stat").writeText(stat(100, "com.tntmux", 30, 20))
            assertEquals(CpuSample(100, 50, emptyList()), readCpu(proc))
            for ((tid, name) in
                listOf(100 to "com.tntmux", 101 to "tntmux-core", 102 to "binder:100_1")) {
                val task = File(proc, "task/$tid").apply { mkdirs() }
                File(task, "stat").writeText(stat(tid, name, tid.toLong(), 1))
                File(task, "status")
                    .writeText("voluntary_ctxt_switches:\t$tid\nnonvoluntary_ctxt_switches:\t1\n")
            }
            // A thread that exits while being read, and one with an unreadable stat, are skipped.
            File(proc, "task/103").mkdirs()
            File(proc, "task/104").mkdirs()
            File(proc, "task/104/stat").writeText("garbage")
            val sample = readCpu(proc)!!
            assertEquals(listOf(100, 101, 102), sample.threads.map { it.tid }.sorted())
            assertEquals(
                ThreadSample(101, "tntmux-core", 101, 1, 101, 1, 100),
                sample.threads.first { it.tid == 101 },
            )
        } finally {
            proc.deleteRecursively()
        }
    }

    @Test
    fun deltasGroupThreadsByNormalizedName() {
        assertEquals(10L, com.tntmux.diagnostics.clockTickMs(100))
        assertEquals(1L, com.tntmux.diagnostics.clockTickMs(1_000))
        assertEquals(10L, com.tntmux.diagnostics.clockTickMs(null))
        assertEquals(10L, com.tntmux.diagnostics.clockTickMs(0))
        assertEquals(10L, com.tntmux.diagnostics.clockTickMs(1_000_000))
        assertEquals("main", threadGroup("com.tntmux", 100, 100))
        assertEquals("binder", threadGroup("binder:100_2", 7, 100))
        assertEquals("DefaultDispatch", threadGroup("DefaultDispatch", 8, 100))
        assertEquals("pool-thread", threadGroup("pool-thread-12", 9, 100))
        assertEquals("other", threadGroup("12", 10, 100))
        val before =
            CpuSample(
                100,
                0,
                listOf(
                    ThreadSample(100, "com.tntmux", 10, 5, 4, 1),
                    ThreadSample(101, "binder:100_1", 1, 1, 1, 0),
                    ThreadSample(103, "gone", 9, 9, 9, 9),
                    ThreadSample(104, "reused", 50, 50, 50, 50, startTicks = 1),
                    // JNA renames a native thread each time it attaches it.
                    ThreadSample(106, "Thread-3", 100, 20, 7, 1, startTicks = 5),
                ),
            )
        val after =
            CpuSample(
                100,
                0,
                listOf(
                    ThreadSample(100, "com.tntmux", 12, 5, 6, 1),
                    ThreadSample(101, "binder:100_1", 1, 3, 2, 0),
                    ThreadSample(102, "binder:100_2", 0, 1, 1, 1),
                    // The same tid with a later start is a new thread: counted from zero.
                    ThreadSample(104, "fresh", 1, 0, 1, 0, startTicks = 2),
                    ThreadSample(105, "clock", 0, 0, 0, 0),
                    // Renamed, same start: only its new CPU counts.
                    ThreadSample(106, "Thread-9", 103, 21, 9, 1, startTicks = 5),
                ),
            )
        assertEquals(
            mapOf(
                "binder" to
                    CpuGroup(
                        threads = 2,
                        utimeMs = 0,
                        stimeMs = 30,
                        voluntary = 2,
                        involuntary = 1,
                    ),
                "clock" to CpuGroup(threads = 1),
                "fresh" to CpuGroup(threads = 1, utimeMs = 10, voluntary = 1),
                "main" to CpuGroup(threads = 1, utimeMs = 20, voluntary = 2),
                "Thread" to CpuGroup(threads = 1, utimeMs = 30, stimeMs = 10, voluntary = 2),
            ),
            cpuDelta(before, after, tickMs = 10),
        )
        // Counters that went backwards never turn negative.
        assertEquals(
            CpuGroup(threads = 1),
            cpuDelta(
                after,
                CpuSample(
                    100,
                    0,
                    listOf(
                        ThreadSample(101, "binder:100_1", 0, 0, 0, 0),
                    ),
                ),
                10,
            )["binder"],
        )
    }
}
