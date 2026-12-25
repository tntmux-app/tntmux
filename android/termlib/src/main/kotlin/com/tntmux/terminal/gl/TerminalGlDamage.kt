package com.tntmux.terminal.gl

import java.util.BitSet
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Damage on the GL desktop's surface (docs/rendering.md, "Frame scheduling"): rects of surface
 * pixels with a top-left origin, as (x, y, width, height). A frame redraws only its damage and
 * tells EGL so (EGL_KHR_partial_update, swap with damage).
 */
object TerminalGlDamage {
    /** Past this many rects, scissoring each costs more than drawing their bounds. */
    const val MAX_RECTS = 16

    /**
     * Runs of a tile's [rows] as rects. Each run's rows widen by [pad] pixels of ink above and
     * below, sit at [originY] and [scale], widen by a pixel each way (the GPU snaps the terminal's
     * corner and its rows to whole pixels apart, [TerminalGlSnap]) and clip to [clip] (left, top,
     * right, bottom).
     */
    fun rowRuns(
        rows: BitSet,
        rowCount: Int,
        cellHeight: Float,
        pad: Float,
        originY: Float,
        scale: Float,
        clip: IntArray,
        out: MutableList<IntArray>,
    ) {
        if (clip[2] <= clip[0]) return
        var row = rows.nextSetBit(0)
        while (row in 0 until rowCount) {
            var last = row
            while (last + 1 < rowCount && rows.get(last + 1)) last++
            val top = maxOf(clip[1], floor(originY + (row * cellHeight - pad) * scale).toInt() - 1)
            val bottom =
                minOf(clip[3], ceil(originY + ((last + 1) * cellHeight + pad) * scale).toInt() + 1)
            if (bottom > top) out += intArrayOf(clip[0], top, clip[2] - clip[0], bottom - top)
            row = rows.nextSetBit(last + 1)
        }
    }

    /**
     * Joins bands of the same columns that touch, and drops rects inside others, so a tile's
     * changed rows draw once; more than [MAX_RECTS] become their bounds. Rects that only partly
     * overlap (bands of overlapping tiles) both stay.
     */
    fun merge(rects: List<IntArray>): List<IntArray> {
        val joined = ArrayList<IntArray>()
        for (r in
            rects
                .filter { it[2] > 0 && it[3] > 0 }
                .sortedWith(compareBy({ it[0] }, { it[2] }, { it[1] }))) {
            val last = joined.lastOrNull()
            if (last != null && last[0] == r[0] && last[2] == r[2] && r[1] <= last[1] + last[3]) {
                last[3] = maxOf(last[1] + last[3], r[1] + r[3]) - last[1]
            } else {
                joined += r.copyOf()
            }
        }
        val kept = ArrayList<IntArray>()
        for (r in joined.sortedByDescending { it[2].toLong() * it[3] }) {
            if (kept.none { contains(it, r) }) kept += r
        }
        kept.sortWith(compareBy({ it[1] }, { it[0] }))
        return if (kept.size > MAX_RECTS) listOf(bounds(kept)) else kept
    }

    fun bounds(rects: List<IntArray>): IntArray {
        val left = rects.minOf { it[0] }
        val top = rects.minOf { it[1] }
        return intArrayOf(
            left,
            top,
            rects.maxOf { it[0] + it[2] } - left,
            rects.maxOf { it[1] + it[3] } - top,
        )
    }

    /**
     * [rects] flattened for EGL, whose origin is the bottom-left corner of a [surfaceHeight]
     * surface.
     */
    fun toEgl(rects: List<IntArray>, surfaceHeight: Int): IntArray {
        val out = IntArray(rects.size * 4)
        for ((i, r) in rects.withIndex()) {
            out[i * 4] = r[0]
            out[i * 4 + 1] = surfaceHeight - r[1] - r[3]
            out[i * 4 + 2] = r[2]
            out[i * 4 + 3] = r[3]
        }
        return out
    }

    private fun contains(outer: IntArray, inner: IntArray) =
        outer[0] <= inner[0] &&
            outer[1] <= inner[1] &&
            outer[0] + outer[2] >= inner[0] + inner[2] &&
            outer[1] + outer[3] >= inner[1] + inner[3]
}

/**
 * A resized surface's frames. After the surface resizes, EGL hands out one more buffer of the old
 * size (measured on a Pixel 5), and with nothing else changing the frame drawn into it would stay
 * on screen. So after a resize every frame draws whole and another follows, until one draws into a
 * buffer of the new size, or [limit] have tried where EGL can't say which size a buffer has.
 */
class TerminalGlResize(private val limit: Int = 3) {
    private var pending = 0

    /**
     * Whether a frame must draw whole: the surface resized and no frame has drawn at its new size
     * yet.
     */
    val whole: Boolean
        get() = pending > 0

    /** The surface took a new size. */
    fun changed() {
        pending = limit
    }

    /**
     * A frame drew, into a buffer of the surface's size if [fits]: whether another frame must
     * follow.
     */
    fun drawn(fits: Boolean): Boolean {
        if (pending == 0) return false
        pending = if (fits) 0 else pending - 1
        return pending > 0
    }
}

/**
 * The last frames' damage. A frame drawn into a buffer several frames old (EGL's buffer age) also
 * repaints what changed since that buffer was last drawn.
 */
class TerminalGlDamageHistory(private val frames: Int = 4) {
    private val history = ArrayDeque<List<IntArray>>()

    fun clear() = history.clear()

    /**
     * What a frame whose own damage is [frame] repaints in a buffer [bufferAge] frames old: its
     * damage and that of the frames since, or [whole] when the buffer's contents are unknown
     * (age 0) or older than the frames kept.
     */
    fun region(frame: List<IntArray>, bufferAge: Int, whole: IntArray): List<IntArray> =
        if (bufferAge < 1 || bufferAge > history.size + 1) listOf(whole)
        else TerminalGlDamage.merge(frame + history.take(bufferAge - 1).flatten())

    /** Keeps [frame]'s damage, the newest first. */
    fun record(frame: List<IntArray>) {
        history.addFirst(frame)
        while (history.size > frames) history.removeLast()
    }
}

/**
 * GL-thread redraw requests: completion follows a successful correctly sized swap, or cancellation.
 * Bounded failure releases window synchronization with a diagnostic from the caller, never a hung
 * UI.
 */
class TerminalGlRedraw(private val limit: Int = 3) {
    private val completions = ArrayList<Runnable>()
    private var attempts = 0
    val pending: Boolean
        get() = completions.isNotEmpty()

    fun request(completion: Runnable) {
        if (!pending) attempts = 0
        completions += completion
    }

    /** Returns true only when requests had to be abandoned after repeated failed frames. */
    fun drawn(swapped: Boolean, fits: Boolean, sizeKnown: Boolean = true): Boolean {
        if (!pending) return false
        if (swapped && sizeKnown && fits) {
            cancel()
            return false
        }
        attempts = if (swapped && sizeKnown) 0 else attempts + 1
        if (attempts < limit) return false
        cancel()
        return true
    }

    fun cancel() {
        val finished = completions.toList()
        completions.clear()
        finished.forEach { it.run() }
    }
}

/** Called under the renderer lock: queued resumes cannot cross a teardown boundary. */
class TerminalGlPresentation(initiallyPresenting: Boolean = false) {
    var presenting = initiallyPresenting
        private set

    private var epoch = 0L

    fun suspend() {
        epoch++
        presenting = false
    }

    fun resumeToken(): Long? = if (presenting) null else epoch

    fun resume(token: Long): Boolean {
        if (token != epoch || presenting) return false
        presenting = true
        return true
    }
}
