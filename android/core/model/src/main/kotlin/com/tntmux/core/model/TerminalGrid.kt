package com.tntmux.core.model

import kotlin.math.roundToInt
import kotlinx.serialization.Serializable

/** Durable intent, independent of viewport pixels. Existing large grids remain valid. */
@Serializable
data class TerminalGrid(val columns: Int, val rows: Int) {
    init {
        require(columns in 2..65535 && rows in 2..65535)
    }

    /**
     * The grid that shows text [scale] times as big in the same bounds, in whole cells within
     * tmux's limits.
     */
    fun pinched(scale: Float): TerminalGrid {
        require(scale.isFinite() && scale > 0f)
        return TerminalGrid(
            (columns / scale).roundToInt().coerceIn(2, 512),
            (rows / scale).roundToInt().coerceIn(2, 256),
        )
    }

    /**
     * One text-size step (the tile menu's): [TEXT_STEP] times bigger or smaller text in the same
     * bounds, and at least a cell fewer or more each way, so a small grid's step still shows.
     */
    fun stepped(bigger: Boolean): TerminalGrid? {
        val scaled = pinched(if (bigger) TEXT_STEP else 1f / TEXT_STEP)
        fun step(now: Int, to: Int, most: Int) =
            (if (bigger) minOf(to, now - 1) else maxOf(to, now + 1)).coerceIn(2, most)
        val grid = TerminalGrid(step(columns, scaled.columns, 512), step(rows, scaled.rows, 256))
        // None at tmux's bounds, nor from a grid beyond them, where Smaller's clamp would give
        // fewer cells.
        return grid.takeIf { it != this && (bigger || it.columns >= columns && it.rows >= rows) }
    }
}

/** How much one of the tile menu's Bigger or Smaller text steps scales a tile's text. */
const val TEXT_STEP = 1.1f
