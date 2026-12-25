package com.tntmux.feature.desktop

import com.tntmux.ffi.PaneDivider
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun dividerCells(delta: Float, cellSize: Float): Int =
    if (!delta.isFinite() || !cellSize.isFinite() || cellSize <= 0f) 0
    else (delta / cellSize).coerceIn(-65535f, 65535f).roundToInt()

internal fun pickDivider(
    dividers: List<PaneDivider>,
    x: Float,
    y: Float,
    cellWidth: Float,
    cellHeight: Float,
    radius: Float,
): PaneDivider? =
    dividers
        .filter { it.available }
        .mapNotNull { d ->
            val across =
                if (d.vertical) abs(x - (d.x.toInt() + .5f) * cellWidth)
                else abs(y - (d.y.toInt() + .5f) * cellHeight)
            val along =
                if (d.vertical) y - d.y.toInt() * cellHeight else x - d.x.toInt() * cellWidth
            val length = d.length.toInt() * if (d.vertical) cellHeight else cellWidth
            if (across <= radius && along >= 0f && along <= length) d to across else null
        }
        .minByOrNull { it.second }
        ?.first
