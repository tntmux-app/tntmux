package com.tntmux.terminal.termlib

import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.roundToLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import org.connectbot.terminal.ShapedLine
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorImpl
import org.connectbot.terminal.TerminalLine
import org.connectbot.terminal.TerminalScreenState
import org.connectbot.terminal.TerminalSnapshot
import org.connectbot.terminal.TerminalTextPaint

/**
 * Fixed labels safe for a support report. Driver messages and upstream exceptions stay in logcat.
 */
enum class TerminalWarning(val label: String) {
    EGL_DISPLAY("renderer.no_egl_display"),
    EGL_CONFIG("renderer.no_gles_config"),
    EGL_CONTEXT_OR_SURFACE("renderer.no_gles_context_or_surface"),
    SURFACE_REDRAW("renderer.surface_redraw_failed"),
    SHADER_COMPILE("renderer.shader_compile_failed"),
    PROGRAM_LINK("renderer.program_link_failed"),
    TERMLIB_WARNING("termlib.warning"),
    TERMLIB_ERROR("termlib.error"),
}

/** Known upstream logger names. Unknown logger names are kept out of support reports. */
enum class TerminalLogSource(val label: String) {
    INLINE_IMAGE_PROTOCOL("InlineImageProtocol"),
    INLINE_IMAGE_STORE("InlineImageStore"),
    TERMINAL_EMULATOR("TerminalEmulator");

    companion object {
        internal fun fromLoggerName(name: String): TerminalLogSource? =
            when (name) {
                "org.connectbot.terminal.InlineImageProtocol" -> INLINE_IMAGE_PROTOCOL
                "org.connectbot.terminal.InlineImageStore" -> INLINE_IMAGE_STORE
                "org.connectbot.terminal.TerminalEmulator" -> TERMINAL_EMULATOR
                else -> null
            }
    }
}

/** Fixed action codes for [TerminalBreadcrumb.IME_SOFT_KEYBOARD]. */
const val SOFT_KEYBOARD_TEARDOWN = 0
const val SOFT_KEYBOARD_SHOW = 1
const val SOFT_KEYBOARD_HIDE = 2

/**
 * Fixed state-transition edge codes reported by the GL surface, IME, and desktop selection.
 * [SELECTION_COPY] and [SELECTION_SHARE] pass raw character counts in `arg0`, which the diagnostics
 * sink collapses into coarse length buckets before storage.
 */
enum class TerminalBreadcrumb {
    IME_VISIBLE,
    IME_SUGGESTIONS,
    IME_END_COMPOSITION,
    IME_EDITOR_MODE,
    IME_SOFT_KEYBOARD,
    WINDOW_FOCUS,
    SURFACE_CREATED,
    SURFACE_DESTROYED,
    PRESENTATION_SUSPENDED,
    PRESENTATION_RESUMED,
    SELECTION_START,
    SELECTION_CLEAR,
    SELECTION_COPY,
    SELECTION_PASTE,
    SELECTION_SHARE,
}

fun interface TerminalBreadcrumbSink {
    fun record(event: TerminalBreadcrumb, arg0: Int, arg1: Int, entityId: String?)
}

fun interface TerminalDiagnosticLogger {
    fun warn(warning: TerminalWarning, source: TerminalLogSource?)
}

/**
 * The app installs its warning logger and breadcrumb sink when it builds its graph. The engine runs
 * without either.
 */
object TerminalDiagnostics {
    @Volatile var logger: TerminalDiagnosticLogger? = null
    @Volatile private var breadcrumbs: TerminalBreadcrumbSink? = null

    fun setBreadcrumbs(sink: TerminalBreadcrumbSink?) {
        breadcrumbs = sink
    }

    internal fun warn(warning: TerminalWarning, source: TerminalLogSource? = null) {
        logger?.warn(warning, source)
    }

    /** Records a state-transition edge without allocating on the hot path. */
    fun breadcrumb(
        event: TerminalBreadcrumb,
        arg0: Int = 0,
        arg1: Int = 0,
        entityId: String? = null,
    ) {
        breadcrumbs?.record(event, arg0, arg1, entityId)
    }
}

/** Damage-driven publication follows this display's rate, up to the app's 120 Hz target. */
fun terminalSnapshotIntervalNanos(refreshRate: Float): Long =
    (1_000_000_000.0 /
            (if (refreshRate.isFinite() && refreshRate > 0f) refreshRate.coerceAtMost(120f)
            else 60f))
        .roundToLong()
        .coerceAtLeast(8_333_333L)

