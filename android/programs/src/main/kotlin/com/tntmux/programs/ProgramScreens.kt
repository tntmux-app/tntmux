package com.tntmux.programs

import com.tntmux.terminal.api.ProgramInput
import com.tntmux.terminal.api.TerminalRows
import com.tntmux.terminal.api.TerminalScreenView
import com.tntmux.terminal.api.TerminalSelectedRows

/*
 * The screen readers that two or more plugins share.
 */

/**
 * How a program wraps its input into the rows of its box. Each plugin's wrap models its program's
 * own algorithm, and the recordings of the real program check the model.
 */
fun interface InputWrap {
    /**
     * Returns the rows that [line] is drawn in, [width] cells wide, as the range of [line] that
     * each row shows. `cells[at]` is the number of cells that the character at `at` takes: 2 for a
     * wide character, and 0 for the second char of a surrogate pair or a mark that shares a cell.
     */
    fun rows(line: String, width: Int, cells: IntArray): List<IntRange>
}

/**
 * Marks [wrap] as the wrap of a program that places a word longer than a row by the word's whole
 * length. Claude Code and Copilot CLI, for example, start such a word on a row of its own where
 * that takes fewer rows. [BoxReader] then keeps the place where such a word starts open until the
 * word ends, unless the word starts a line. A reader finds this marker only on the wrap it's given,
 * not on a wrap that another one delegates to.
 */
class WholeWords(wrap: InputWrap) : InputWrap by wrap

/**
 * The most rows of a box, down to the cursor's row, that [BoxReader.read] reads. It reads only a
 * taller box's last MAX_BOX_ROWS rows, as though the rows above were scrolled off.
 */
const val MAX_BOX_ROWS = 32

// The joins that can connect a row's text to the text before it: no space, a space, two spaces, and
// a line break. Each
// is less likely than the one before it.
private val JOINS = listOf("", " ", "  ", "\n")
private val LINE_BREAK = JOINS.indexOf("\n")

// Orders readings, each a list of the same number of indices into JOINS, from the likeliest: a
// smaller sum first, then multi-space/line-break joins before word continuations rather than after
// them (so two spaces before a long word beat splitting the word, while single spaces beat gluing
// a word and inventing a double space later). Ties on both are broken inside [BoxReader.reading] by
// whole-word lengths and then the last differing join.
private fun multiSpaceBias(joins: List<Int>): Int {
    var zeros = 0
    var heavy = 0
    var bias = 0
    for (join in joins) {
        if (join == 0) {
            zeros++
            bias -= heavy
        } else if (join >= 2) {
            heavy++
            bias += zeros
        }
    }
    return bias
}

private val likelier =
    Comparator<List<Int>> { a, b ->
        val bySum = a.sum() - b.sum()
        if (bySum != 0) bySum else multiSpaceBias(a) - multiSpaceBias(b)
    }

/**
 * An input box that Ink, ratatui, and Bubble Tea programs draw. [prompt], [indent] cells wide,
 * starts the box's top row, and each row below it is indented as far. The text ends [margin] cells
 * short of the screen's right edge. Such a program wraps its input itself, as [wrap] models, so
 * each of the box's rows is a hard row to the terminal.
 */
class InputBox(val prompt: String, val indent: Int, val margin: Int, val wrap: InputWrap) {
    private val reader = BoxReader(wrap)

    /**
     * Returns the input before the cursor, as [BoxReader.read] reads the box at [place], or
     * [ProgramInput.Generic] where there's no box.
     */
    fun read(screen: TerminalScreenView) =
        place(screen)?.let { reader.read(screen, it) } ?: ProgramInput.Generic

    /**
     * Returns where the box is: from the nearest row at or above the cursor's that starts with
     * [prompt], down to the cursor's row, or to the row below it where the box continues there.
     * Unless the cursor's row starts with [prompt], it must be indented, though it may be blank,
     * and each row between it and the prompt's row must be indented and not blank. Returns null
     * where a row breaks those rules, as a pasted blank line does, or where no row at or above the
     * cursor's starts with [prompt].
     */
    fun place(screen: TerminalScreenView): BoxPlace? {
        val cursorRow = screen.cursorRow
        if (cursorRow >= screen.rows) return null
        var top = cursorRow
        while (!screen.text(top).startsWith(prompt)) {
            if (!continues(screen, top, cursorRow) || top == 0) return null
            top--
        }
        val bottom =
            (cursorRow + 1).takeIf { it < screen.rows && continues(screen, it, cursorRow) }
                ?: cursorRow
        return BoxPlace(top..bottom, indent until screen.columns - margin)
    }

