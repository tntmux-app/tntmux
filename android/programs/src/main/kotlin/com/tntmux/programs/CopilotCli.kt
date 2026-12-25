package com.tntmux.programs

import com.tntmux.terminal.api.ProgramInput
import com.tntmux.terminal.api.TerminalScreenView

/**
 * GitHub Copilot CLI. npm's loader runs its native binary as a child process, so the pane's command
 * is `node`. The builds from its installer and Homebrew run as `copilot`. Its title (OSC 0) ends
 * with `GitHub Copilot`, after the session's title and what it's doing, if any (from 1.0.66). As it
 * ends, it restores the title from before it started, through tmux's title stack.
 * `COPILOT_DISABLE_TERMINAL_TITLE` turns its title off. Both of its boxes are framed. The sources
 * cited here are the `cli-main.js` that its 1.0.125 binary carries, the version its recordings
 * show.
 */
object CopilotCli : ProgramPlugin {
    override val requiresInputRecording = true
    override val inputInBox = true
    override val id = "copilot"
    override val label = "Copilot CLI"
    override val commands = setOf("copilot")
    override val titles = Regex("""^(.+ - )?GitHub Copilot\s*$""")

    /**
     * Returns whether the screen shows either box, framed. The rail box's edges continue in half
     * blocks, and the plain box's are rules.
     */
    override fun recognises(screen: TerminalScreenView): Boolean {
        rail(screen)?.let { place ->
            fun edge(row: Int, mark: String, run: String) =
                screen.text(row, 0, 5) == mark + run.repeat(4)
            return screen.cursorColumn >= place.columns.first &&
                edge(place.rows.first - 1, "╻", "▄") &&
                edge(place.rows.last + 1, "╹", "▀")
        }
        return box.framed(screen, '─', '─')
    }

    /**
     * Copilot CLI takes 32 or more characters in one read as a paste, where a CR doesn't submit: it
     * becomes a line break, and a trailing one is dropped. A 50 ms gap on the server puts the CR in
     * a read of its own.
     */
    override val enterGapMillis = 50

    /**
     * The plain prompt box, which Copilot CLI draws when it doesn't know the terminal's background
     * (`Ku`, `disabled`). `❯ ` starts it, the rows below are indented 2 cells, and the text ends 3
     * cells short of the right edge (`gSr = 3`).
     */
    val box = InputBox("❯ ", indent = 2, margin = 3, WholeWords(::wrap))

    private val reader = BoxReader(WholeWords(::wrap))

    /** Reads the input in either box, wrapped as [wrap] does. */
    override fun input(screen: TerminalScreenView) =
        (rail(screen) ?: box.place(screen))?.let { reader.read(screen, it) } ?: ProgramInput.Generic

    /**
     * Returns where the rail box is, which Copilot CLI draws when it knows the terminal's
     * background (`Ku`'s `rail`). It knows the background in a tile on tmux 3.4 or later, which
     * answers its color query from the app's control client. A rail runs down column 0: `╻` beside
     * the box's top edge, `┃` beside each of its rows, and `╹` beside its bottom edge. The text
     * runs from column 2 to 1 cell short of the right edge (`mSr = 3`).
     */
    fun rail(screen: TerminalScreenView): BoxPlace? {
        val row = screen.cursorRow
        if (row >= screen.rows) return null
        fun mark(at: Int) = screen.text(at, 0, 1)
        if (mark(row) != "┃") return null
        val top =
            (row - 1 downTo 0).firstOrNull { mark(it) != "┃" }?.takeIf { mark(it) == "╻" }
                ?: return null
        val bottom =
            (row + 1 until screen.rows).firstOrNull { mark(it) != "┃" }?.takeIf { mark(it) == "╹" }
                ?: return null
        return BoxPlace(top + 1 until bottom, 2 until screen.columns - 1)
    }

    /**
     * Wraps input as Copilot CLI's editor does (`wOe` and `yzn` in `cli-main.js`). Each line
     * between line breaks, with a space after it for the cursor, takes rows [width] cells wide.
     * When a row overflows onto a real space, that space hangs at the row's end; when it overflows
     * onto the trailing cursor space, the full row stays intact and the cursor moves onto an empty
     * row below. Otherwise it breaks after the last space or tab on the row if the word crossing
     * the edge fits on a row of its own or takes fewer rows when moved there, and cuts the word
     * where the row filled otherwise. A row too narrow for a character still takes it, and a width
     * of no cells puts the whole input on one row.
     */
    fun wrap(line: String, width: Int, cells: IntArray): List<IntRange> {
        if (width <= 0) return listOf(line.indices)
        val rows = mutableListOf<IntRange>()
        var start = 0
        for (text in line.split('\n')) {
            val len = text.length
            val end = start + len
            val prefix = IntArray(len + 2)
            for (i in 0 until len) prefix[i + 1] = prefix[i] + cells[start + i]
            // The cursor's space after the line takes a cell at virtual index [len].
            prefix[len + 1] = prefix[len] + 1
            val totalWidth = prefix[len + 1]
            if (totalWidth <= width) {
                rows += start until end
                start = end + 1
                continue
            }
            var at = 0
            while (totalWidth - prefix[at] > width) {
                var fill = at
                // `prefix[len + 1] - prefix[at] == totalWidth - prefix[at] > width`, so `fill`
                // stops at or before `len`.
                while (prefix[fill + 1] - prefix[at] <= width) fill++
                if (fill == at) do fill++ while (fill < len && cells[start + fill] == 0)
                val cut = breakIndex(line, cells, start, len, prefix, at, fill, width)
                rows += start + at until start + cut
                at = cut
            }
            rows += start + at until end
            start = end + 1
        }
        return rows
    }

    // Mirrors Copilot CLI's `yzn` break-point chooser over local indices `0..len` (with the virtual
    // cursor space at `len`).
    private fun breakIndex(
        line: String,
        cells: IntArray,
        start: Int,
        len: Int,
        prefix: IntArray,
        at: Int,
        fill: Int,
        width: Int,
    ): Int {
        var breakAt = at
        val wordEnd: Int
        // Virtual cursor space at `index == len` always returns at `fill` or breaks after `fill`.
        var index = at
        while (true) {
            val ch = if (index == len) ' ' else line[start + index]
            val standalone = index == len || index + 1 == len || cells[start + index + 1] != 0
            if (index == fill) {
                if (ch == ' ' && standalone) return if (index < len) fill + 1 else fill
                if (breakAt == at || breakAt == fill) return fill
            }
            if ((ch == ' ' || ch == '\t') && standalone) {
                if (index < fill) breakAt = index + 1
                else {
                    wordEnd = index
                    break
                }
            }
            index++
        }
        val wordWidth = prefix[wordEnd] - prefix[breakAt]
        if (wordWidth <= width) return breakAt
        val remaining = width - (prefix[breakAt] - prefix[at])
        val keepExtra = 1 + (wordWidth - remaining - 1) / width
        val moveExtra = (wordWidth - 1) / width
        return if (moveExtra < keepExtra) breakAt else fill
    }
}