/** Parsing continues while hidden; immutable display snapshots wait until presentation returns. */
fun TerminalEmulator.setPresentationActive(active: Boolean) {
    (this as? TerminalEmulatorImpl)?.setDisplayActive(active)
}

/**
 * Read-only render work of every shown terminal, for the app's energy readout: monotonic totals
 * that survive a terminal leaving its desktop. Snapshots are sampled on the main thread, allocating
 * nothing; blinks and [frameListener] belong to no thread.
 */
object TerminalRenderTotals {
    private val terminals = ArrayList<TerminalEmulatorImpl>()
    private val seen = ArrayList<LongArray>()
    private var snapshots = 0L
    private val blinks = java.util.concurrent.atomic.AtomicLong()

    /** Called with each display refresh rate a desktop observes. */
    @JvmStatic var displayRateListener: ((Float) -> Unit)? = null

    /**
     * Called on a desktop's render thread once it has drawn each frame, with the pixels it
     * repainted and whether it drew a terminal's new screen; and with 0 pixels when a new screen
     * changed nothing visible, so showed without a frame.
     */
    @Volatile @JvmStatic var frameListener: ((Long, Boolean) -> Unit)? = null

    /** Cursor blink ticks so far. */
    fun cursorBlinks(): Long = blinks.get()

    internal fun blinked() {
        blinks.incrementAndGet()
    }

    /**
     * Screen snapshots built so far by shown terminals, through each one's latest drawn. Main
     * thread.
     */
    fun snapshotsBuilt(): Long {
        sample()
        return snapshots
    }

    private fun sample() {
        for (index in terminals.indices) fold(terminals[index], seen[index])
    }

    private fun fold(terminal: TerminalEmulatorImpl, seen: LongArray) {
        // Snapshot sequence numbers count every build; a frame draws the newest.
        val built = terminal.drawnSnapshotSequence.get()
        snapshots += (built - seen[0]).coerceAtLeast(0)
        seen[0] = built
    }

    internal fun composed(terminal: TerminalEmulatorImpl) {
        disposed(terminal)
        terminals += terminal
        seen += longArrayOf(terminal.drawnSnapshotSequence.get())
    }

    internal fun disposed(terminal: TerminalEmulatorImpl) {
        val index = terminals.indexOf(terminal)
        if (index < 0) return
        fold(terminal, seen[index])
        terminals.removeAt(index)
        seen.removeAt(index)
    }
}

/**
 * A desktop's request for 120 Hz, held only while the user interacts and for [HOLD_MS] after the
 * last interaction; output alone runs at the system's default rate. Touch, scroll, fling, pinch,
 * hardware keys and IME input mark every attached desktop's boost; holding a finger still sends no
 * events, so the request lapses until it moves. Main thread only.
 */
class TerminalFrameRateBoost internal constructor() {
    /**
     * Bumped by every mark; read only by this boost's [expire]. A plain flow, not snapshot state,
     * so a mark reaches the expiry at once.
     */
    private val marks = MutableStateFlow(0)

    /** Its desktop currently holds the 120 Hz request. */
    var boosted by mutableStateOf(false)
        private set

    /**
     * Told at once when [boosted] changes (a GL desktop's surface asking the display for the rate).
     * Main thread.
     */
    internal var onChanged: ((Boolean) -> Unit)? = null

    private fun mark() {
        // Held before the mark reaches expire(): an immediate dispatcher runs its collector inside
        // the increment, and it
        // must see the hold to start its timer.
        if (!boosted) {
            boosted = true
            onChanged?.invoke(true)
            changed(+1)
        }
        marks.value++
    }

    /**
     * While its desktop is attached: each mark restarts the hold, and a hold that runs out drops
     * the request. One collector per boost, so a mark can never land between a drop and a relaunch
     * and leave it held.
     */
    internal suspend fun expire() {
        marks.collectLatest { seen ->
            if (boosted) {
                delay(HOLD_MS)
                // A mark whose restart is still queued keeps the request.
                if (marks.value == seen) {
                    boosted = false
                    onChanged?.invoke(false)
                    changed(-1)
                }
            }
        }
    }