    /**
     * Returns whether [screen] shows this box framed as its program draws it: the box found from
     * the cursor's row ([place]) with the cursor in its text, a rule of [above] on the row above
     * the box, and a rule of [below] on the first row below the cursor's that doesn't continue the
     * box ([end]). A prompt alone never identifies a program's box.
     */
    fun framed(screen: TerminalScreenView, above: Char, below: Char): Boolean {
        val place = place(screen) ?: return false
        return screen.cursorColumn >= indent &&
            rule(screen, place.rows.first - 1, above) &&
            rule(screen, end(screen), below)
    }

    /**
     * Returns the first row below the cursor's that doesn't continue the box, or the row past the
     * screen's last where they all do.
     */
    fun end(screen: TerminalScreenView): Int {
        var row = screen.cursorRow + 1
        while (row < screen.rows && continues(screen, row, screen.cursorRow)) row++
        return row
    }

    // Returns whether [row] continues the box toward [cursorRow]: the row is indented, and not
    // blank unless it's the
    // cursor's row.
    private fun continues(screen: TerminalScreenView, row: Int, cursorRow: Int) =
        screen.text(row, 0, indent).isBlank() && (row == cursorRow || screen.text(row).isNotBlank())
}

/**
 * Returns whether [row] of [screen] is a rule of [char]: at least four of it from the row's start,
 * and nothing else.
 */
fun rule(screen: TerminalRows, row: Int, char: Char) =
    row in 0 until screen.rows &&
        screen.text(row).trimEnd().let { it.length >= 4 && it.all { shown -> shown == char } }

/**
 * Where a box's text is on a screen: its [rows] from top to bottom, including the cursor's row, and
 * the [columns] that the text takes.
 */
class BoxPlace(val rows: IntRange, val columns: IntRange)

/**
 * Reads the input that a program wrapped into its box, as [wrap] models the wrap. The plugin finds
 * the box: an [InputBox] finds it by its prompt, and other plugins give their own [BoxPlace].
 */
class BoxReader(private val wrap: InputWrap) {
    // Whether the program places a word longer than a row by its whole length.
    private val wholeWords = wrap is WholeWords

    // The last box read and its reading. The key holds the box's rows, which row is the cursor's,
    // the length of the text after the cursor, and the rows' width. A program redraws its spinner
    // or timer while its box stays the same, and the desktop reads the line again on each redraw.
    // Every pane whose plugin holds this reader shares it. That's safe: a hit depends only on the
    // key, never on which pane's screen came before, and `@Volatile` publishes each immutable entry
    // safely across concurrent readers such as parallel host tests (docs/program-plugins.md,
    // "The contract").
    @Volatile private var lastRead: Pair<List<Any>, ProgramInput>? = null

