package com.tntmux.terminal.termlib

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorImpl

/**
 * An optional cap on frames caused by terminal output alone (the app's battery saver). While a
 * terminal's desktop holds its interaction request ([TerminalFrameRateBoost]) the terminal runs
 * uncapped; otherwise shown terminals publish snapshots at most [maxOutputFps] times a second, all
 * on one shared beat ([terminalOutputBeat]), and with no new content there is no new frame. Main
 * thread only.
 */
object TerminalOutputPacing {
    private var cap by mutableStateOf<Float?>(null)

    /** Frames per second for output while nobody interacts; null leaves the display's rate. */
    var maxOutputFps: Float?
        get() = cap
        set(value) {
            require(value == null || (value.isFinite() && value > 0f)) {
                "Invalid output frame cap $value"
            }
            if (value == cap) return
            cap = value
            listener?.invoke(value)
        }

    /** Called when the cap changes. */
    @JvmStatic var listener: ((Float?) -> Unit)? = null

    /**
     * The rate a terminal's output may use: the display's, under the cap while not interacting, and
     * under the terminal's own [limit] (a tile not being watched) either way.
     */
    fun outputRate(displayRate: Float, boosted: Boolean, limit: Int? = null): Float {
        if (!displayRate.isFinite() || displayRate <= 0f) return displayRate
        var rate = displayRate
        cap?.takeUnless { boosted }?.let { rate = minOf(rate, it) }
        limit?.let { rate = minOf(rate, it.toFloat()) }
        return rate
    }
}

/**
 * Caps this terminal's output at [fps] frames a second, or lifts its own cap (null), on top of
 * [TerminalOutputPacing]: the app slows tiles nobody watches. Main thread only.
 */
fun TerminalEmulator.setOutputLimit(fps: Int?) {
    require(fps == null || fps > 0) { "Invalid output limit $fps" }
    (this as? TerminalEmulatorImpl)?.outputLimit?.value = fps
}

/** Nanoseconds in a thousand seconds: beats are kept in thousandths of a frame a second. */
private const val KILOSECOND_NANOS = 1_000_000_000_000L

/**
 * Beat [n] of a rate of [milliFps]: ceil(n·10¹²/milliFps) ns, every rate counted from one origin.
 */
private fun beatTime(n: Long, milliFps: Long): Long {
    // n·10¹² overflows within a day of uptime; split it as n·q·milliFps + n·r.
    val whole = KILOSECOND_NANOS / milliFps
    val rest = KILOSECOND_NANOS % milliFps
    return n * whole - Math.floorDiv(-n * rest, milliFps)
}

/** The last beat at or before [time]: floor(time·milliFps/10¹²), split the same way. */
private fun beatIndex(time: Long, milliFps: Long): Long =
    Math.floorDiv(time, KILOSECOND_NANOS) * milliFps +
        Math.floorDiv(Math.floorMod(time, KILOSECOND_NANOS) * milliFps, KILOSECOND_NANOS)

/**
 * When capped output at [milliFps] (thousandths of a frame a second) becomes due: the first beat at
 * or after [earliest] on the shared monotonic clock. Every capped terminal publishes on the same
 * beats, so output from several tiles shares frames (each on its own phase, two tiles streaming at
 * 50 Hz drew 45 frames a second under a 30 fps cap, 31 on the beat). Beats of every rate count from
 * one origin, so a slower rate's beats are among a faster one's whenever the rates divide: 10 fps
 * lands on every third 30 fps beat.
 */
fun terminalOutputBeat(earliest: Long, milliFps: Long): Long =
    beatTime(beatIndex(earliest - 1, milliFps) + 1, milliFps)

/** The beat after the one a snapshot taken at [now] belongs to: at most one per beat. */
fun terminalNextOutputBeat(now: Long, milliFps: Long): Long =
    beatTime(beatIndex(now, milliFps) + 1, milliFps)
