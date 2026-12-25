package com.tntmux.feature.desktop

import com.tntmux.terminal.gl.TerminalGlSelectionTouch
import kotlin.math.hypot

/**
 * The selected pane as last drawn: its corner, its cells, its grid, and how much of it shows
 * ([width] by [height]).
 */
internal data class SelectionPane(
    val left: Int,
    val top: Int,
    val cellWidth: Float,
    val cellHeight: Float,
    val rows: Int,
    val columns: Int,
    val width: Float,
    val height: Float,
)

/**
 * A selection handle's drag by its [pointer] (docs/behavior/desktop-gestures.md, "Selection,
 * scrolling, and links"), as termlib's handle drag moves a handle. Points are in the desktop's
 * pixels. The finger keeps the cell it grabbed: it came down at ([downX], [downY]) in its pane, and
 * ([dx], [dy]) is the offset from it to the middle of its end's cell.
 */
internal class SelectionHandleTouch
private constructor(
    val pointer: Int,
    private val downX: Float,
    private val downY: Float,
    private val dx: Float,
    private val dy: Float,
) {
    /**
     * Returns the cell, as its row and column, that a move to ([x], [y]) drags the handle's end to
     * in the [pane] as it last showed. A [finger]'s travel reaches the pane's edges, which it eases
     * toward within [inset] of them, as in termlib (`selectionHandleDragPosition`). A mouse keeps
     * only the offset to its cell.
     */
    fun cell(
        x: Float,
        y: Float,
        pane: SelectionPane,
        finger: Boolean,
        inset: Float,
    ): Pair<Int, Int> {
        val inX = x - pane.left
        val inY = y - pane.top
        val (cellX, cellY) =
            if (!finger) inX + dx to inY + dy
            else
                TerminalGlSelectionTouch.handlePoint(
                    inX,
                    inY,
                    downX,
                    downY,
                    downX + dx,
                    downY + dy,
                    pane.width,
                    pane.height,
                    inset,
                )
        val row =
            if (pane.rows <= 0 || pane.cellHeight <= 0f) 0
            else (cellY / pane.cellHeight).toInt().coerceIn(0, pane.rows - 1)
        val column =
            if (pane.columns <= 0 || pane.cellWidth <= 0f) 0
            else (cellX / pane.cellWidth).toInt().coerceIn(0, pane.columns - 1)
        return row to column
    }

    companion object {
        /**
         * Returns which of the [handles], the start's and the end's as last drawn, a finger at
         * ([x], [y]) grabs: the one whose middle lies nearest, within [reach]. The start's handle
         * wins a tie. Returns true for the start's, false for the end's, or null for neither.
         */
        fun nearest(
            handles: Pair<PixelRect?, PixelRect?>,
            x: Float,
            y: Float,
            reach: Float,
        ): Boolean? {
            fun distance(r: PixelRect?) =
                r?.let { hypot(it.left + it.width / 2f - x, it.top + it.height / 2f - y) }
                    ?.takeIf { it <= reach }
            val toStart = distance(handles.first)
            val toEnd = distance(handles.second)
            return when {
                toStart == null && toEnd == null -> null
                toEnd == null -> true
                toStart == null -> false
                else -> toStart <= toEnd
            }
        }

        /**
         * Starts a drag by [pointer], which came down at ([x], [y]) on the handle of the end at
         * [row] and [column] in [pane]. A [line] handle moves only its row, so the drag keeps no
         * offset across the row.
         */
        fun grab(
            pointer: Int,
            x: Float,
            y: Float,
            pane: SelectionPane,
            row: Int,
            column: Int,
            line: Boolean,
        ) =
            SelectionHandleTouch(
                pointer,
                x - pane.left,
                y - pane.top,
                if (line) 0f else pane.left + (column + 0.5f) * pane.cellWidth - x,
                pane.top + (row + 0.5f) * pane.cellHeight - y,
            )
    }
}
