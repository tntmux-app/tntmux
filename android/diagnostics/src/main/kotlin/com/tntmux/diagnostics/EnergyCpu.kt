package com.tntmux.diagnostics

import java.io.File

/*
 * Process and per-thread CPU from /proc, read only at foreground/background
 * changes (docs/energy.md, "CPU: background periods and the foreground").
 */

data class ThreadSample(
    val tid: Int,
    val name: String,
    val utimeTicks: Long,
    val stimeTicks: Long,
    val voluntary: Long,
    val involuntary: Long,
    /** When the thread started (stat field 22): a reused tid starts later. */
    val startTicks: Long = 0,
)

data class CpuSample(val pid: Int, val processTicks: Long, val threads: List<ThreadSample>)

/**
 * `pid (comm) state …` → (pid, comm, utime, stime, starttime). The name may hold spaces and parens.
 */
fun parseStat(line: String): ParsedStat? {
    val open = line.indexOf(" (")
    val close = line.lastIndexOf(')')
    if (open < 1 || close < open) return null
    val pid = line.substring(0, open).toIntOrNull() ?: return null
    val fields = line.substring(close + 1).trim().split(' ')
    // Fields 14 and 15 of stat; the remainder starts at field 3.
    val utime = fields.getOrNull(11)?.toLongOrNull() ?: return null
    val stime = fields.getOrNull(12)?.toLongOrNull() ?: return null
    // Real /proc always has it; a process total does not need it.
    val start = fields.getOrNull(19)?.toLongOrNull() ?: 0
    return ParsedStat(pid, line.substring(open + 2, close), utime, stime, start)
}

data class ParsedStat(
    val pid: Int,
    val name: String,
    val utimeTicks: Long,
    val stimeTicks: Long,
    val startTicks: Long = 0,
)

/** Voluntary and involuntary context switches from a `status` file. */
fun parseSwitches(status: String): Pair<Long, Long> {
    fun field(name: String) =
        status
            .lineSequence()
            .firstOrNull { it.startsWith("$name:") }
            ?.substringAfter(':')
            ?.trim()
            ?.toLongOrNull() ?: 0
    return field("voluntary_ctxt_switches") to field("nonvoluntary_ctxt_switches")
}

/** One reading of [proc] (normally `/proc/self`); null when unreadable. */
fun readCpu(proc: File): CpuSample? {
    val process =
        runCatching { parseStat(File(proc, "stat").readText()) }.getOrNull() ?: return null
    val threads =
        File(proc, "task").listFiles().orEmpty().mapNotNull { task ->
            runCatching {
                val stat = parseStat(File(task, "stat").readText()) ?: return@runCatching null
                val (voluntary, involuntary) = parseSwitches(File(task, "status").readText())
                ThreadSample(
                    stat.pid,
                    stat.name,
                    stat.utimeTicks,
                    stat.stimeTicks,
                    voluntary,
                    involuntary,
                    stat.startTicks,
                )
            }
                .getOrNull()
        }
    return CpuSample(process.pid, process.utimeTicks + process.stimeTicks, threads)
}

/** Milliseconds per CPU clock tick; Android's 100 Hz when the platform cannot say. */
fun clockTickMs(ticksPerSecond: Long?): Long =
    if (ticksPerSecond != null && ticksPerSecond in 1..1_000) 1_000 / ticksPerSecond else 10

/** Thread names grouped so pools and binder threads add up: `binder:123_4` → `binder`. */
fun threadGroup(name: String, tid: Int, pid: Int): String {
    if (tid == pid) return "main"
    val base =
        name.substringBefore(':').trimEnd {
            it.isDigit() || it == '-' || it == '_' || it == '#' || it == ' '
        }
    return base.ifEmpty { "other" }
}

/**
 * CPU used between two readings, per thread group; threads that ended are lost. A thread is the
 * same one when its tid and start time match: threads are renamed (JNA names native callers
 * `Thread-N` when it attaches them), and a renamed thread's earlier CPU is not new.
 */
fun cpuDelta(before: CpuSample, after: CpuSample, tickMs: Long): Map<String, CpuGroup> {
    val earlier = before.threads.associateBy { it.tid }
    val groups = sortedMapOf<String, CpuGroup>()
    for (thread in after.threads) {
        val start = earlier[thread.tid]?.takeIf { it.startTicks == thread.startTicks }
        val used =
            CpuGroup(
                threads = 1,
                utimeMs = (thread.utimeTicks - (start?.utimeTicks ?: 0)).coerceAtLeast(0) * tickMs,
                stimeMs = (thread.stimeTicks - (start?.stimeTicks ?: 0)).coerceAtLeast(0) * tickMs,
                voluntary = (thread.voluntary - (start?.voluntary ?: 0)).coerceAtLeast(0),
                involuntary = (thread.involuntary - (start?.involuntary ?: 0)).coerceAtLeast(0),
            )
        val group = threadGroup(thread.name, thread.tid, after.pid)
        val sum = groups[group] ?: CpuGroup()
        groups[group] =
            CpuGroup(
                sum.threads + used.threads,
                sum.utimeMs + used.utimeMs,
                sum.stimeMs + used.stimeMs,
                sum.voluntary + used.voluntary,
                sum.involuntary + used.involuntary,
            )
    }
    return groups
}
