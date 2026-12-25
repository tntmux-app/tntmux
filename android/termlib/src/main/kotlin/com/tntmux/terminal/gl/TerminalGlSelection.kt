package com.tntmux.terminal.gl

import android.os.SystemClock
import androidx.compose.runtime.snapshotFlow
import com.tntmux.terminal.api.SelectedRows
import com.tntmux.terminal.api.TerminalSelectedRows
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.merge
import org.connectbot.terminal.SelectionController
import org.connectbot.terminal.SelectionManager
import org.connectbot.terminal.SelectionMode
import org.connectbot.terminal.SelectionRange
import org.connectbot.terminal.SelectionReleaseFilter
import org.connectbot.terminal.TerminalLine
import org.connectbot.terminal.TerminalSnapshot
import org.connectbot.terminal.applyHandleDrag

/**
 * A GL desktop terminal's text selection: termlib's [SelectionManager], kept on the snapshot its
 * view shows. It starts at a cell of the view (a long press's character, a double tap's word),
 * extends to another while a finger moves, has either end dragged by its handle (termlib's
 * [applyHandleDrag], which carries a handle past the other), follows its text as output arrives,
 * and gives its text. Rows are the view's, at [history]'s place in its snapshot; columns are cells.
 * It belongs to the emulator, as its history does: a new text size keeps it. Main thread.
 */