    companion object {
        const val HOLD_MS = 1_000L
        private val composed = ArrayList<TerminalFrameRateBoost>()
        private var held = 0

        /** Called when a desktop starts or stops holding the 120 Hz request. */
        @JvmStatic var listener: (() -> Unit)? = null

        /** Desktops that hold the 120 Hz request now. */
        val boostedTerminals: Int
            get() = held

        /** The user interacted; ignored off the main thread. */
        @JvmStatic
        fun markInteraction() {
            if (Looper.myLooper() != Looper.getMainLooper()) return
            for (index in composed.indices) composed[index].mark()
        }

        private fun changed(delta: Int) {
            held += delta
            listener?.invoke()
        }

        internal fun composed(boost: TerminalFrameRateBoost) {
            composed += boost
        }

        internal fun disposed(boost: TerminalFrameRateBoost) {
            composed -= boost
            if (boost.boosted) {
                boost.boosted = false
                boost.onChanged?.invoke(false)
                changed(-1)
            }
        }
    }
}

/** Publishes snapshots at [rate]: the display's own pace, or below [display] on the shared beat. */
internal fun TerminalEmulatorImpl.publishAt(rate: Float, display: Float) =
    setSnapshotInterval(
        terminalSnapshotIntervalNanos(rate),
        beatMilliFps = if (rate < display) (rate * 1000).roundToLong() else 0,
    )

/** As [TerminalScreenState.visibleLineIndex], from plain values. */
private fun visibleLineIndex(snapshot: TerminalSnapshot, scroll: Int, row: Int): Int =
    (snapshot.scrollback.size - scroll + row).coerceIn(
        0,
        snapshot.scrollback.size + snapshot.rows - 1,
    )

/** As TerminalShaping bounds a paragraph; a longer one is laid out in explicit LTR order. */
private const val SHAPED_PARAGRAPH_ROWS = 500

/**
 * The lines of [row]'s wrapped paragraph when any of them needs complex-script shaping, else null:
 * only then can another row change this row's layout. It walks the paragraph as
 * TerminalShaping.layout does, reading the snapshot once and allocating only for a paragraph that
 * needs shaping.
 */
internal fun TerminalScreenState.shapedParagraph(row: Int): List<TerminalLine>? =
    shapedParagraph(snapshot, scrollbackPosition, row)

internal fun shapedParagraph(
    snapshot: TerminalSnapshot,
    scroll: Int,
    row: Int,
): List<TerminalLine>? {
    val range = paragraphRange(snapshot, scroll, row) ?: return null
    val scrollback = snapshot.scrollback
    fun line(index: Int): TerminalLine? =
        if (index < scrollback.size) scrollback[index]
        else snapshot.lines.getOrNull(index - scrollback.size)
    if (range.first == range.last)
        return line(range.first)?.takeIf { it.cells.needsShaping() }?.let(::listOf)
    if (range.none { line(it)?.cells?.needsShaping() == true }) return null
    return range.mapNotNull(::line)
}

/**
 * [row]'s wrapped paragraph as absolute line indices (history first), walked as
 * TerminalShaping.layout walks it; null for a row outside the lines, or a paragraph past the cap,
 * laid out in LTR order.
 */
internal fun paragraphRange(snapshot: TerminalSnapshot, scroll: Int, row: Int): IntRange? {
    val scrollback = snapshot.scrollback
    val screen = snapshot.lines
    val total = scrollback.size + snapshot.rows
    fun line(index: Int): TerminalLine? =
        if (index < scrollback.size) scrollback[index]
        else screen.getOrNull(index - scrollback.size)
    fun wrapped(index: Int) = line(index)?.softWrapped == true
    val absolute = visibleLineIndex(snapshot, scroll, row)
    if (absolute !in 0 until total) return null
    // The common case: an unwrapped line is its own paragraph.
    if (!wrapped(absolute) && (absolute == 0 || !wrapped(absolute - 1)))
        return if (line(absolute) == null) null else absolute..absolute
    var first = absolute
    while (first > 0 && wrapped(first - 1) && absolute - first < SHAPED_PARAGRAPH_ROWS) first--
    var last = absolute
    while (last + 1 < total && wrapped(last) && last - first + 1 < SHAPED_PARAGRAPH_ROWS) last++
    if ((first > 0 && wrapped(first - 1)) || (last + 1 < total && wrapped(last))) return null
    return first..last
}

/**
 * [row]'s shaped layout, without touching the shaping engine (which re-reads the whole scrollback
 * on each new snapshot) when its paragraph has no complex script. Like the engine it observes no
 * state: a row's layer depends on its inputs only.
 */
internal fun TerminalTextPaint.layoutIfShaped(
    state: TerminalScreenState,
    row: Int,
    cellWidth: Float,
): ShapedLine? =
    androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
        if (android.os.Build.VERSION.SDK_INT < 31 || state.shapedParagraph(row) == null) null
        else layout(state, row, cellWidth)
    }
