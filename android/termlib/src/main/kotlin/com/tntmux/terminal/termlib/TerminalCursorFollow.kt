package com.tntmux.terminal.termlib

import android.icu.text.BreakIterator
import java.util.Locale
import org.connectbot.terminal.ShapedLine
import org.connectbot.terminal.TerminalSnapshot
import org.connectbot.terminal.cursorLeadColumn

/** Rendered cell coordinates; rows before the live screen are negative. */
data class TerminalFollowCell(val row: Int, val column: Int, val columns: Int = 1)

data class TerminalCursorContext(
    val sequence: Long,
    val cursor: TerminalFollowCell,
    val graphemes: List<List<TerminalFollowCell>>,
    val insertion: Int,
    val logicalCursor: Pair<Int, Int>,
)

/** Main-thread query over one immutable screen, independent of the GL thread's shaping cache. */
internal class TerminalCursorWords {
    private var locale: Locale? = null
    private lateinit var words: BreakIterator
    private lateinit var characters: BreakIterator

    fun read(
        snapshot: TerminalSnapshot,
        requestedLocale: Locale,
        requireVisible: Boolean = true,
        shape: (Int) -> ShapedLine?,
    ): TerminalCursorContext? {
        if (requireVisible && !snapshot.cursorVisible) return null
        if (locale != requestedLocale) {
            locale = requestedLocale
            words = BreakIterator.getWordInstance(requestedLocale)
            characters = BreakIterator.getCharacterInstance(requestedLocale)
        }
        val history = snapshot.scrollback.size
        fun line(row: Int) =
            if (row < history) snapshot.scrollback.getOrNull(row)
            else snapshot.lines.getOrNull(row - history)
        data class At(val row: Int, val col: Int)
        val row = snapshot.cursorRow + history
        val cursorLine = line(row) ?: return null
        val at = At(row, cursorLeadColumn(cursorLine, snapshot.cursorCol))
        fun previous(a: At): At? {
            if (a.col > 0) return At(a.row, cursorLeadColumn(line(a.row)!!, a.col - 1))
            val before = line(a.row - 1) ?: return null
            return if (before.softWrapped)
                At(a.row - 1, cursorLeadColumn(before, before.cells.size - 1))
            else null
        }
        fun next(a: At): At? {
            val l = line(a.row) ?: return null
            val col = a.col + l.cells.width(a.col).coerceAtLeast(1)
            return if (col < l.cells.size) At(a.row, col)
            else if (l.softWrapped && line(a.row + 1) != null) At(a.row + 1, 0) else null
        }
        fun text(a: At) =
            line(a.row)!!.cells.text(a.col, a.col + 1).replace('\u0000', ' ').ifEmpty { " " }
        // At most 2,048 code points on either side; never split a cell's combining sequence.
        val before = ArrayList<At>()
        var current = previous(at)
        var budget = 2048
        while (current != null) {
            val s = text(current)
            budget -= s.codePointCount(0, s.length)
            if (budget < 0) break
            before.add(current)
            current = previous(current)
        }
        before.reverse()
        val units = ArrayList<At>(before)
        val insertionOffset = before.sumOf { text(it).length }
        current = at
        budget = 2048
        while (current != null) {
            val s = text(current)
            budget -= s.codePointCount(0, s.length)
            if (budget < 0) break
            units.add(current)
            current = next(current)
        }
        val offsets = IntArray(units.size + 1)
        val content = buildString {
            units.forEachIndexed { i, a ->
                append(text(a))
                offsets[i + 1] = length
            }
        }
        val cache = HashMap<Int, ShapedLine?>()
        fun cell(a: At): TerminalFollowCell {
            val screenRow = a.row - history
            val visual =
                if (screenRow >= 0)
                    run {
                            if (!cache.containsKey(screenRow)) cache[screenRow] = shape(screenRow)
                            cache[screenRow]
                        }
                        ?.visualColumn(a.col) ?: a.col
                else a.col
            return TerminalFollowCell(
                screenRow,
                visual,
                line(a.row)!!.cells.width(a.col).coerceAtLeast(1),
            )
        }
        val cursor = cell(at)
        if (content.isEmpty())
            return TerminalCursorContext(
                snapshot.sequenceNumber,
                cursor,
                emptyList(),
                0,
                snapshot.cursorRow to snapshot.cursorCol,
            )
        words.setText(content)
        var start = words.first()
        var end = words.next()
        var chosen: IntRange? = null
        while (end != BreakIterator.DONE) {
            if (
                words.ruleStatus >= BreakIterator.WORD_NUMBER &&
                    start <= insertionOffset &&
                    insertionOffset <= end
            ) {
                chosen = start until end
                break // preceding word wins at an exact boundary
            }
            start = end
            end = words.next()
        }
        val range =
            chosen
                ?: return TerminalCursorContext(
                    snapshot.sequenceNumber,
                    cursor,
                    emptyList(),
                    0,
                    snapshot.cursorRow to snapshot.cursorCol,
                )
        characters.setText(content)
        val groups = ArrayList<List<TerminalFollowCell>>()
        var insertion = 0
        start = range.first
        var unitIndex = offsets.indexOfLast { it <= start }.coerceAtMost(units.lastIndex)
        while (start <= range.last) {
            end = characters.following(start)
            if (end == BreakIterator.DONE) break
            while (unitIndex < units.size && offsets[unitIndex + 1] <= start) unitIndex++
            var last = unitIndex
            val cells = ArrayList<TerminalFollowCell>()
            while (last < units.size && offsets[last] < end) {
                cells.add(cell(units[last]))
                last++
            }
            if (end <= insertionOffset) insertion++
            groups.add(cells)
            start = end
        }
        return TerminalCursorContext(
            snapshot.sequenceNumber,
            cursor,
            groups,
            insertion,
            snapshot.cursorRow to snapshot.cursorCol,
        )
    }
}