class TerminalGlSelection internal constructor(private val history: TerminalGlHistory) :
    SelectionController {
    private val manager = SelectionManager()
    private var snapshot = history.showing().first
    private var position = 0
    // The end a handle drags, once grabbed.
    private var movingStart = false
    // The ranges a finger moved it through, so that a wobble as the finger lifts can be undone.
    private var moves = SelectionReleaseFilter<SelectionRange>()

    /**
     * The snapshots its view shows, as the GL thread takes them, and its own changes from keys: the
     * arrows move it, Enter finishes it, and Esc or another key clears it. A desktop that shows the
     * selection follows this flow.
     */
    val snapshots: Flow<Any> =
        merge(
            history.snapshots,
            snapshotFlow { Triple(manager.selectionRange, manager.mode, manager.isSelecting) },
        )

    /** Whether a selection shows. */
    val active: Boolean
        get() = manager.selectionRange != null && manager.mode != SelectionMode.NONE

    /** Whether a finger still extends it (from its start). */
    val extending: Boolean
        get() = manager.isSelecting

    /** Its mode: by character, word, or line. */
    val mode: SelectionMode
        get() = manager.mode

    /**
     * The snapshot the view now shows, which the selection follows from the last it saw, and the
     * view's place in it.
     */
    private fun latest(): TerminalSnapshot {
        val (next, at) = history.showing()
        if (next !== snapshot) {
            val before = manager.selectionRange
            manager.onSnapshotChanged(snapshot, next)
            snapshot = next
            // Moved with its text (history dropping its oldest lines): what a finger moved it to
            // before is no longer it.
            if (manager.selectionRange != before) {
                moves = SelectionReleaseFilter()
                manager.selectionRange?.let { moves.record(it, SystemClock.uptimeMillis()) }
            }
        }
        position = at
        return snapshot
    }

    /**
     * For the keyboard: whether arrows, Enter and Esc are its (KeyboardHandler's
     * selectionController).
     */
    override val isSelectionActive: Boolean
        get() = manager.mode != SelectionMode.NONE

    /**
     * The keyboard's arrows: the end moves while a finger extends it, else the whole selection; by
     * logical columns.
     */
    override fun moveSelectionUp() = move(0, -1)

    override fun moveSelectionDown() = move(0, 1)

    override fun moveSelectionLeft() = move(-1, 0)

    override fun moveSelectionRight() = move(1, 0)

    private fun move(dx: Int, dy: Int) {
        val s = latest()
        if (s.rows <= 0 || s.cols <= 0) return
        val range = manager.selectionRange ?: return
        fun step(row: Int, column: Int) =
            (row + dy).coerceIn(0, s.scrollback.size + s.rows - 1) to
                (column + dx).coerceIn(0, s.cols - 1)
        val end = step(range.endRow, range.endCol)
        val start =
            if (manager.isSelecting) range.startRow to range.startCol
            else step(range.startRow, range.startCol)
        manager.restoreSelectionRange(
            SelectionRange(start.first, start.second, end.first, end.second),
        )
    }

    /**
     * Only the desktop starts a selection ([start]), where it shows it: from the keyboard's side
     * this starts none, and toggling only ends one.
     */
    override fun startSelection(mode: SelectionMode) = Unit

    override fun toggleSelection() = clear()

    override fun toggleSelectionMode() = cycleMode()

    /** A showing selection's mode; with none, nothing. */
    override fun setSelectionMode(mode: SelectionMode) {
        if (!active) return
        val s = latest()
        if (s.rows <= 0 || s.cols <= 0) return
        manager.setMode(mode, s.cols, s, position)
    }

    override fun finishSelection() = finish()

    /** Its text; the desktop showing it copies it (this keeps no clipboard) and ends it. */
    override fun copySelection(): String = text()

    override fun clearSelection() = clear()

    /** The first line of the view, counted from the oldest line of history. */
    private fun first(of: TerminalSnapshot) = (of.scrollback.size - position).coerceAtLeast(0)

    /**
     * Starts a selection at the view's [row] and [column]: the [word] there, or the character; at
     * [time] (uptime).
     */
    fun start(row: Int, column: Int, word: Boolean, time: Long = SystemClock.uptimeMillis()) {
        val s = latest()
        if (s.rows <= 0 || s.cols <= 0) return
        manager.startSelection(
            row.coerceIn(0, s.rows - 1),
            column.coerceIn(0, s.cols - 1),
            s.cols,
            if (word) SelectionMode.WORD else SelectionMode.CHARACTER,
            s,
            position,
        )
        moves = SelectionReleaseFilter()
        moved(time)
    }

    /** A finger extending it is now over the view's [row] and [column], at [time]. */
    fun extend(row: Int, column: Int, time: Long = SystemClock.uptimeMillis()) {
        val s = latest()
        if (s.rows <= 0 || s.cols <= 0) return
        manager.updateSelection(
            first(s) + row.coerceIn(0, s.rows - 1),
            column.coerceIn(0, s.cols - 1),
        )
        manager.adjustSelectionForMode(s.cols, s, position)
        moved(time)
    }

    /** Its [start] (or its end) handle is grabbed at [time]: that end moves from here. */
    fun grab(start: Boolean, time: Long = SystemClock.uptimeMillis()) {
        val range = manager.selectionRange ?: return
        val (from, to) = range.getStartPosition() to range.getEndPosition()
        manager.restoreSelectionRange(SelectionRange(from.first, from.second, to.first, to.second))
        movingStart = start
        moves = SelectionReleaseFilter()
        moved(time)
    }

    /**
     * The grabbed handle is now over the view's [row] and [column] at [time]: its end follows, past
     * the other end too.
     */
    fun drag(row: Int, column: Int, time: Long = SystemClock.uptimeMillis()) {
        val s = latest()
        if (s.rows <= 0 || s.cols <= 0) return
        val range = manager.selectionRange ?: return
        val line = manager.mode == SelectionMode.LINE
        val result =
            applyHandleDrag(
                range.startRow,
                range.startCol,
                range.endRow,
                range.endCol,
                movingStart,
                first(s) + row.coerceIn(0, s.rows - 1),
                if (line) (if (movingStart) 0 else s.cols - 1) else column.coerceIn(0, s.cols - 1),
            )
        movingStart = result.isMovingStart
        manager.updateSelectionStart(result.startRow, result.startCol)
        manager.updateSelectionEnd(result.endRow, result.endCol)
        manager.adjustSelectionForMode(s.cols, s, position)
        moved(time)
    }

    private fun moved(time: Long) {
        manager.selectionRange?.let { moves.record(it, time) }
    }

    /**
     * Its finger (extending it or on a handle) lifted at [time] after holding still. What the
     * finger moved it to in a wobble as it lifted is undone, back to no further than where output
     * last moved it with its text.
     */
    fun settle(time: Long = SystemClock.uptimeMillis()) {
        val s = latest()
        if (s.rows <= 0 || s.cols <= 0) return
        moves.resultAtRelease(time)?.let(manager::restoreSelectionRange)
        manager.adjustSelectionForMode(s.cols, s, position)
    }

    /** The finger extending it lifted. */
    fun finish() = manager.endSelection()

    fun clear() = manager.clearSelection()

    /** Everything: history and screen. */
    override fun selectAll() {
        val s = latest()
        if (s.rows <= 0 || s.cols <= 0) return
        manager.selectAll(s.rows, s.cols, s.scrollback.size)
    }

    /** What the view shows. */
    override fun selectAllVisible() {
        val s = latest()
        if (s.rows <= 0 || s.cols <= 0) return
        manager.selectAllVisible(s.rows, s.cols, first(s))
    }

    /** By character, then word, then line, then character again. */
    fun cycleMode() {
        if (!active) return
        val s = latest()
        if (s.rows <= 0 || s.cols <= 0) return
        manager.toggleMode(s.cols, s, position)
    }

    /** Its text, as termlib's [SelectionManager] copies it. */
    fun text(): String = manager.getSelectedText(latest(), position)

    /**
     * Its rows, for a program plugin's copy (docs/program-plugins.md, "Where it plugs in"): each
     * line of the screen it covers, and the cells it covers of each as [text] copies them, a line
     * mode's whole rows, else from its start on its first row to its end on its last. None while
     * none shows, or where it reaches into the history, which the program no longer shows: [text]
     * copies that.
     */
    fun selectedRows(): TerminalSelectedRows? {
        val s = latest()
        val range = manager.selectionRange?.takeIf { active } ?: return null
        val (from, to) = range.getStartPosition() to range.getEndPosition()
        if (from.first < s.scrollback.size) return null
        val lines =
            (from.first..to.first).map { s.lines.getOrNull(it - s.scrollback.size) ?: return null }
        val whole = manager.mode == SelectionMode.LINE
        val cells =
            lines.indices.map { row ->
                (if (whole || row > 0) 0 else from.second)..(if (whole || row < lines.lastIndex)
                        s.cols - 1
                    else to.second)
            }
        return SelectedRows(lines, s.cols, cells)
    }

    /**
     * Each row of the view it covers, as (row, first column, last column). A line mode's rows are
     * whole. Otherwise it runs from its start on its first row to its end on its last, and on each
     * row no further than that row's last content.
     */
    fun rows(): List<IntArray> {
        val s = latest()
        val range = manager.selectionRange ?: return emptyList()
        val (from, to) = range.getStartPosition() to range.getEndPosition()
        val first = first(s)
        val out = ArrayList<IntArray>()
        for (line in maxOf(from.first, first)..minOf(to.first, first + s.rows - 1)) {
            val text =
                if (line < s.scrollback.size) s.scrollback[line]
                else s.lines.getOrNull(line - s.scrollback.size) ?: continue
            val (start, end) =
                if (manager.mode == SelectionMode.LINE) 0 to s.cols - 1
                else
                    (if (line == from.first) from.second else 0) to
                        minOf(if (line == to.first) to.second else s.cols - 1, lastContent(text))
            if (end >= start) out += intArrayOf(line - first, start, end)
        }
        return out
    }

    /** A line's last column with content (SelectionManager's lastContentCol). */
    private fun lastContent(line: TerminalLine): Int {
        var last = line.cells.lastIndex
        while (last > 0 && (line.cells.width(last) == 0 || line.cells.blank(last))) last--
        return last
    }

    /** Where its start and end lie in the view, (row, column), or null for one outside it. */
    fun ends(): Pair<IntArray?, IntArray?> {
        val s = latest()
        val range = manager.selectionRange ?: return null to null
        val first = first(s)
        fun shown(at: Pair<Int, Int>) =
            (at.first - first).takeIf { it in 0 until s.rows }?.let { intArrayOf(it, at.second) }
        return shown(range.getStartPosition()) to shown(range.getEndPosition())
    }

    /**
     * Where its end lies, its row kept within the view so that the selection's buttons sit by it,
     * or null with none.
     */
    fun endInView(): IntArray? {
        val s = latest()
        if (s.rows <= 0) return null
        val end = manager.selectionRange?.getEndPosition() ?: return null
        return intArrayOf((end.first - first(s)).coerceIn(0, s.rows - 1), end.second)
    }
}
