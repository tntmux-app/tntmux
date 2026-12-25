package com.tntmux.feature.desktop

import kotlin.math.abs
import kotlin.math.roundToInt
import org.connectbot.terminal.SelectionMode

/**
 * termlib's selection handle size, and its toolbar's height and width: three 48 dp buttons, 8 dp
 * apart.
 */
private const val SELECTION_HANDLE_DP = 24
private const val SELECTION_BAR_DP = 48
private const val SELECTION_BAR_WIDTH_DP = 3 * 48 + 16
/** Line mode's handles, as in termlib: their size, and the gap between two on one row. */
private const val LINE_HANDLE_WIDTH_DP = 48
private const val LINE_HANDLE_HEIGHT_DP = 18
private const val LINE_HANDLE_GAP_DP = 8
/** System back-gesture exclusion geometry around edge-adjacent handles (API 29+ 200 dp/edge). */
private const val EXCLUSION_EDGE_BAND_DP = 48
private const val EXCLUSION_HANDLE_PAD_DP = 24
private const val EXCLUSION_MAX_EDGE_HEIGHT_DP = 200

/**
 * A pane's selection as its terminal has it this frame, which [desktopScene] places: the pane
 * ([paneId]), each row of the view it covers ([rows], each its row and its first and last columns),
 * its [start] and [end] in the view (each a row and a column, or null outside it), its end with its
 * row kept within the view ([endInView]), and its [mode]. A finger may be [extending] it, or
 * [dragging] one of its handles.
 */
internal class SelectionInput(
    val paneId: ULong,
    val rows: List<IntArray>,
    val start: IntArray?,
    val end: IntArray?,
    val endInView: IntArray?,
    val mode: SelectionMode,
    val extending: Boolean,
    val dragging: Boolean,
)

/**
 * Where a selection in [mode] shows on the desktop: its [pane] ([paneId]), a highlight over each
 * selected row's cells ([highlights]) before the tile's terminal area cuts them, its start's and
 * end's [handles], each handle's stem direction ([handlePointsDown]), and its toolbar ([bar]).
 */
internal class SelectionGeometry(
    val paneId: ULong,
    val mode: SelectionMode,
    val pane: SelectionPane,
    val highlights: List<PixelRect>,
    val handles: Pair<PixelRect?, PixelRect?>,
    val bar: SelectionBarAt?,
    val handlePointsDown: Pair<Boolean, Boolean> = true to false,
)

/**
 * Returns where [tileId]'s [selection] shows in its [pane], within [content] (the tile's visible
 * terminal clip), as termlib's Terminal shows one.
 *
 * Each handle prefers centering on its cell: the start's above its line, pointing down to it, and
 * the end's below, pointing up. When a handle would clip past [content]'s top or bottom (such as
 * the start handle on row 0 or the end handle on the last row), it flips to the opposite side of
 * its row and clamps horizontally into [content] so it remains fully visible and grabbable. In line
 * mode, the handles are pills across the middle of their rows, side by side when they share a row.
 * No handle shows while a finger extends the selection. The toolbar shows once no finger moves the
 * selection, by its end's row as kept within the view. It sits 8 dp below the end's handle, or
 * above the end's line without room, within the [desktop].
 */
