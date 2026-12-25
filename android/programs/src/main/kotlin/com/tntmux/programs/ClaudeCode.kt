package com.tntmux.programs

import com.tntmux.terminal.api.TerminalScreenView

/**
 * Claude Code. On Linux, its native build runs as `claude`, as npm's and Homebrew's builds do.
 * macOS names a process by its file, so the native installer's build
 * (`~/.local/share/claude/versions/<version>`) shows as its version number, and npm's as
 * `claude.exe`, which [Programs.normalize] reads as `claude`. Its title (OSC 0) is `✳ ` followed by
 * `Claude Code` or the session's topic. Outside tmux, the title starts with `◐` or `◑` while it
 * works. It clears its title as it ends, and sets none with `CLAUDE_CODE_DISABLE_TERMINAL_TITLE`.
 * Rules frame its box. The plugin is written against Claude Code 2.1.319, the version its
 * recordings show.
 */
object ClaudeCode : ProgramPlugin {
    override val requiresInputRecording = true
    override val inputInBox = true
    override val id = "claude"
    override val label = "Claude Code"
    override val commands = setOf("claude")
    override val titles = Regex("""^[✳◐◑] \S""")

    override fun recognises(screen: TerminalScreenView) = box.framed(screen, '─', '─')

    /**
     * The prompt box. `❯` and a no-break space start it, and the rows below are indented 2 cells.
     * The text ends 2 cells short of the right edge, and is wrapped as [wrap] does, which places a
     * word longer than a row by its whole length.
     */
    val box = InputBox("❯\u00a0", indent = 2, margin = 2, WholeWords(::wrap))

    override fun input(screen: TerminalScreenView) = box.read(screen)

    /**
     * Wraps input as Claude Code does: Bun's `wrapAnsi(text, width, {hard: true, trim: false})`, a
     * port of wrap-ansi, then each row that a wrap starts, rather than a line break, drawn without
     * its leading spaces (its `displayText`). Each line between line breaks wraps at spaces. A
     * space stays at the end of the row before it, or starts the next row where that row is full. A
     * word too long for a row is broken to fill rows from where it starts, unless starting it on a
     * row of its own takes fewer rows.
     */
    fun wrap(line: String, width: Int, cells: IntArray): List<IntRange> {
        val rows = mutableListOf<IntRange>()
        var start = 0
        var used = 0
        fun row(end: Int) {
            rows += start until end
            start = end
            used = 0
        }
        var at = 0
        for (text in line.split('\n')) {
            for ((index, word) in text.split(' ').withIndex()) {
                if (index > 0) {
                    if (used >= width) row(at)
                    used += cells[at++]
                }
                val length = (at until at + word.length).sumOf { cells[it] }
                if (length > width) {
                    if ((length - 1) / width < 1 + (length - (width - used) - 1) / width) row(at)
                    for (c in at until at + word.length) {
                        if (used + cells[c] > width) row(c)
                        used += cells[c]
                    }
                } else {
                    if (used + length > width) row(at)
                    used += length
                }
                at += word.length
            }
            row(at)
            start = ++at
        }
        return rows.map { row ->
            if (row.first == 0 || line[row.first - 1] == '\n') row
            else row.first + line.substring(row).takeWhile { it == ' ' }.length..row.last
        }
    }
}
