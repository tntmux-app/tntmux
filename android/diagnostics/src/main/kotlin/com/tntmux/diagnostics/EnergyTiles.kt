package com.tntmux.diagnostics

import com.tntmux.core.workspace.NeighbourPresentation
import com.tntmux.core.workspace.ReseedReason
import com.tntmux.core.workspace.TileEnergy
import com.tntmux.ffi.CloseReason
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import java.util.function.IntSupplier
import java.util.function.LongSupplier

/*
 * Per-tile and per-frame energy signals (docs/energy.md, "What the app
 * records": return and reveal latency, reseeds, foreground output by
 * visibility, and idle rendering). Controllers and the desktop call these
 * from code that already runs; nothing here schedules work.
 */

/** Where a tile's output stands while the app is open. */
enum class VisibilityClass {
    VISIBLE,
    PARTIAL,
    NEIGHBOUR,
    GRACE,
    PAUSED,
    BACKGROUND,
    REDUCED,
}

/** Where tile and frame events go: the recorder, which stamps the network and folds them. */
interface TileSink {
    fun elapsedMs(): Long

    /** Return ids are unique across tiles, so a first frame finds its own return. */
    fun nextId(): Long

    fun activity()

    fun returned(tile: String, event: ReturnEntry)

    fun firstFrame(id: Long, ms: Long)

    fun reseeded(tile: String, event: ReseedEntry)
}

/**
 * A tile's live energy state. Visibility, presentation, reseeds and Live are main-thread calls;
 * output arrives on the FFI thread and only touches atomics.
 */
