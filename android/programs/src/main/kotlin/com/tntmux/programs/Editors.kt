package com.tntmux.programs

import com.tntmux.terminal.api.ProgramInput
import com.tntmux.terminal.api.TerminalRows
import com.tntmux.terminal.api.TerminalScreenView
import com.tntmux.terminal.api.TerminalSelectedRows

/*
 * The editors, recognized by their command. Each plugin says how its editor draws a file's lines, which [EditorLines]
 * reads as the input before the cursor and copies.
 */

// DECSCUSR's blinking block, which is the terminal's own cursor, and its first bar style (5 blinks,
// and 6 is steady).
private const val TERMINALS_OWN = 1
private const val BAR = 5

/**
 * vim and Neovim, which differ only in their commands and their cursor. A line too long for a row
 * continues on the next row: the editor writes past the row's end, so the terminal wraps the line
 * there itself (vim's `screen_line()`, Neovim's TUI `tui_grid_line()`). A copy joins such rows and
 * keeps the spaces at a row's end, which termlib's own copy trims. The plugin reads the editor's
 * mode only where it's certain. It reads the input in insert mode, which shows as `-- INSERT --`
 * starting the last row (`showmode`, on by default in both), or, where the editor [setsCursor] for
 * its modes, as a bar cursor. Where the editor sets its cursor, any other cursor (a block or an
 * underline) means a mode whose keys are commands, or one character each (replace mode, `r`), so
 * the plugin returns plain keys. Otherwise the input is generic.
 */
sealed class Vi(
    override val id: String,
    override val label: String,
    override val commands: Set<String>,
    private val setsCursor: Boolean,
) : ProgramPlugin {
    override val requiresInputRecording = true
    private val lines = EditorLines()

    override fun input(screen: TerminalScreenView) =
        when {
            // The editor's terminal (`:terminal`): the program that runs in it takes the keys,
            // under the editor's name.
            screen.text(screen.rows - 1).startsWith("-- TERMINAL --") -> ProgramInput.Generic
            inserting(screen) -> lines.read(screen)
            setsCursor && screen.cursorStyle != TERMINALS_OWN -> ProgramInput.Keys
            else -> ProgramInput.Generic
        }

    override fun copy(selection: TerminalSelectedRows) = lines.copy(selection)

    private fun inserting(screen: TerminalScreenView) =
        screen.text(screen.rows - 1).startsWith("-- INSERT --") ||
            setsCursor && screen.cursorStyle >= BAR
}

/**
 * Vim. Unless `t_SI` and `t_EI` are set, its cursor is the terminal's or the one the shell left, so
 * the cursor says nothing about its mode. Vim installs itself as `view` and `vimdiff` too, and
 * macOS's `vi` runs as `vim`.
 */
object Vim : Vi("vim", "Vim", setOf("vi", "vim", "view", "vimdiff"), setsCursor = false)

/**
 * Neovim. Its default `guicursor` sets the cursor for each mode: a bar in insert mode, a steady
 * block in normal, visual, and command-line mode, and a steady underline in operator-pending and
 * replace mode. The blinking block in its terminal mode is the terminal's own cursor.
 */
object Neovim : Vi("nvim", "Neovim", setOf("nvim"), setsCursor = true)

/**
 * Emacs. It draws a line too long for its window on the rows after it, and ends each row that the
 * line continues from with its continuation glyph, `\` in the last column, since a terminal frame
 * has no fringe. The glyph isn't part of the line.
 */
object Emacs : ProgramPlugin {
    override val requiresInputRecording = true
    override val id = "emacs"
    override val label = "Emacs"
    // Its own name, the terminal build's name for itself (Debian's emacs-nox), and its client in a
    // terminal frame.
    override val commands = setOf("emacs", "emacs-nox", "emacsclient")

    // Emacs installs itself as `emacs-<version>` (Homebrew's build, whose filename macOS shows),
    // and Debian's builds install as `emacs-<toolkit>`. emacs-plus and the Homebrew cask run
    // `Emacs` from `Emacs.app`.
    private val names = Regex("""[Ee]macs(?:-[A-Za-z0-9._+-]+)?""")

    override fun claims(name: String) = name in commands || names.matches(name)

    private val lines =
        EditorLines(::continued) { rows, row ->
            0 until rows.columns - if (continued(rows, row)) 1 else 0
        }

    override fun input(screen: TerminalScreenView) = lines.read(screen)

    override fun copy(selection: TerminalSelectedRows) = lines.copy(selection)

    private fun continued(rows: TerminalRows, row: Int) = rows.text(row, rows.columns - 1) == "\\"
}

/**
 * nano. It cuts a line too long for the screen at the screen's edge, and scrolls the cursor's line
 * sideways to show the cursor. It marks a line whose start is out of view with `<` in the first
 * column, and one whose end is out of view with `>` in the last, each in reverse video
 * (`draw_row()` in `winio.c`). The marks aren't part of the line. The plugin is written against
 * nano 7.2, the version its recordings show.
 */
object Nano : ProgramPlugin {
    override val requiresInputRecording = true
    override val id = "nano"
    override val label = "nano"
    override val commands = setOf("nano")

    private val lines = EditorLines { rows, row ->
        (if (mark(rows, row, 0, "<")) 1 else 0) until
            rows.columns - if (mark(rows, row, rows.columns - 1, ">")) 1 else 0
    }

    override fun input(screen: TerminalScreenView) = lines.read(screen)

    override fun copy(selection: TerminalSelectedRows) = lines.copy(selection)

    private fun mark(rows: TerminalRows, row: Int, column: Int, glyph: String) =
        rows.inverse(row, column) && rows.text(row, column, column + 1) == glyph
}
