package com.tntmux.terminal.termlib

import java.nio.ByteBuffer
import org.connectbot.terminal.CellData

private val cellInts = ThreadLocal<IntArray>()

/**
 * [count] cell records of [buffer] from byte [offset], copied in one bulk read into this thread's
 * scratch array (valid until its next call). Reading a record field by field bounds-checked each of
 * its 20 ints, and every line scrolled into the scrollback and every damaged screen row is read
 * this way, the screen rows after a comparison with their previous cells that reads them the same
 * way.
 */
internal fun terminalCellInts(buffer: ByteBuffer, offset: Int, count: Int): IntArray {
    val size = count * CellData.STRIDE
    var ints = cellInts.get()
    if (ints == null || ints.size < size) {
        ints = IntArray(maxOf(size, CellData.STRIDE * 256))
        cellInts.set(ints)
    }
    val view = buffer.duplicate().order(buffer.order())
    view.position(offset)
    view.asIntBuffer().get(ints, 0, size)
    return ints
}
