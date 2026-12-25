package com.tntmux.terminal.gl

import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshots.Snapshot
import com.tntmux.terminal.termlib.layoutIfShaped
import com.tntmux.terminal.termlib.paragraphRange
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.connectbot.terminal.ScrollController
import org.connectbot.terminal.SemanticType
import org.connectbot.terminal.ShapedLine
import org.connectbot.terminal.TerminalLine
import org.connectbot.terminal.TerminalScreenState
import org.connectbot.terminal.TerminalSnapshot
import org.connectbot.terminal.TerminalTextPaint

/**
 * A GL terminal's history (docs/rendering.md, "Scrolling by moving pixels"): where its view sits in
 * it, and the rows to draw there. The view stays on its line as output arrives, or on the nearest
 * line left once that line is evicted, as [TerminalScreenState.updateSnapshot] keeps it. History
 * lines keep their cells, so a one-line scroll moves the tile's slots and builds only the row it
 * exposes.
 *
 * It belongs to the terminal, not to a GL slot, so the view stays put when a new text size replaces
 * the slot. The GL thread [update]s it with each snapshot and draws [lines]; the app moves the view
 * through [controller] (whole lines: its two-finger scroll and history controls), and [onMoved]
 * then asks the slot's renderer for a frame. Output writes no Compose state unless it moves a view
 * sitting back in history, so output frames stay off the main thread.
 */
internal class TerminalGlHistory(initial: TerminalSnapshot) {
    // Not named for the parameter: the controller's getters would read the first snapshot forever.
    private var snapshot = initial
    private var position = 0

    // The position for the app's composition (its history notice), written only when it changes.
    private val shown = mutableIntStateOf(0)

    // The snapshot it shows, once the GL thread has it.
    private val showingSnapshot = MutableStateFlow(initial)

    /**
     * Each snapshot the view shows, as the GL thread takes it: what the app draws over it follows
     * these.
     */
    val snapshots: StateFlow<TerminalSnapshot>
        get() = showingSnapshot

    /** The current slot's renderer's request for a frame. Main thread. */
    @Volatile var onMoved: (() -> Unit)? = null

    /** How far back the last [lines] sat. The cursor shows only at 0. */
    var scrolledBack = 0
        private set

    /** Whether the view is on the live screen, where the cursor can show. */
    val live: Boolean
        get() = synchronized(this) { position == 0 }

    /** A new snapshot, keeping a view back in history on the line it shows. GL thread. */
    fun update(next: TerminalSnapshot) =
        synchronized(this) {
            val history = snapshot.scrollback
            val anchor =
                if (position in 1..history.size) history[history.size - position].lastModified
                else null
            snapshot = next
            if (anchor != null && history !== next.scrollback) {
                // TerminalScreenState.updateSnapshot's rule: retained lines keep lastModified.
                val size = next.scrollback.size
                val index = next.scrollback.indexOfFirst { it.lastModified == anchor }
                position =
                    when {
                        index >= 0 -> size - index
                        // A taller screen takes the newest history back: a popped line moves toward
                        // live.
                        size < history.size -> (position + size - history.size).coerceIn(0, size)
                        else -> size
                    }
                publish()
            } else if (position > next.scrollback.size) {
                position = next.scrollback.size
                publish()
            }
            showingSnapshot.value = next
        }

    /**
     * The snapshot the view shows and its place in it, read together (a selection maps the view's
     * rows by them).
     */
    internal fun showing(): Pair<TerminalSnapshot, Int> =
        synchronized(this) { snapshot to position }

    /** The view as it stands, read in one step: its rows and how they shape. GL thread. */
    fun view(): TerminalGlView =
        synchronized(this) {
            scrolledBack = position
            TerminalGlView(snapshot, position, rows(snapshot, position))
        }

    /** The rows a view [position] lines back in [snapshot]'s history shows. */
    internal fun rows(snapshot: TerminalSnapshot, position: Int): List<TerminalLine> {
        if (position == 0) return snapshot.lines
        val history = snapshot.scrollback
        val total = history.size + snapshot.rows
        return List(snapshot.rows) { row ->
            // TerminalScreenState.getVisibleLine's rows.
            val index = (history.size - position + row).coerceIn(0, total - 1)
            if (index < history.size) history[index]
            else
                snapshot.lines.getOrElse(index - history.size) {
                    TerminalLine.empty(
                        it,
                        snapshot.cols,
                        androidx.compose.ui.graphics.Color.White,
                        androidx.compose.ui.graphics.Color.Black,
                    )
                }
        }
    }

