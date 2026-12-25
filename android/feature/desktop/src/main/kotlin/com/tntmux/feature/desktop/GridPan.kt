package com.tntmux.feature.desktop

import kotlin.math.ceil
import kotlin.math.roundToInt

internal enum class CursorFollowMode {
    CENTER,
    MINIMAL,
}

/** Cursor direction survives the layout retry between grid panning and camera movement. */
internal class CursorFollowDirection {
    private var previous: Pair<Int, Int>? = null
    private var mode = CursorFollowMode.CENTER

    fun reset(cursor: Pair<Int, Int>?) {
        previous = cursor
        mode = if (cursor?.second == 0) CursorFollowMode.MINIMAL else CursorFollowMode.CENTER
    }

    fun observe(cursor: Pair<Int, Int>): CursorFollowMode {
        if (cursor != previous) {
            mode =
                if (
                    previous != null &&
                        cursor.first == previous!!.first &&
                        cursor.second > previous!!.second
                )
                    CursorFollowMode.CENTER
                else CursorFollowMode.MINIMAL
            previous = cursor
        }
        return mode
    }
}

/**
 * A clipped grid's local pan: how many whole [columns] and [rows] of it are scrolled off its
 * terminal area's left and top. It moves only what shows: the grid, its cells, and its sizing stay
 * as they are.
 */
internal data class GridPan(val columns: Int = 0, val rows: Int = 0) {
    /** Within [limit], from none. */
    fun clamp(limit: GridPan) =
        GridPan(columns.coerceIn(0, limit.columns), rows.coerceIn(0, limit.rows))

    /**
     * This pan moved so the [cursor] shows among [area]'s shown cells, with as much of its word
     * [target] as fits, both in whole grid cells. In [CursorFollowMode.CENTER], a cursor off the
     * shown columns centres across them; otherwise the pan moves as little as it can. Null when the
     * target shows, or when no pan within the limit would change.
     */
    fun following(
        cursor: PixelRect,
        target: PixelRect,
        area: GridPanArea,
        mode: CursorFollowMode,
    ): GridPan? {
        fun axis(
            c: Int,
            cs: Int,
            t: Int,
            ts: Int,
            from: Int,
            room: Int,
            limit: Int,
            center: Boolean,
        ) =
            from +
                followOffset(
                        (c - from).toFloat(),
                        (c + cs - from).toFloat(),
                        (t - from).toFloat(),
                        (t + ts - from).toFloat(),
                        room.toFloat(),
                        -from.toFloat(),
                        (limit - from).toFloat(),
                        center,
                    )
                    .roundToInt()
        return GridPan(
                axis(
                    cursor.left,
                    cursor.width,
                    target.left,
                    target.width,
                    columns,
                    area.shown.columns,
                    area.limit.columns,
                    mode == CursorFollowMode.CENTER,
                ),
                axis(
                    cursor.top,
                    cursor.height,
                    target.top,
                    target.height,
                    rows,
                    area.shown.rows,
                    area.limit.rows,
                    false,
                ),
            )
            .clamp(area.limit)
            .takeUnless { it == this }
    }

    /** A tap on [edge]'s mark: half the [shown] columns or rows that way, within [limit]. */
    fun jump(edge: ClipEdge, shown: GridPan, limit: GridPan): GridPan =
        when (edge) {
            ClipEdge.LEFT -> copy(columns = columns - half(shown.columns))
            ClipEdge.RIGHT -> copy(columns = columns + half(shown.columns))
            ClipEdge.TOP -> copy(rows = rows - half(shown.rows))
            ClipEdge.BOTTOM -> copy(rows = rows + half(shown.rows))
        }.clamp(limit)

    companion object {
        val NONE = GridPan()

        private fun half(cells: Int) = maxOf(1, cells / 2)
    }
}

/**
 * A grid of [columns] by [rows] cells, [cellWidth] by [cellHeight] pixels, in a terminal area
 * [width] by [height] pixels: how far it can pan (its last cells shown), and how many whole cells
 * show at once.
 */
internal data class GridPanArea(
    val limit: GridPan,
    val shown: GridPan,
    val cellWidth: Float,
    val cellHeight: Float,
)

internal fun gridPanArea(
    columns: Int,
    rows: Int,
    cellWidth: Float,
    cellHeight: Float,
    width: Int,
    height: Int,
): GridPanArea {
    fun over(cells: Int, size: Float, room: Int) =
        ceil((ceil(cells * size) - room).coerceAtLeast(0f) / size).toInt()
    fun shown(cells: Int, size: Float, room: Int) =
        (room / size).toInt().coerceIn(1, maxOf(1, cells))
    return GridPanArea(
        GridPan(over(columns, cellWidth, width), over(rows, cellHeight, height)),
        GridPan(shown(columns, cellWidth, width), shown(rows, cellHeight, height)),
        cellWidth,
        cellHeight,
    )
}

/**
 * One drag of a clipped grid's mark over [area], as it was when the drag began: its content follows
 * the finger, a whole cell at a time, the rest of a move carried to the next (none past the grid's
 * ends, so turning back moves it at once).
 */
internal class GridPanDrag(private val area: GridPanArea) {
    private var restX = 0f
    private var restY = 0f

    /** [pan] after the finger moved [dx], [dy] pixels. */
    fun move(pan: GridPan, dx: Float, dy: Float): GridPan {
        restX -= dx
        restY -= dy
        val columns = (restX / area.cellWidth).toInt()
        val rows = (restY / area.cellHeight).toInt()
        restX -= columns * area.cellWidth
        restY -= rows * area.cellHeight
        val next = GridPan(pan.columns + columns, pan.rows + rows)
        val shown = next.clamp(area.limit)
        if (shown.columns != next.columns) restX = 0f
        if (shown.rows != next.rows) restY = 0f
        return shown
    }
}

/**
 * Where a finger takes [edge]'s mark in [area]: a [size]-pixel square at the middle of that edge,
 * within the area.
 */
internal fun panMarkRect(area: PixelRect, edge: ClipEdge, size: Int): PixelRect {
    val w = minOf(size, area.width)
    val h = minOf(size, area.height)
    val (x, y) =
        when (edge) {
            ClipEdge.LEFT -> 0 to (area.height - h) / 2
            ClipEdge.RIGHT -> area.width - w to (area.height - h) / 2
            ClipEdge.TOP -> (area.width - w) / 2 to 0
            ClipEdge.BOTTOM -> (area.width - w) / 2 to area.height - h
        }
    return PixelRect(area.left + x, area.top + y, w, h)
}

/** [pan]'s offset in pixels: whole cells of [cellWidth] by [cellHeight], as panes are placed. */
internal fun panPixels(pan: GridPan, cellWidth: Float, cellHeight: Float) =
    (pan.columns * cellWidth).roundToInt() to (pan.rows * cellHeight).roundToInt()
