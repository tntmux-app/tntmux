package com.tntmux.terminal.api

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.connectbot.terminal.CursorShape
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorImpl
import org.connectbot.terminal.TerminalLine
import org.connectbot.terminal.TerminalSnapshot

/*
 * What a program plugin reads of the terminal taking keys, and what it says of the input there (docs/program-plugins.md,
 * "The contract" and "Where it plugs in"). The app's plugins know programs; termlib knows none, and only asks.
 */

/**
 * A read-only view of a terminal's rows, read as it is asked. Rows and columns count cells from 0.
 */
interface TerminalRows {
    val rows: Int
    val columns: Int

    /**
     * [row]'s text in the cells [from] until [to]: a wide character once, an empty cell a space,
     * and none off the rows or where [to] isn't past [from].
     */
    fun text(row: Int, from: Int = 0, to: Int = columns): String

    /**
     * Whether [row]'s line goes on onto the next row: the terminal wrapped text written past its
     * end there.
     */
    fun softWrapped(row: Int): Boolean

    /** Whether [row]'s cell [column] shows in reverse video (SGR 7). */
    fun inverse(row: Int, column: Int): Boolean
}

/** A terminal's screen: its rows, and its cursor. */
interface TerminalScreenView : TerminalRows {
    val cursorRow: Int
    val cursorColumn: Int

    /**
     * The cursor's style, as DECSCUSR numbers the one a program last set: 1 a blinking block (the
     * terminal's own), 2 a steady one, 3 and 4 an underline, and 5 and 6 a bar.
     */
    val cursorStyle: Int
}

/**
 * The screens this terminal shows, the one it shows now first, then each it publishes: what a
 * program plugin's evidence reads of the terminal taking keys (docs/program-plugins.md, "Where it
 * plugs in").
 */
fun TerminalEmulator.screens(): Flow<TerminalScreenView> =
    (this as TerminalEmulatorImpl).snapshot.map(::SnapshotScreen)

/** A selection's rows, for a program plugin's copy: each line it covers, top to bottom. */
interface TerminalSelectedRows : TerminalRows {
    /** The cells the selection covers of [row]. */
    fun selected(row: Int): IntRange
}

/**
 * What termlib asks of a program plugin: its reading of the input before [TerminalScreenView]'s
 * cursor.
 */
fun interface ProgramReader {
    fun input(screen: TerminalScreenView): ProgramInput
}

/** What a program plugin reads as the input before the terminal's cursor. */
sealed interface ProgramInput {
    /** termlib's own reading: OSC 133's marks, a prompt marker, or the cursor's row. */
    data object Generic : ProgramInput

    /** The input before the cursor, its rows joined as the program would join them. */
    data class Line(val beforeCursor: String) : ProgramInput

    /**
     * No text is being edited (a pager, say): the keyboard is the plain-keys editor, as with
     * Keyboard suggestions off.
     */
    data object Keys : ProgramInput
}

/** [lines], [columns] cells wide. */
internal open class LineRows(private val lines: List<TerminalLine>, override val columns: Int) :
    TerminalRows {
    override val rows: Int
        get() = lines.size

    override fun text(row: Int, from: Int, to: Int): String {
        val cells = lines.getOrNull(row)?.cells ?: return ""
        val end = to.coerceIn(0, cells.size)
        return cells.text(from.coerceIn(0, end), end).replace('\u0000', ' ')
    }

    override fun softWrapped(row: Int) = lines.getOrNull(row)?.softWrapped == true

    // PackedCells' flag for reverse video.
    override fun inverse(row: Int, column: Int) =
        lines
            .getOrNull(row)
            ?.cells
            ?.takeIf { column in 0 until it.size }
            ?.let { it.flags(column) and 32 != 0 } == true
}

/** [snapshot]'s screen. */
internal class SnapshotScreen(private val snapshot: TerminalSnapshot) :
    LineRows(snapshot.lines, snapshot.cols), TerminalScreenView {
    override val cursorRow: Int
        get() = snapshot.cursorRow

    override val cursorColumn: Int
        get() = snapshot.cursorCol

    override val cursorStyle: Int
        get() =
            when (snapshot.cursorShape) {
                CursorShape.BLOCK -> 1
                CursorShape.UNDERLINE -> 3
                CursorShape.BAR_LEFT -> 5
            } + if (snapshot.cursorBlink) 0 else 1
}

/** A selection's [lines], [columns] cells wide, and the [cells] it covers of each. */
internal class SelectedRows(
    lines: List<TerminalLine>,
    columns: Int,
    private val cells: List<IntRange>,
) : LineRows(lines, columns), TerminalSelectedRows {
    override fun selected(row: Int) = cells[row]
}