    /**
     * Moves the view to [to] (from the position and the history's size) in one step; true when it
     * moved.
     */
    private fun move(to: (position: Int, size: Int) -> Int): Boolean {
        val moved =
            synchronized(this) {
                val size = snapshot.scrollback.size
                val next = to(position, size).coerceIn(0, size)
                if (next == position) return@synchronized false
                position = next
                publish()
                true
            }
        if (moved) onMoved?.invoke()
        return moved
    }

    private fun publish() {
        if (shown.intValue != position) shown.intValue = position
    }

    /** The view's place in history, for the app, as a termlib [ScrollController]. */
    val controller: ScrollController =
        object : ScrollController {
            override val scrollbackPosition: Int
                get() = shown.intValue

            override val maxScrollback: Int
                get() = synchronized(this@TerminalGlHistory) { snapshot.scrollback.size }

            override fun scrollToBottom() {
                move { _, _ -> 0 }
            }

            override fun scrollToTop() {
                move { _, size -> size }
            }

            override fun scrollBy(lines: Int) {
                move { position, _ -> position + lines }
            }
        }
}

/** [snapshot]'s line at [index]: its history's, then its screen's. */
internal fun TerminalSnapshot.lineAt(index: Int): TerminalLine =
    if (index < scrollback.size) scrollback[index] else lines[index - scrollback.size]

/**
 * Where the line stamped [stamp] (its lastModified, as AccessibilityOverlay keyed its lines) lies
 * in [snapshot]'s history and screen, nearest the view's [row] with the view [position] lines back:
 * null once it is gone.
 */
internal fun terminalLine(snapshot: TerminalSnapshot, position: Int, row: Int, stamp: Long): Int? {
    val near = snapshot.scrollback.size - position + row
    return (0 until snapshot.scrollback.size + snapshot.lines.size)
        .filter { snapshot.lineAt(it).lastModified == stamp }
        .minByOrNull { abs(it - near) }
}

/**
 * Where a view [position] lines back in [snapshot]'s history finds the next ([forward]) or previous
 * line from the line at [from] (in its history then screen) holding a segment of [type]
 * (AccessibilityOverlay's jumps): the position that shows it (the same one when it shows already,
 * else the one with it at the top, as far as the history goes) and its row there; null with none.
 */
internal fun terminalJump(
    snapshot: TerminalSnapshot,
    position: Int,
    from: Int,
    forward: Boolean,
    type: SemanticType,
): Pair<Int, Int>? {
    val history = snapshot.scrollback.size
    val top = history - position
    val range = if (forward) from + 1 until history + snapshot.lines.size else from - 1 downTo 0
    val found =
        range.firstOrNull { snapshot.lineAt(it).getSegmentsOfType(type).isNotEmpty() }
            ?: return null
    if (found - top in 0 until snapshot.rows) return position to found - top
    val next = (history - found).coerceIn(0, history)
    return next to found - (history - next)
}

/**
 * A GL terminal's view of its [snapshot], [position] lines back in history, and the [lines] it
 * draws.
 */
internal class TerminalGlView(
    val snapshot: TerminalSnapshot,
    val position: Int,
    val lines: List<TerminalLine>,
)

/**
 * Shapes a GL terminal's rows whose paragraphs need complex-script shaping or right-to-left order.
 * It lays out each such paragraph whole, with [layoutIfShaped] and [paint] at the layout size. GL
 * thread.
 *
 * A paragraph keeps its layouts while its lines (their cells, by identity, and wraps) stay the
 * same, so its rows keep their slots and atlas entries: the shaping engine itself starts afresh
 * whenever any line changes. A paragraph it hasn't laid out is shaped in a snapshot of its own,
 * never applied, as the engine reads a [TerminalScreenState]: shaping writes no Compose state. The
 * engine keeps that state afterwards, so its paint must only ever shape through here.
 */
internal class TerminalGlShaper(private val paint: TerminalTextPaint) {
    private var cellWidth = Float.NaN
    private var held = HashMap<TerminalGlParagraph, Array<ShapedLine?>>()