internal fun selectionGeometry(
    tileId: String,
    pane: SelectionPane,
    selection: SelectionInput,
    desktop: PixelRect,
    density: Float,
    content: PixelRect =
        PixelRect(pane.left, pane.top, pane.width.roundToInt(), pane.height.roundToInt()),
    canPaste: Boolean = true,
): SelectionGeometry {
    val (left, top, cellWidth, cellHeight) = pane
    val highlights =
        selection.rows.map { (row, from, to) ->
            val l = left + (from * cellWidth).roundToInt()
            val t = top + (row * cellHeight).roundToInt()
            PixelRect(
                l,
                t,
                left + ((to + 1) * cellWidth).roundToInt() - l,
                top + ((row + 1) * cellHeight).roundToInt() - t,
            )
        }
    val size = (SELECTION_HANDLE_DP * density).roundToInt()
    val (start, end) = selection.start to selection.end
    val pill =
        (LINE_HANDLE_WIDTH_DP * density).roundToInt() to
            (LINE_HANDLE_HEIGHT_DP * density).roundToInt()
    val apart =
        if (start != null && end != null && start[0] == end[0])
            (pill.first + LINE_HANDLE_GAP_DP * density) / 2f
        else 0f
    val bounds = content.cut(desktop) ?: content
    val boundsLeft = bounds.left
    val boundsTop = bounds.top
    val boundsRight = bounds.left + bounds.width
    val boundsBottom = bounds.top + bounds.height
    val maxX = maxOf(boundsLeft, boundsRight - size)
    val maxY = maxOf(boundsTop, boundsBottom - size)
    fun handle(at: IntArray?, isStart: Boolean): Pair<PixelRect, Boolean>? {
        val (row, column) = at?.takeUnless { selection.extending } ?: return null
        if (selection.mode == SelectionMode.LINE) {
            val x =
                left +
                    minOf(pane.width, pane.columns * cellWidth) / 2f +
                    if (isStart) -apart else apart
            val y = top + (row + 0.5f) * cellHeight
            return PixelRect(
                (x - pill.first / 2f).roundToInt(),
                (y - pill.second / 2f).roundToInt(),
                pill.first,
                pill.second,
            ) to isStart
        }
        val cellTop = top + (row * cellHeight).roundToInt()
        val cellBottom = top + ((row + 1) * cellHeight).roundToInt()
        val aboveY = cellTop - size
        val belowY = cellBottom
        val prefer = if (isStart) aboveY else belowY
        val flip = if (isStart) belowY else aboveY
        val (y, pointsDown) =
            when {
                prefer in boundsTop..maxY -> prefer to isStart
                flip in boundsTop..maxY -> flip to !isStart
                else -> {
                    val clamped = prefer.coerceIn(boundsTop, maxY)
                    clamped to (clamped + size / 2f < (cellTop + cellBottom) / 2f)
                }
            }
        val x =
            (left + ((column + 0.5f) * cellWidth).roundToInt() - size / 2).coerceIn(
                boundsLeft,
                maxX,
            )
        return PixelRect(x, y, size, size) to pointsDown
    }
    val placedStart = handle(start, true)
    val placedEnd = handle(end, false)
    var startRect = placedStart?.first
    var endRect = placedEnd?.first
    // When both handles overlap on both axes (for example a single-cell or short word on row 0
    // where start flipped below, or on the last row where end flipped above), separate them
    // horizontally around their midpoint while preserving their relative left/right order.
    if (
        selection.mode != SelectionMode.LINE &&
            startRect != null &&
            endRect != null &&
            abs(startRect.top - endRect.top) < size &&
            abs(startRect.left - endRect.left) < size
    ) {
        val startFirst = startRect.left <= endRect.left
        val leftX = if (startFirst) startRect.left else endRect.left
        val rightX = if (startFirst) endRect.left else startRect.left
        val center = (leftX + rightX + size) / 2
        val newLeft = (center - size).coerceIn(boundsLeft, maxOf(boundsLeft, maxX - size))
        val newRight = (newLeft + size).coerceAtMost(maxX)
        if (startFirst) {
            startRect = startRect.copy(left = newLeft)
            endRect = endRect.copy(left = newRight)
        } else {
            endRect = endRect.copy(left = newLeft)
            startRect = startRect.copy(left = newRight)
        }
    }
    val bar =
        selection.endInView
            ?.takeIf { !selection.extending && !selection.dragging }
            ?.let { (row, column) ->
                val height = (SELECTION_BAR_DP * density).roundToInt()
                val gap = (8 * density).roundToInt()
                val below = top + ((row + 1) * cellHeight).roundToInt() + size + gap
                val y =
                    if (below + height <= desktop.height) below
                    else top + (row * cellHeight).roundToInt() - size - height - gap
                val x =
                    (left + (column * cellWidth).roundToInt()).coerceAtMost(
                        desktop.width - (SELECTION_BAR_WIDTH_DP * density).roundToInt(),
                    )
                SelectionBarAt(tileId, maxOf(0, x), maxOf(0, y), selection.mode, canPaste)
            }
    return SelectionGeometry(
        selection.paneId,
        selection.mode,
        pane,
        highlights,
        startRect to endRect,
        bar,
        (placedStart?.second ?: true) to (placedEnd?.second ?: false),
    )
}

