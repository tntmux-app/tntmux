package com.tntmux.programs

import com.tntmux.terminal.api.TerminalScreenView

/**
 * Antigravity CLI (`agy`). Its native binary runs as `agy`, installed to `~/.local/bin/agy`. It
 * sets no program title at idle or while working (tmux reports the default host title unless a
 * custom `title` script is configured), so the plugin declares none. Horizontal rules (`─`) frame
 * its `> ` prompt box. The plugin is written against Antigravity CLI 1.5.29, the version its
 * recordings show.
 */
object Agy : ProgramPlugin {
    override val requiresInputRecording = true
    override val inputInBox = true
    override val id = "agy"
    override val label = "Antigravity CLI"
    override val commands = setOf("agy")

    override fun recognises(screen: TerminalScreenView) = box.framed(screen, '─', '─')

    /**
     * The prompt box. `> ` starts it, and wrapped rows below are indented 2 cells. The text ends 1
     * cell short of the right edge, and is wrapped as [wrap] does.
     */
    val box = InputBox("> ", indent = 2, margin = 1, ::wrap)

    override fun input(screen: TerminalScreenView) = box.read(screen)

    /**
     * Wraps input as Antigravity CLI's Bubble Tea textarea does: each line between line breaks
     * wraps at Unicode spaces (`' '`, `'\t'`, and `Character.isSpaceChar`, including ideographic
     * spaces). Spaces stay on the current row while they fit and start a new row when they overflow
     * it. A non-space word that doesn't fit the remaining cells of a non-empty row starts on a row
     * of its own, even when longer than [width], and a word wider than [width] is broken to fill
     * rows.
     */
    fun wrap(line: String, width: Int, cells: IntArray): List<IntRange> {
        if (width <= 0) return listOf(line.indices)
        val rows = mutableListOf<IntRange>()
        var start = 0
        for (text in line.split('\n')) {
            val end = start + text.length
            var rowStart = start
            var used = 0
            fun flush(at: Int) {
                rows += rowStart until at
                rowStart = at
                used = 0
            }
            var i = start
            while (i < end) {
                if (isSpace(line[i])) {
                    val cellWidth = cells[i]
                    if (used > 0 && used + cellWidth > width) flush(i)
                    used += cellWidth
                    i++
                    while (i < end && cells[i] == 0) i++
                } else {
                    val wordStart = i
                    var wordWidth = 0
                    while (i < end && !isSpace(line[i])) {
                        wordWidth += cells[i]
                        i++
                    }
                    if (used > 0 && used + wordWidth > width) flush(wordStart)
                    var c = wordStart
                    while (c < i) {
                        val charWidth = cells[c]
                        if (used > 0 && used + charWidth > width) flush(c)
                        used += charWidth
                        c++
                        while (c < i && cells[c] == 0) c++
                    }
                }
            }
            rows += rowStart until end
            start = end + 1
        }
        return rows
    }

    private fun isSpace(c: Char) = c == ' ' || c == '\t' || Character.isSpaceChar(c)
}
