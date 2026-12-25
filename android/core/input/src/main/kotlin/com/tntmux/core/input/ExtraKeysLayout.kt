package com.tntmux.core.input

import kotlin.math.ceil

/** Optional chrome yields to a title and two rows of intended-size terminal text. */
fun extraKeysRows(
    availableHeight: Int,
    availableWidth: Int,
    titleHeight: Int,
    cellHeight: Float,
    rowHeight: Int,
    configuredRows: Int,
    sideWidth: Int,
    hasKeys: Boolean,
    minimumKeyWidth: Int,
): Int {
    if (
        rowHeight <= 0 ||
            (!hasKeys && sideWidth <= 0) ||
            availableWidth < sideWidth + (if (hasKeys) minimumKeyWidth else 0)
    )
        return 0
    val reserve = titleHeight + ceil(2.0 * cellHeight).toInt()
    return (configuredRows downTo 1).firstOrNull {
        availableHeight.toLong() - it.toLong() * rowHeight >= reserve
    } ?: 0
}

/** An explicitly requested editor survives clipping, but not an exit or covering route. */
fun retainRequestedInput(
    requested: Boolean,
    focused: Boolean,
    exiting: Boolean,
    covered: Boolean,
): Boolean = requested && focused && !exiting && !covered
