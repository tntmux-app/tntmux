package com.tntmux.feature.desktop

import com.tntmux.terminal.termlib.TerminalCursorContext
import com.tntmux.terminal.termlib.TerminalFollowCell

/** Choose once in rendered cell units, before either clipping layer moves. */
internal fun TerminalCursorContext.target(width: Int, height: Int): PixelRect {
    fun bounds(cells: List<TerminalFollowCell>): PixelRect {
        var left = cursor.column
        var top = cursor.row
        var right = left + cursor.columns
        var bottom = top + 1
        for (cell in cells) {
            left = minOf(left, cell.column)
            top = minOf(top, cell.row)
            right = maxOf(right, cell.column + cell.columns)
            bottom = maxOf(bottom, cell.row + 1)
        }
        return PixelRect(left, top, right - left, bottom - top)
    }
    fun fits(cells: List<TerminalFollowCell>) =
        cells.all { it.row >= 0 } && bounds(cells).let { it.width <= width && it.height <= height }
    val whole = graphemes.flatten() + cursor
    if (fits(whole)) return bounds(whole)
    val row = graphemes.filter { it.isNotEmpty() && it.all { c -> c.row == cursor.row } }
    if (fits(row.flatten() + cursor)) return bounds(row.flatten() + cursor)
    var selected = bounds(listOf(cursor))
    var left = insertion - 1
    var right = insertion
    var blockedLeft = false
    var blockedRight = false
    while ((!blockedLeft && left >= 0) || (!blockedRight && right < graphemes.size)) {
        val useLeft =
            !blockedLeft &&
                left >= 0 &&
                (blockedRight ||
                    right >= graphemes.size ||
                    insertion - 1 - left <= right - insertion)
        val next = graphemes[if (useLeft) left else right]
        val b = bounds(next + cursor)
        val leftEdge = minOf(selected.left, b.left)
        val topEdge = minOf(selected.top, b.top)
        val candidate =
            PixelRect(
                leftEdge,
                topEdge,
                maxOf(selected.left + selected.width, b.left + b.width) - leftEdge,
                maxOf(selected.top + selected.height, b.top + b.height) - topEdge,
            )
        if (next.all { it.row >= 0 } && candidate.width <= width && candidate.height <= height) {
            selected = candidate
            if (useLeft) left-- else right++
        } else if (useLeft) blockedLeft = true else blockedRight = true
    }
    return selected
}

/**
 * Add up to two columns on each side without sacrificing word context; near the origin, reveal the
 * border.
 */
internal fun PixelRect.withHorizontalContext(width: Int, columns: Int): PixelRect {
    val spare = (width - this.width).coerceAtLeast(0)
    val before = minOf(left, spare, 2)
    val start = if (left <= width / 10 && left <= spare) 0 else left - before
    val end =
        left +
            this.width +
            minOf(2, (columns - left - this.width).coerceAtLeast(0), spare - (left - start))
    return copy(left = start, width = end - start)
}

/**
 * Project a preferred movement into target visibility and legal bounds, with cursor visibility
 * first.
 */
internal fun followOffset(
    cursorStart: Float,
    cursorEnd: Float,
    start: Float,
    end: Float,
    room: Float,
    low: Float,
    high: Float,
    center: Boolean,
): Float {
    if (start >= 0 && end <= room) return 0f
    val cursorLow = cursorEnd - room
    val cursorHigh = cursorStart
    if (cursorEnd - cursorStart > room) return cursorStart
    val legalLow = maxOf(low, cursorLow)
    val legalHigh = minOf(high, cursorHigh)
    if (legalLow > legalHigh) return if (high < cursorLow) cursorLow else cursorHigh
    val targetLow = maxOf(legalLow, end - room)
    val targetHigh = minOf(legalHigh, start)
    val preferred =
        if (center && (cursorStart < 0 || cursorEnd > room)) (cursorStart + cursorEnd - room) / 2
        else 0f
    return if (targetLow <= targetHigh) preferred.coerceIn(targetLow, targetHigh)
    else preferred.coerceIn(legalLow, legalHigh)
}
