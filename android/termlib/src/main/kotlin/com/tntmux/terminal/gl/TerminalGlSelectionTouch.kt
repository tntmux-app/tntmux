package com.tntmux.terminal.gl

import androidx.compose.ui.geometry.Offset
import org.connectbot.terminal.selectionAutoScrollVelocity
import org.connectbot.terminal.selectionHandleDragPosition

/**
 * Selection touch geometry for a GL desktop's panes, from termlib's SelectionTouch.kt, in a pane's
 * pixels. It gives how far a finger reaches near the pane's edges, where a dragged handle lands,
 * and how fast the history scrolls under a finger near the top or bottom. The lengths in dp match
 * those in upstream termlib's Compose terminal (Terminal.kt).
 */
object TerminalGlSelectionTouch {
    /** How near the edge a finger reaches the outermost cells (SELECTION_EDGE_INSET). */
    const val EDGE_INSET_DP = 48f

    /**
     * The bands at the top and bottom where a selecting finger scrolls the history
     * (SELECTION_AUTO_SCROLL_EDGE).
     */
    const val AUTO_SCROLL_EDGE_DP = 40f

    /**
     * A dragged handle's point: grabbed at ([downX], [downY]) for its end's cell at ([anchorX],
     * [anchorY]), the finger's remaining travel reaching both edges of a pane [width] by [height].
     */
    fun handlePoint(
        x: Float,
        y: Float,
        downX: Float,
        downY: Float,
        anchorX: Float,
        anchorY: Float,
        width: Float,
        height: Float,
        inset: Float,
    ): Pair<Float, Float> =
        selectionHandleDragPosition(
                Offset(x, y),
                Offset(downX, downY),
                Offset(anchorX, anchorY),
                width,
                height,
                inset,
            )
            .let { it.x to it.y }

    /**
     * The rows a second its history scrolls with a finger at [y]: into history above, toward live
     * below; 0 between.
     */
    fun autoScrollVelocity(y: Float, height: Float, edge: Float): Float =
        selectionAutoScrollVelocity(y, height, edge)
}

/**
 * One selecting finger's reach to a pane's outermost cells: tracks 1:1 in the middle of the pane,
 * preserves the initial press point with zero jump, and eases smoothly to 0 and [width]/[height]
 * within [inset] of either edge from any starting position.
 */
class TerminalGlEdgeReach(
    private val width: Float,
    private val height: Float,
    private val inset: Float,
) {
    private var originX = Float.NaN
    private var originY = Float.NaN

    /** Where the finger at ([x], [y]) in the pane selects. */
    fun position(x: Float, y: Float): Pair<Float, Float> {
        if (originX.isNaN()) {
            originX = x
            originY = y
        }
        return axis(x, originX, width) to axis(y, originY, height)
    }

    private fun axis(value: Float, origin: Float, length: Float): Float {
        if (length <= 0f) return 0f
        if (inset <= 0f) return value.coerceIn(0f, length)
        val start = origin.coerceIn(0f, length)
        if (value == start) return start
        val margin = minOf(inset, length / 4f)
        val zone = 2f * margin
        return if (value < start) {
            leftRamp(value, start, margin, zone)
        } else {
            length - leftRamp(length - value, length - start, margin, zone)
        }
    }

    private fun leftRamp(value: Float, start: Float, margin: Float, zone: Float): Float {
        if (start >= zone) {
            if (value >= zone) return value
            if (value <= margin) return 0f
            return zone * (value - margin) / (zone - margin)
        }
        val stop = start / 2f
        if (start <= stop) return 0f
        return start * ((value - stop) / (start - stop)).coerceIn(0f, 1f)
    }
}