class TileRecorder(
    private val tileId: String,
    private val sink: TileSink,
    private val breadcrumbs: DiagnosticRing? = null,
    private val breadcrumbEntityId: String? = tileId,
) : TileEnergy {
    @Volatile
    var visibility = VisibilityClass.VISIBLE
        private set

    /** Bytes and milliseconds per [VisibilityClass], for folding. */
    val bytes = AtomicLongArray(VisibilityClass.entries.size)
    private val millis = AtomicLongArray(VisibilityClass.entries.size)
    /** Output deliveries per [VisibilityClass]: the callbacks the core made. */
    val deltas = AtomicLongArray(VisibilityClass.entries.size)
    /** Read by the recorder's fold on its own thread. */
    @Volatile private var since = sink.elapsedMs()
    private var foreground = true
    private var wanted = true
    private var presented = false
    /** A first presenter is the tile appearing, not a return. */
    private var everPresented = false
    private var lastPresenterCount = 0
    private var neighbourOnly = false
    private var partial = false
    private var reduced = false
    private var pausedAt: Long? = null
    @Volatile
    var isClosed = false
        private set

    private var pausedInBackground = false
    private var pending: PendingReturn? = null
    private var lastReseedBytes = 0L
    /**
     * Live time of a return still waiting for its first drawn frame (which lands on the desktop's
     * render thread).
     */
    @Volatile private var awaitingFrame: Long? = null

    private var awaitingId = 0L

    private class PendingReturn(val kind: String, val startedAt: Long, val pausedMs: Long)

    override fun output(bytes: Int) {
        this.bytes.addAndGet(visibility.ordinal, bytes.toLong())
        deltas.incrementAndGet(visibility.ordinal)
        sink.activity()
    }

    override fun input() = sink.activity()

    override fun visibility(wanted: Boolean, foreground: Boolean) {
        val now = sink.elapsedMs()
        if (this.wanted != wanted || this.foreground != foreground) {
            breadcrumbs?.record(
                BreadcrumbCode.TILE_VISIBILITY,
                arg0 = if (wanted) 1 else 0,
                arg1 = if (foreground) 1 else 0,
                entityId = breadcrumbEntityId,
            )
        }
        this.wanted = wanted
        this.foreground = foreground
        if (!wanted) {
            pausedAt = now
            // A tile hidden before the app left is revealed later, not returned to; one restored
            // by the service with no UI was never presented, and its first showing is a return.
            pausedInBackground = !foreground && (presented || !everPresented)
            pending = null
        } else {
            pausedAt?.let { paused ->
                pending =
                    PendingReturn(if (pausedInBackground) "return" else "reveal", now, now - paused)
            }
            pausedAt = null
        }
        classify(now)
    }

    override fun presentation(presenters: Set<Any>, foreground: Boolean) {
        val now = sink.elapsedMs()
        // A handoff between presenters passes through no presenter at all within one frame.
        val wasGrace = visibility == VisibilityClass.GRACE && now - since >= HANDOFF_MS
        this.foreground = foreground
        val nextPresented = presenters.isNotEmpty()
        if (nextPresented != presented || presenters.size != lastPresenterCount) {
            lastPresenterCount = presenters.size
            breadcrumbs?.record(
                BreadcrumbCode.TILE_PRESENTATION,
                arg0 = presenters.size,
                arg1 = if (foreground) 1 else 0,
                entityId = breadcrumbEntityId,
            )
        }
        presented = nextPresented
        neighbourOnly = presented && presenters.all { it is NeighbourPresentation }
        classify(now)
        // Back within the grace: local, no refresh at all.
        if (wasGrace && presented && foreground && everPresented) {
            sink.returned(tileId, ReturnEntry(sink.nextId(), 0, "reveal", "local", 0, 0, 0))
        }
        everPresented = everPresented || presented
    }

    override fun partiallyExposed(partial: Boolean) {
        this.partial = partial
        classify(sink.elapsedMs())
    }

    override fun reduced(reduced: Boolean) {
        this.reduced = reduced
        classify(sink.elapsedMs())
    }

    override fun reseed(reason: ReseedReason, bytes: Long) {
        breadcrumbs?.record(
            BreadcrumbCode.TILE_RESEED,
            arg0 = reason.ordinal,
            arg1 = lengthBucket(bytes),
            entityId = breadcrumbEntityId,
        )
        lastReseedBytes = bytes
        val named =
            if (reason == ReseedReason.VISIBILITY) pending?.kind ?: "reveal"
            else reason.name.lowercase()
        // A resync of a tile in view is the refresh that should never happen.
        val visible =
            reason == ReseedReason.RESYNC &&
                (visibility == VisibilityClass.VISIBLE ||
                    visibility == VisibilityClass.PARTIAL ||
                    visibility == VisibilityClass.REDUCED)
        sink.reseeded(tileId, ReseedEntry(0, named, bytes, visibility.name.lowercase(), visible))
    }

    override fun live(suspended: Boolean, reconnecting: Any?) {
        breadcrumbs?.record(
            BreadcrumbCode.TILE_LIVE,
            arg0 = if (suspended) 1 else 0,
            arg1 = if (reconnecting != null) 1 else 0,
            entityId = breadcrumbEntityId,
        )
        if (suspended) return
        val waiting = pending ?: return
        pending = null
        val now = sink.elapsedMs()
        val id = sink.nextId()
        sink.returned(
            tileId,
            ReturnEntry(
                id,
                0,
                waiting.kind,
                if (reconnecting != null) "reconnected" else "revalidated",
                now - waiting.startedAt,
                waiting.pausedMs,
                lastReseedBytes,
            ),
        )
        // Only a tile on screen draws; a fullscreen neighbour stays dormant until a swipe.
        synchronized(this) {
            awaitingFrame = now.takeIf { presented && !neighbourOnly }
            awaitingId = id
        }
    }

    override fun disconnected(reason: CloseReason) {
        breadcrumbs?.record(
            BreadcrumbCode.TILE_DISCONNECTED,
            arg0 = reason.ordinal,
            entityId = breadcrumbEntityId,
        )
    }

    override fun closed() {
        if (isClosed) return
        breadcrumbs?.record(BreadcrumbCode.TILE_CLOSE, entityId = breadcrumbEntityId)
        val now = sink.elapsedMs()
        millis.addAndGet(visibility.ordinal, now - since)
        since = now
        isClosed = true
    }

    /** The desktop drew a frame at [drawnAt] that showed a terminal's new screen; any thread. */
    fun frameDrawn(drawnAt: Long) {
        synchronized(this) {
            val live = awaitingFrame ?: return
            if (drawnAt < live) return
            awaitingFrame = null
            sink.firstFrame(awaitingId, drawnAt - live)
        }
    }

    private fun classify(now: Long) {
        if (isClosed) return
        val next =
            when {
                !foreground -> VisibilityClass.BACKGROUND
                !wanted -> VisibilityClass.PAUSED
                !presented -> VisibilityClass.GRACE
                neighbourOnly -> VisibilityClass.NEIGHBOUR
                reduced -> VisibilityClass.REDUCED
                partial -> VisibilityClass.PARTIAL
                else -> VisibilityClass.VISIBLE
            }
        if (next == visibility) return
        millis.addAndGet(visibility.ordinal, now - since)
        since = now
        visibility = next
    }

    /** Milliseconds per class including the current, unfinished stretch. */
    fun millisNow(now: Long): LongArray =
        LongArray(VisibilityClass.entries.size) { index ->
            millis.get(index) + if (index == visibility.ordinal && !isClosed) now - since else 0
        }

    companion object {
        /**
         * A shorter gap in presentation is a handoff rather than the user leaving and coming back.
         */
        const val HANDOFF_MS = 50L
    }
}

