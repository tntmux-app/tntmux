package com.tntmux.core.workspace

/** Small deterministic policy. Elapsed time, never wall time, drives retries. */
class RecoveryPolicy(private val random: () -> Double = { kotlin.random.Random.nextDouble() }) {
    fun delayMillis(failures: Int): Long {
        if (failures <= 0) return 0
        val cap =
            when (failures) {
                1 -> 1_000L
                2 -> 2_000L
                3 -> 4_000L
                4 -> 8_000L
                5 -> 16_000L
                else -> 30_000L
            }
        return (cap * (0.5 + random().coerceIn(0.0, 1.0) * 0.5)).toLong()
    }
}

enum class NetworkHint {
    UNKNOWN,
    OFFLINE,
    AVAILABLE,
}

fun interface WorkspaceNetwork {
    /** Callback may run on any thread. Closing releases exactly this observer. */
    fun observe(callback: (NetworkHint) -> Unit): AutoCloseable
}