/**
 * Returns view-coordinate system-gesture exclusion rectangles around active selection [handles]
 * near the left or right edges of a view [viewWidth] by [viewHeight] (offset by [paddingLeft],
 * [paddingTop] from desktop pixels). Overlapping spans on the same edge merge, and each edge's
 * total height stays within Android's 200 dp per-edge budget.
 */
internal fun selectionGestureExclusionRects(
    handles: Pair<PixelRect?, PixelRect?>,
    paddingLeft: Int,
    paddingTop: Int,
    viewWidth: Int,
    viewHeight: Int,
    density: Float,
): List<PixelRect> {
    if (viewWidth <= 0 || viewHeight <= 0) return emptyList()
    val first = handles.first
    val second = handles.second
    if (first == null && second == null) return emptyList()
    val edgeBand = (EXCLUSION_EDGE_BAND_DP * density).roundToInt()
    val pad = (EXCLUSION_HANDLE_PAD_DP * density).roundToInt()
    val maxEdgeHeight = (EXCLUSION_MAX_EDGE_HEIGHT_DP * density).roundToInt()
    val leftSpans = ArrayList<Triple<Int, Int, Int>>(2)
    val rightSpans = ArrayList<Triple<Int, Int, Int>>(2)
    fun collect(handle: PixelRect?) {
        handle ?: return
        val l = (handle.left + paddingLeft - pad).coerceIn(0, viewWidth)
        val r = (handle.left + handle.width + paddingLeft + pad).coerceIn(l, viewWidth)
        val t = (handle.top + paddingTop - pad).coerceIn(0, viewHeight)
        val b = (handle.top + handle.height + paddingTop + pad).coerceIn(t, viewHeight)
        if (r <= l || b <= t) return
        if (l < edgeBand) leftSpans += Triple(t, b, maxOf(r, edgeBand).coerceAtMost(viewWidth))
        if (r > viewWidth - edgeBand) {
            rightSpans += Triple(t, b, minOf(l, viewWidth - edgeBand).coerceAtLeast(0))
        }
    }
    collect(first)
    collect(second)
    val out = ArrayList<PixelRect>(4)
    fun emit(spans: List<Triple<Int, Int, Int>>, isLeft: Boolean) {
        if (spans.isEmpty()) return
        val sorted = spans.sortedBy { it.first }
        var curTop = sorted[0].first
        var curBottom = sorted[0].second
        var curBound = sorted[0].third
        var budget = maxEdgeHeight
        fun flush(top: Int, bottom: Int, bound: Int) {
            if (budget <= 0) return
            val h = minOf(bottom - top, budget)
            budget -= h
            out +=
                if (isLeft) PixelRect(0, top, bound, h)
                else PixelRect(bound, top, viewWidth - bound, h)
        }
        for (i in 1 until sorted.size) {
            val (t, b, bound) = sorted[i]
            if (t <= curBottom) {
                curBottom = maxOf(curBottom, b)
                curBound = if (isLeft) maxOf(curBound, bound) else minOf(curBound, bound)
            } else {
                flush(curTop, curBottom, curBound)
                curTop = t
                curBottom = b
                curBound = bound
            }
        }
        flush(curTop, curBottom, curBound)
    }
    emit(leftSpans, isLeft = true)
    emit(rightSpans, isLeft = false)
    return out
}