/**
 * Frames, idle time and the display rate while the app is open (docs/energy.md, "Idle rendering").
 * Frames arrive on the desktop's render thread, rate changes on the main thread and activity from
 * any thread, output's from the FFI thread, so every update holds one small lock.
 */
class FrameRecorder(
    private val clock: EnergyClock,
    /** Cursor blink ticks. */
    private val blinks: LongSupplier,
    /** Desktops holding the 120 Hz request; main thread. */
    private val boosted: IntSupplier,
    /** Screen snapshots built by shown terminals; main thread. */
    private val snapshots: LongSupplier = LongSupplier { 0 },
    /**
     * The tiles, as a list no one changes (read by index on the render thread, allocating nothing).
     */
    private val tiles: () -> List<TileRecorder>,
) {
    val frames = AtomicLong()
    val idleFrames = AtomicLong()
    val idleNoDamage = AtomicLong()
    val idleBlinks = AtomicLong()
    /** Idle frames that repainted something no blink explains. */
    val idleOther = AtomicLong()
    val raisedIdleMs = AtomicLong()
    val requestIdleMs = AtomicLong()
    /** Foreground time with the battery saver's output frame cap on. */
    val outputCapMs = AtomicLong()
    /** Screen snapshots shown terminals had built by the latest settle or foreground change. */
    val snapshotsBuilt = AtomicLong()
    /** Pixels the desktop's frames repainted. */
    val repaintedPixels = AtomicLong()
    @Volatile
    var maxRate = 0f
        private set

    private val lock = Any()
    private var lastActivity = Long.MIN_VALUE / 2
    private var lastBlinks = 0L
    /**
     * Desktops holding the 120 Hz request, sampled on the main thread for accounting from any
     * thread.
     */
    private var boostedNow = 0
    private var rate = 60f
    private var checkpoint = clock.elapsedMs()
    private var foreground = false
    private var outputCapped = false

    /** Input, touch or output: idle time up to now is banked first. */
    fun activity() =
        synchronized(lock) {
            val now = clock.elapsedMs()
            account(now)
            // Never shortens an entry's settle.
            lastActivity = maxOf(lastActivity, now)
        }

    /**
     * One call per frame the desktop drew, on its render thread, once drawn: the [pixels] it
     * repainted, and whether it showed a terminal's new screen ([content]), which a return's first
     * frame waits for. A new screen that changed nothing visible comes with no pixels: it showed,
     * with no frame drawn.
     */
    fun onDraw(pixels: Long, content: Boolean) =
        synchronized(lock) {
            val now = clock.elapsedMs()
            if (content) {
                val waiting = tiles()
                for (index in waiting.indices) waiting[index].frameDrawn(now)
            }
            if (pixels == 0L && content) return@synchronized
            account(now)
            frames.incrementAndGet()
            repaintedPixels.addAndGet(pixels)
            val blinked = blinks.asLong
            // The desktop draws a frame only to repaint what changed; a blink repaints its cursor's
            // row.
            if (now - lastActivity >= IDLE_AFTER_MS) {
                idleFrames.incrementAndGet()
                when {
                    pixels == 0L -> idleNoDamage.incrementAndGet()
                    blinked > lastBlinks -> idleBlinks.incrementAndGet()
                    else -> idleOther.incrementAndGet()
                }
            }
            lastBlinks = blinked
        }

    /**
     * Window focus moved (entering, leaving, the shade, a dialog): the transition's frames settle
     * like an entry; an unfocused window that keeps redrawing is still idle.
     */
    fun focus(focused: Boolean) =
        synchronized(lock) {
            val now = clock.elapsedMs()
            boostedNow = boosted.asInt
            account(now)
            lastActivity = maxOf(lastActivity, now + ENTRY_SETTLE_MS)
        }

    /**
     * A desktop started or stopped holding the 120 Hz request: bank the time under the old count.
     */
    fun boostChanged() =
        synchronized(lock) {
            account(clock.elapsedMs())
            boostedNow = boosted.asInt
        }

    /** The output frame cap was turned on or off: bank the time under the old setting. */
    fun outputCap(capped: Boolean) =
        synchronized(lock) {
            account(clock.elapsedMs())
            outputCapped = capped
        }

    /** The display refresh rate the desktop last observed, or null before it has. */
    val displayRateNow: Float?
        get() = synchronized(lock) { observedRate }

    private var observedRate: Float? = null

    fun displayRate(rate: Float) =
        synchronized(lock) {
            boostedNow = boosted.asInt
            account(clock.elapsedMs())
            this.rate = rate
            observedRate = rate
            if (rate > maxRate) maxRate = rate
        }

    /** The app came or went: coming back is activity (its entry frames are not idle). */
    fun foreground(foreground: Boolean) =
        synchronized(lock) {
            val now = clock.elapsedMs()
            boostedNow = boosted.asInt
            snapshotsBuilt.set(snapshots.asLong)
            account(now)
            this.foreground = foreground
            if (foreground) lastActivity = maxOf(lastActivity, now + ENTRY_SETTLE_MS)
        }

    /** Bank idle time up to now and sample the snapshots built (before a readout; main thread). */
    fun settle() =
        synchronized(lock) {
            boostedNow = boosted.asInt
            snapshotsBuilt.set(snapshots.asLong)
            account(clock.elapsedMs())
        }

    /**
     * Bank idle time up to now safely from any thread without touching main-thread render state.
     */
    fun settleIdle() = synchronized(lock) { account(clock.elapsedMs()) }

    private fun account(now: Long) {
        if (foreground && outputCapped) outputCapMs.addAndGet((now - checkpoint).coerceAtLeast(0))
        val idle = (now - maxOf(checkpoint, lastActivity + IDLE_AFTER_MS)).coerceAtLeast(0)
        if (foreground && idle > 0) {
            if (rate > RAISED_RATE) raisedIdleMs.addAndGet(idle)
            if (boostedNow > 0) requestIdleMs.addAndGet(idle)
        }
        checkpoint = now
    }

    companion object {
        const val IDLE_AFTER_MS = 1_000L
        /** An entry or regained focus settles (content loading, insets) before idle can begin. */
        const val ENTRY_SETTLE_MS = 2_000L
        const val RAISED_RATE = 61f
    }
}
