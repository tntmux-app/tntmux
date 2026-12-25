package com.tntmux.core.model

import kotlin.math.min
import kotlinx.serialization.Serializable

/**
 * Stable text-size reference: rounded grid changes (text steps) must never accumulate font-size
 * drift.
 */
@Serializable
data class TileTextSize(private val dp: Float, private val referenceGrid: TerminalGrid) {
    init {
        require(dp.isFinite() && dp > 0f)
    }

    fun at(grid: TerminalGrid): Float =
        dp *
            min(
                referenceGrid.columns.toFloat() / grid.columns,
                referenceGrid.rows.toFloat() / grid.rows,
            )
}
