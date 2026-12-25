package com.tntmux.terminal.termlib

import java.util.concurrent.atomic.AtomicLong

/**
 * Scrolls that read no moved rows (docs/rendering.md, "Scrolling by moving pixels"). A full-width
 * move keeps its rows' cells: they move in the line list, the damage still pending on them moves
 * too, and libvterm skips its own damage. Only the rows a scroll exposes are read from the native
 * screen, plus a cell or two of the rows whose wrap flag (the next row's continuation) the move
 * changed. A line pushed to scrollback reuses the screen line's cells when they still match. Tests
 * turn it off to compare with upstream's path, which damages and reads every moved row, and read
 * the counts to check that a scroll reads only the rows it exposes, which no snapshot shows.
 */
internal object TerminalScrollOps {
    @Volatile var enabled = true
    /** Moves handled without damage, and scrollback lines that reused the screen's cells. */
    val movesHandled = AtomicLong()
    val linesReused = AtomicLong()
    /** Screen cells read from libvterm into snapshots. */
    val cellsRead = AtomicLong()
}
