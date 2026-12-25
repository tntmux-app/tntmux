package com.tntmux.core.input

/** Cleanup uses the program's current protocol, without moving ownership. */
fun encodeMouseRelease(
    original: TerminalMouseMode,
    current: TerminalMouseMode,
    column: Int,
    row: Int,
): ByteArray {
    // OFF has no new protocol to honor; try the original one once to balance an admitted press.
    val mode = if (current.tracking == TerminalMouseTracking.OFF) original else current
    val limit =
        when {
            mode.sgr -> Int.MAX_VALUE
            mode.utf8 -> 2014
            else -> 222
        }
    return encodeMouseButton(
        mode,
        column.coerceIn(0, limit),
        row.coerceIn(0, limit),
        MouseButtonAction.RELEASE,
    )
}

/** One program-owned touch sequence. Cancellation never changes its destination. */
class ApplicationPointer(
    private val mode: TerminalMouseMode,
    private val column: Int,
    private val row: Int,
    rowHeight: Float,
    private val valid: () -> Boolean,
    private val send: (ByteArray, Boolean) -> Boolean,
    private val release: (Int, Int) -> Unit,
) {
    private var pressed = false
    private var drained = false
    private var lastColumn = column
    private var lastRow = row
    private val wheel =
        ApplicationScrollGesture(rowHeight, ::current) { lines ->
            send(encodeMouseWheel(mode, column, row, lines), false)
        }

    private fun current(): Boolean {
        if (drained) return false
        if (!valid()) {
            cancel()
            return false
        }
        return true
    }

    fun click(): Boolean {
        if (!current()) return false
        if (!send(encodeMouseButton(mode, column, row, MouseButtonAction.PRESS), false)) {
            cancel()
            return false
        }
        pressed = true
        cancel()
        return true
    }

    fun drag(x: Int, y: Int): Boolean {
        if (!current()) return false
        if (!pressed) {
            if (!send(encodeMouseButton(mode, column, row, MouseButtonAction.PRESS), false)) {
                cancel()
                return false
            }
            pressed = true
        }
        if (x == lastColumn && y == lastRow) return true
        if (encodeMouseButton(mode, x, y, MouseButtonAction.RELEASE).isEmpty()) return true
        lastColumn = x
        lastRow = y
        val bytes = encodeMouseButton(mode, x, y, MouseButtonAction.MOVE)
        if (bytes.isNotEmpty() && !send(bytes, false)) {
            cancel()
            return false
        }
        return true
    }

    fun scroll(pixels: Float): Boolean {
        if (!wheel.scroll(pixels)) {
            cancel()
            return false
        }
        return true
    }

    fun cancel() {
        drained = true
        if (pressed) {
            pressed = false
            release(lastColumn, lastRow)
        }
    }
}