    /**
     * Returns the input before the cursor: the likeliest of the inputs that [wrap] draws as the
     * box's rows down to the cursor's.
     *
     * Each row's text follows the text of the row before it, joined by no space, a space, two
     * spaces, or a line break. The likeliest input has the smallest join total, then prefers
     * multi-space or line-break joins before word continuations rather than after them, then has
     * the largest sum of squared word lengths (so a multi-row word stays whole while short words
     * stay separate), then has the smallest last joins. A row is checked once the two rows after it
     * are read, or where the input ends, since how a program wraps a row can depend on them. For
     * example, Gemini CLI moves a row's last word to the next row if the space after it doesn't
     * fit. Row by row, the reader keeps the likeliest reading so far that ends in each pair of
     * joins, so a join that only a later row decides isn't lost. Where [wrap] is [WholeWords], it
     * keeps one reading instead for each run of joins back to the row before the one where the last
     * word starts, at least two joins, unless that word starts a line. So a join before a word
     * several rows long isn't lost either. Where a wrap carries more than where a row starts, as
     * Claude Code's hidden space does, the reader rarely loses the likeliest reading. The row below
     * the cursor's, where the box continues, only decides between readings. The reading starts
     * after the input's last line break, since the keyboard's editor holds one line.
     *
     * Some screens are drawn by more than one input, and read as the likeliest of them ("Limits" in
     * docs/program-reference.md): fewer spaces at a wrap, no space where the program could break
     * without one, and three or more spaces that fill a row's end as a line break. When Codex or
     * Copilot CLI draws a cursor at the start of the next row immediately before the spaces that a
     * full row's wrap hangs, it reads as after those spaces. In Gemini CLI, a cursor that starts a
     * row showing nothing reads as after a line break, though spaces after it that the box doesn't
     * draw can put it there: a space that doesn't fit ends the row above before the typed one,
     * which is dropped. A box scrolled past its first row reads from its top row, and one taller
     * than [MAX_BOX_ROWS] reads from that many rows up.
     *
     * Where the reading is uncertain, this returns [ProgramInput.Generic]: the cursor is left of
     * the box's text, or no input draws the rows.
     */
    fun read(screen: TerminalScreenView, place: BoxPlace): ProgramInput {
        val cursorRow = screen.cursorRow
        val indent = place.columns.first
        val edge = place.columns.last + 1
        if (screen.cursorColumn < indent) return ProgramInput.Generic
        val top = place.rows.first
        // Returns a row's text in the box, with trailing spaces trimmed back to column [keep], and
        // each character's
        // cells as the screen draws it.
        fun read(row: Int, keep: Int): Pair<String, IntArray> {
            val text = StringBuilder()
            val cells = mutableListOf<Int>()
            var kept = 0
            var column = indent
            while (column < edge) {
                val glyph = screen.text(row, column, column + 1)
                val width =
                    if (column + 1 < edge && screen.text(row, column, column + 2) == glyph) 2 else 1
                text.append(glyph)
                cells += IntArray(glyph.length).also { it[0] = width }.asList()
                column += width
                if (glyph != " " || column <= keep) kept = text.length
            }
            return text.substring(0, kept) to cells.subList(0, kept).toIntArray()
        }
        val first = maxOf(top, cursorRow - MAX_BOX_ROWS + 1)
        // The rows down to the cursor's, and the row below it where the box continues.
        val below = (cursorRow + 1).takeIf { it <= place.rows.last }
        val rows =
            (first..cursorRow).map {
                read(it, if (it == cursorRow) screen.cursorColumn else indent)
            } + listOfNotNull(below?.let { read(it, indent) })
        val last = cursorRow - first
        val afterCursor =
            rows[last].first.length -
                screen.text(cursorRow, indent, minOf(screen.cursorColumn, edge)).length
        val key = listOf(rows.map { it.first }, last, afterCursor, edge - indent)
        lastRead
            ?.takeIf { it.first == key }
            ?.let {
                return it.second
            }
        val input =
            reading(rows, last, edge - indent)?.let {
                ProgramInput.Line(it.substring(0, it.length - afterCursor).substringAfterLast('\n'))
            } ?: ProgramInput.Generic
        return input.also { lastRead = key to it }
    }

    // Returns the likeliest input that [wrap] draws [width] cells wide as [rows], each given as its
    // text and cells,
    // down to row [last], the cursor's, and the row below it where there is one. Returns null where
    // no input draws
    // them.
    private fun reading(rows: List<Pair<String, IntArray>>, last: Int, width: Int): String? {
        val shown = rows.map { it.first.trimEnd() }

        // Returns the input that rows 0 to [to] show, joined by [joins], with each character's
        // cells.
        fun input(joins: List<Int>, to: Int): Pair<String, IntArray> {
            val pieces =
                (0..to).flatMap { row ->
                    val join = if (row == 0) "" else JOINS[joins[row - 1]]
                    listOf(join to IntArray(join.length) { if (join == "\n") 0 else 1 }, rows[row])
                }
            return pieces.joinToString("") { it.first } to
                pieces.flatMap { it.second.asList() }.toIntArray()
        }

        // Returns whether the input of rows 0 to [to], joined by [joins], draws rows 0 to [through]
        // as the box shows
        // them, apart from spaces at the rows' ends, which the program may hang past them. The
        // cursor's row must start
        // where its text starts in the input, so the cursor is on it, and where that row ends the
        // input, it must match
        // exactly up to the cursor.
        fun draws(joins: List<Int>, to: Int, through: Int): Boolean {
            val (text, cells) = input(joins, to)
            val drawn = wrap.rows(text, width, cells)
            return drawn.size > through &&
                (0..through).all { row ->
                    val shows = text.substring(drawn[row])
                    if (row != last) shows.trimEnd() == shown[row]
                    else
                        drawn[row].first ==
                            (0 until last).sumOf {
                                rows[it].first.length + JOINS[joins[it]].length
                            } &&
                            if (to == last) shows == rows[row].first
                            else shows.trimEnd() == shown[row]
                }
        }

        // Returns what decides how the input of rows 0 to [to], joined by [joins], draws the rows
        // after them: its last
        // two joins. With [wholeWords], it's every join back to the row before the one where the
        // last word starts,
        // going back over each row that the word fills, joined with no space. A word that starts a
        // line, on a first row
        // of its own, is drawn the same however far back its line starts.
        fun state(joins: List<Int>, to: Int): List<Int> {
            if (!wholeWords) return joins.takeLast(2)
            var start = to
            while (start > 0 && joins[start - 1] == 0 && ' ' !in rows[start].first) start--
            val startsLine =
                start in 1 until to - 2 &&
                    joins[start - 1] == LINE_BREAK &&
                    ' ' !in rows[start].first
            return if (startsLine) listOf(LINE_BREAK) + joins.takeLast(2)
            else joins.drop(minOf(to - 2, start - 1).coerceAtLeast(0))
        }

        // Sum of squared non-space word lengths for rows 0..joins.size joined by [joins]. When two
        // readings tie on join sum and multi-space bias, a higher score keeps a multi-row word
        // whole while keeping short surrounding words separate.
        fun wordRunScore(joins: List<Int>): Long {
            var score = 0L
            var run = 0L
            for (row in 0..joins.size) {
                if (row > 0 && joins[row - 1] != 0) {
                    score += run * run
                    run = 0L
                }
                for (ch in rows[row].first) {
                    if (ch == ' ') {
                        score += run * run
                        run = 0L
                    } else {
                        run++
                    }
                }
            }
            return score + run * run
        }

        val order =
            Comparator<List<Int>> { a, b ->
                val byJoins = likelier.compare(a, b)
                if (byJoins != 0) return@Comparator byJoins
                val byWords = wordRunScore(b).compareTo(wordRunScore(a))
                if (byWords != 0) return@Comparator byWords
                a.indices.fold(0) { acc, at -> if (a[at] != b[at]) a[at] - b[at] else acc }
            }

        // Extends [readings] to [row], and keeps the likeliest reading for each [state] that draws
        // rows 0 to [through].
        fun extend(readings: List<List<Int>>, row: Int, through: Int) =
            readings
                .flatMap { reading -> JOINS.indices.map { reading + it } }
                .sortedWith(order)
                .groupBy { state(it, row) }
                .values
                .mapNotNull { ends -> ends.firstOrNull { draws(it, row, through) } }

        val ends = rows.size == last + 1
        var readings = listOf(emptyList<Int>())
        for (row in 1..last) readings =
            extend(readings, row, if (row == last && ends) row else row - 2).ifEmpty {
                return null
            }
        if (ends) return input(readings.minWith(order), last).first
        // The row below the cursor's decides between the readings. A line break before that row
        // draws the rows down to
        // the cursor's as the input alone would, so where no reading draws it, none draws them.
        return input(
                extend(readings, last + 1, last).minWithOrNull(order)?.dropLast(1) ?: return null,
                last,
            )
            .first
    }
}