    /** Each of [view]'s rows' layouts at [cellWidth], or null for a row that needs none. */
    fun layouts(view: TerminalGlView, cellWidth: Float): (Int) -> ShapedLine? {
        // Below API 31 nothing is shaped (TerminalTextPaint.layout).
        if (android.os.Build.VERSION.SDK_INT < 31) return { null }
        if (cellWidth != this.cellWidth) {
            held.clear()
            this.cellWidth = cellWidth
        }
        val snapshot = view.snapshot
        val scrollback = snapshot.scrollback
        fun line(index: Int): TerminalLine? =
            if (index < scrollback.size) scrollback[index]
            else snapshot.lines.getOrNull(index - scrollback.size)
        var layouts: Array<ShapedLine?>? = null
        var next: HashMap<TerminalGlParagraph, Array<ShapedLine?>>? = null
        var missing: MutableList<Int>? = null
        val top = scrollback.size - view.position
        var row = 0
        while (row < view.lines.size) {
            // The common case, with nothing to allocate: an unwrapped line that needs no shaping.
            val shown = view.lines[row]
            if (
                !shown.softWrapped &&
                    (row == 0 && top == 0 || line(top + row - 1)?.softWrapped != true) &&
                    !shown.cells.needsShaping()
            ) {
                row++
                continue
            }
            val range = paragraphRange(snapshot, view.position, row)
            if (range == null) {
                // Past the paragraph cap (laid out in LTR order): skip the rest of it.
                row++
                while (row < view.lines.size && view.lines[row - 1].softWrapped) row++
                continue
            }
            // The rest of a paragraph's rows on screen are this one's too.
            val visibleLast = minOf(range.last - top, view.lines.size - 1)
            var needed = false
            for (index in range.first..range.last) if (line(index)?.cells?.needsShaping() == true)
                needed = true
            if (!needed) {
                row = visibleLast + 1
                continue
            }
            val key = TerminalGlParagraph(range.map { line(it)!! })
            val paragraph =
                (next ?: HashMap<TerminalGlParagraph, Array<ShapedLine?>>().also { next = it })
                    .getOrPut(key) {
                        held[key] ?: arrayOfNulls(range.last - range.first + 1)
                    }
            val out = layouts ?: arrayOfNulls<ShapedLine>(view.lines.size).also { layouts = it }
            for (shown in row..visibleLast) {
                out[shown] = paragraph[top + shown - range.first]
                if (out[shown] == null)
                    (missing ?: ArrayList<Int>().also { missing = it }).add(shown)
            }
            row = visibleLast + 1
        }
        val out = layouts
        val shaped = next
        if (out == null || shaped == null) {
            if (held.isNotEmpty()) held = HashMap()
            return { null }
        }
        missing?.let { rows -> shape(view, rows, out, shaped) }
        held = shaped
        return { out.getOrNull(it) }
    }

    /**
     * Lays out [rows] of [view] into [out] and their paragraphs' layouts, in a snapshot never
     * applied.
     */
    private fun shape(
        view: TerminalGlView,
        rows: List<Int>,
        out: Array<ShapedLine?>,
        paragraphs: Map<TerminalGlParagraph, Array<ShapedLine?>>,
    ) {
        val scratch = Snapshot.takeMutableSnapshot()
        try {
            scratch.enter {
                val state = TerminalScreenState(view.snapshot)
                if (view.position > 0) state.scrollBy(view.position)
                for (row in rows) out[row] = paint.layoutIfShaped(state, row, cellWidth)
            }
        } finally {
            scratch.dispose()
        }
        // Hold each layout under its paragraph, for the frames that show it unchanged.
        val snapshot = view.snapshot
        val top = snapshot.scrollback.size - view.position
        for (row in rows) {
            val range = paragraphRange(snapshot, view.position, row) ?: continue
            val scrollback = snapshot.scrollback
            val key =
                TerminalGlParagraph(
                    range.map {
                        if (it < scrollback.size) scrollback[it]
                        else snapshot.lines[it - scrollback.size]
                    },
                )
            paragraphs[key]?.set(top + row - range.first, out[row])
        }
    }
}

/** A paragraph's lines, equal while each line has the same cells (by identity) and wrap. */
internal class TerminalGlParagraph(lines: List<TerminalLine>) {
    private val cells = Array(lines.size) { lines[it].cells }
    private val wrapped = BooleanArray(lines.size) { lines[it].softWrapped }
    private val hash =
        cells.fold(wrapped.contentHashCode()) { hash, cells ->
            hash * 31 + System.identityHashCode(cells)
        }

    override fun equals(other: Any?): Boolean =
        other is TerminalGlParagraph &&
            other.hash == hash &&
            other.cells.size == cells.size &&
            cells.indices.all { other.cells[it] === cells[it] } &&
            other.wrapped.contentEquals(wrapped)

    override fun hashCode(): Int = hash
}
