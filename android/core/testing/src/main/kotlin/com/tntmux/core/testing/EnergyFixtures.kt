package com.tntmux.core.testing

import com.tntmux.diagnostics.CpuSample
import com.tntmux.diagnostics.EnergyClock
import com.tntmux.diagnostics.EnergyPlatform
import com.tntmux.diagnostics.ExitEntry
import com.tntmux.diagnostics.PlatformState
import com.tntmux.diagnostics.ThreadSample

/** Fake clock and platform for energy tests. */
class FakeEnergyClock(var now: Long = 1_800_000_000_000) : EnergyClock {
    var nanos = 0L
    var elapsed = 10_000L

    override fun unixMs() = now

    override fun elapsedMs() = elapsed

    override fun nanos() = nanos.also { nanos += 2_000 }

    override fun utcOffsetMinutes(unixMs: Long) = 60
}

class FakeEnergyPlatform : EnergyPlatform {
    override val tickMs = 10L
    var state =
        PlatformState(
            sdk = 37,
            standbyBucket = 10,
            backgroundRestricted = false,
            batteryOptimizationExempt = false,
            vpn = true,
        )
    var cpu: CpuSample? = cpuSample(0)
    var exits = mutableListOf<ExitEntry>()
    var exitQueries = mutableListOf<Long>()

    override fun state() = state

    override fun cpu() = cpu

    override fun exitsAfter(watermark: Long): List<ExitEntry> {
        exitQueries += watermark
        return exits.filter { it.unixMs > watermark }
    }
}

fun cpuSample(ticks: Long, pid: Int = 100) =
    CpuSample(
        pid,
        10 * ticks,
        listOf(
            ThreadSample(pid, "com.tntmux", ticks, ticks, ticks, 0),
            ThreadSample(pid + 1, "tntmux-core", 2 * ticks, 0, 3 * ticks, ticks),
            ThreadSample(pid + 2, "binder:100_2", 0, ticks, ticks, 0),
        ),
    )
