package com.tntmux.core.testing

import com.tntmux.terminal.api.TerminalRows
import com.tntmux.terminal.api.TerminalScreenView
import com.tntmux.terminal.api.TerminalSelectedRows

/**
 * A screen of plain [lines], [columns] wide, for the plugins' tests: each character in as many
 * cells as [cells] gives it (a cell a char, by default: a pair's two), a wide one's second cell
 * reading as nothing, as termlib's does. The terminal wrapped the rows in [wrapped] onto the next,
 * the cells in [inverse] (row to column) show in reverse video, and the cursor has [cursorStyle].
 */
class TextScreen(
    lines: List<String>,
    override val columns: Int,
    override val cursorRow: Int,
    override val cursorColumn: Int,
    cells: (character: String) -> Int = { it.length },
    private val wrapped: Set<Int> = emptySet(),
    private val inverse: Set<Pair<Int, Int>> = emptySet(),
    override val cursorStyle: Int = 1,
) : TerminalScreenView {
    // Each row's cells: a character in its first, and nothing in a wide one's others.
    private val grid = lines.map { line ->
        line.codePoints().toArray().flatMap {
            String(Character.toChars(it)).let { character ->
                listOf(character) + List(cells(character) - 1) { "" }
            }
        }
    }

    override val rows: Int
        get() = grid.size

    override fun text(row: Int, from: Int, to: Int): String {
        val cells = grid.getOrNull(row) ?: return ""
        val end = to.coerceIn(0, columns)
        var start = from.coerceIn(0, end)
        // A range starting on a wide character's second cell has it whole, as termlib's does.
        while (start in 1 until end && cells.getOrNull(start) == "") start--
        return (start until end).joinToString("") { cells.getOrElse(it) { " " } }
    }

    override fun softWrapped(row: Int) = row in wrapped

    override fun inverse(row: Int, column: Int) = row to column in inverse
}

/** [screen]'s rows selected, the cells [selected] gives of each. */
class TextSelection(private val screen: TextScreen, private val selected: List<IntRange>) :
    TerminalSelectedRows, TerminalRows by screen {
    override fun selected(row: Int) = selected[row]
}

/**
 * The cells [character] takes, as the programs and termlib measure it: two for CJK's and Hangul's
 * letters, CJK's punctuation and the fullwidth forms, and an emoji's (a pair's).
 */
fun wide(character: String): Int {
    val codePoint = character.codePointAt(0)
    val fullwidth = codePoint in 0x3000..0x303F || codePoint in 0xFF01..0xFF60
    return if (fullwidth || Character.UnicodeScript.of(codePoint) in WIDE_SCRIPTS) 2
    else character.length
}

/**
 * Each char's cells in [text], as an [InputWrap] takes them: its character's in its first char,
 * none in a pair's second.
 */
fun cellsOf(text: String): IntArray {
    val cells = IntArray(text.length)
    var at = 0
    while (at < text.length) {
        val character = String(Character.toChars(text.codePointAt(at)))
        cells[at] = if (character == "\n") 0 else wide(character)
        at += character.length
    }
    return cells
}

private val WIDE_SCRIPTS =
    setOf(
        Character.UnicodeScript.HAN,
        Character.UnicodeScript.HIRAGANA,
        Character.UnicodeScript.KATAKANA,
        Character.UnicodeScript.HANGUL,
    )