/**
 * How an editor such as vim, Neovim, emacs, or nano draws a file's lines. A line too long for a row
 * continues on the next row where the terminal wrapped it, or where [goesOn] says. [shows] gives
 * the cells of a row that show its line, without any mark that the editor draws at the row's edges.
 * No row has a prompt: a `$ ` or `> ` in a file is part of its text.
 */
class EditorLines(
    goesOn: (TerminalRows, Int) -> Boolean = { _, _ -> false },
    private val shows: (TerminalRows, Int) -> IntRange = { rows, _ -> 0 until rows.columns },
) {
    private val goesOn: (TerminalRows, Int) -> Boolean = { rows, row ->
        rows.softWrapped(row) || goesOn(rows, row)
    }

    /**
     * Returns the cursor's line up to the cursor, from the row where the line starts, or
     * [ProgramInput.Generic] where the cursor is left of what its row shows.
     */
    fun read(screen: TerminalScreenView): ProgramInput {
        val cursorRow = screen.cursorRow
        val shown = shows(screen, cursorRow)
        if (screen.cursorColumn < shown.first) return ProgramInput.Generic
        var top = cursorRow
        while (top > 0 && goesOn(screen, top - 1)) top--
        val before =
            (top until cursorRow).joinToString("") { row ->
                shows(screen, row).let { screen.text(row, it.first, it.last + 1) }
            }
        return ProgramInput.Line(
            before +
                screen.text(cursorRow, shown.first, minOf(screen.cursorColumn, shown.last + 1)),
        )
    }

    /**
     * Returns [selection]'s text as its rows show it. A line that continues onto the next selected
     * row joins it unchanged. Every other row is a line with its trailing spaces trimmed, and the
     * whole text is trimmed, as termlib's own copy trims them.
     */
    fun copy(selection: TerminalSelectedRows): String = buildString {
        for (row in 0 until selection.rows) {
            val shown = shows(selection, row)
            val selected = selection.selected(row)
            val text =
                selection.text(
                    row,
                    maxOf(selected.first, shown.first),
                    minOf(selected.last, shown.last) + 1,
                )
            if (row < selection.rows - 1 && goesOn(selection, row)) append(text)
            else append(text.trimEnd()).append('\n')
        }
    }
        .trim()
}
