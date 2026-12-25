package com.tntmux.core.input

import kotlin.math.abs

enum class TerminalMouseTracking {
    OFF,
    PRESS,
    DRAG,
    MOTION,
}

data class TerminalMouseMode(
    val tracking: TerminalMouseTracking = TerminalMouseTracking.OFF,
    val sgr: Boolean = false,
    val utf8: Boolean = false,
)

data class MouseScrollState(
    val mode: TerminalMouseMode,
    private val revision: Long,
    val generation: Long,
)

fun applicationScrollEnabled(focused: Boolean, live: Boolean, mode: TerminalMouseMode): Boolean =
    focused && live && mode.tracking != TerminalMouseTracking.OFF

/** Press-only wheel reports; the mouse protocol the program negotiated through tmux wins. */
fun encodeMouseWheel(mode: TerminalMouseMode, column: Int, row: Int, lines: Int): ByteArray {
    if (mode.tracking == TerminalMouseTracking.OFF || lines == 0 || column < 0 || row < 0)
        return byteArrayOf()
    val button = if (lines > 0) 64 else 65
    val report =
        when {
            mode.sgr ->
                "\u001b[<$button;${column.toLong() + 1};${row.toLong() + 1}M".encodeToByteArray()
            mode.utf8 && column <= 2014 && row <= 2014 ->
                "\u001b[M${(button + 32).toChar()}${(column + 33).toChar()}${(row + 33).toChar()}"
                    .encodeToByteArray()
            !mode.utf8 && column <= 222 && row <= 222 ->
                byteArrayOf(
                    27,
                    91,
                    77,
                    (button + 32).toByte(),
                    (column + 33).toByte(),
                    (row + 33).toByte(),
                )
            else -> return byteArrayOf() // Never wrap an unrepresentable coordinate.
        }
    val count = abs(lines.toLong()).coerceAtMost(32).toInt()
    return ByteArray(report.size * count) { report[it % report.size] }
}

enum class MouseButtonAction {
    PRESS,
    MOVE,
    RELEASE,
}

fun encodeMouseButton(
    mode: TerminalMouseMode,
    column: Int,
    row: Int,
    action: MouseButtonAction,
): ByteArray {
    if (mode.tracking == TerminalMouseTracking.OFF || column < 0 || row < 0) return byteArrayOf()
    if (action == MouseButtonAction.MOVE && mode.tracking == TerminalMouseTracking.PRESS)
        return byteArrayOf()
    val button = if (action == MouseButtonAction.MOVE) 32 else 0
    val release = action == MouseButtonAction.RELEASE
    return when {
        mode.sgr ->
            "\u001b[<$button;${column.toLong() + 1};${row.toLong() + 1}${if (release) 'm' else 'M'}"
                .encodeToByteArray()
        mode.utf8 && column <= 2014 && row <= 2014 ->
            "\u001b[M${(if (release) 35 else button + 32).toChar()}${(column + 33).toChar()}${(row + 33).toChar()}"
                .encodeToByteArray()
        !mode.utf8 && column <= 222 && row <= 222 ->
            byteArrayOf(
                27,
                91,
                77,
                (if (release) 35 else button + 32).toByte(),
                (column + 33).toByte(),
                (row + 33).toByte(),
            )
        else -> byteArrayOf()
    }
}

/** One swipe's route is fixed. Changes drain it, never switch its destination. */
class ApplicationScrollGesture(
    private val rowHeight: Float,
    private val valid: () -> Boolean,
    private val send: (Int) -> Boolean,
) {
    init {
        require(rowHeight.isFinite() && rowHeight > 0f)
    }

    private var remainder = 0f
    private var drained = false

    fun scroll(pixels: Float): Boolean {
        if (drained || !valid()) {
            drained = true
            return false
        }
        remainder += pixels
        val rows = (remainder / rowHeight).toInt()
        remainder -= rows * rowHeight // Drop excess ticks rather than queue delayed input.
        if (rows != 0 && !send(rows.coerceIn(-32, 32))) {
            drained = true
            return false
        }
        return true
    }
}
