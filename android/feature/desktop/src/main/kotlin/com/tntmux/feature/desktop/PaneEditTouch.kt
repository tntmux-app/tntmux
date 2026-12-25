package com.tntmux.feature.desktop

import com.tntmux.core.workspace.PaneEditMode
import com.tntmux.core.workspace.TerminalWindowFrame
import kotlin.math.hypot

/**
 * One event's work in a pane edit (docs/behavior/desktop-gestures.md, "Pane divider resizing and
 * rearranging"): [select] a divider, [preview] a divider's drag by whole cells (or none, `null`
 * with [previewEnds]), [resize] a divider by cells, [choose] a swap's source and destination
 * (`null`s clear them), or [swap] two panes.
 */
internal data class PaneEditTouchStep(
    val select: UInt? = null,
    val preview: Pair<UInt, Int>? = null,
    val previewEnds: Boolean = false,
    val resize: Pair<UInt, Int>? = null,
    val choose: Pair<ULong?, ULong?>? = null,
    val swap: Pair<ULong, ULong>? = null,
)

/**
 * One touch on the focused tile's terminal while its panes are edited. Points are in the desktop's
 * pixels. The window's grid starts at ([left], [top]) in cells of [cellWidth] by [cellHeight], and
 * its terminal area is [width] by [height].
 * - Resizing: the first finger on a divider (within [radius] across it, [pickDivider]) selects the
 *   divider. The finger's moves preview the divider's travel by whole cells along its axis, and the
 *   lift commits the travel when it isn't 0. Every first finger belongs to the edit, even one that
 *   isn't on a divider.
 * - Rearranging: a finger that moves past the [slop] from the pane it came down on picks that pane
 *   and the one under it, and the lift swaps them. A tap only clears the picked panes. The picked
 *   panes clear as each touch ends.
 * - A second finger, or the desktop taking the touch, cancels it: nothing commits, and the preview
 *   and picks clear.
 */
internal class PaneEditTouch(
    private val mode: PaneEditMode,
    private val frame: TerminalWindowFrame,
    private val left: Float,
    private val top: Float,
    private val cellWidth: Float,
    private val cellHeight: Float,
    private val width: Int,
    private val height: Int,
    private val radius: Float,
    private val slop: Float,
) {
    private var down: DesktopPointer? = null
    private var divider: com.tntmux.ffi.PaneDivider? = null
    private var cells = 0
    private var origin: ULong? = null
    private var dragging = false
    // The pane under the finger at its last move, for the lift's swap.
    private var last: ULong? = null
    // The touch no longer acts: a second finger, the lift, or the desktop taking it.
    private var done = false

    private fun paneAt(p: DesktopPointer) =
        swapPaneAt(frame, p.x - left, p.y - top, cellWidth, cellHeight, width, height)

    /**
     * An event: [pressed] the fingers still down (none once the last lifts, or with [cancelled]).
     */
    fun observe(pressed: List<DesktopPointer>, cancelled: Boolean = false): PaneEditTouchStep {
        if (done) return PaneEditTouchStep()
        val first = down
        if (first == null) {
            val at = pressed.singleOrNull() ?: return PaneEditTouchStep().also { done = true }
            down = at
            if (mode == PaneEditMode.RESIZE) {
                divider =
                    pickDivider(
                        frame.dividers,
                        at.x - left,
                        at.y - top,
                        cellWidth,
                        cellHeight,
                        radius,
                    )
                return PaneEditTouchStep(select = divider?.id)
            }
            origin = paneAt(at)
            return PaneEditTouchStep()
        }
        val finger = pressed.firstOrNull { it.id == first.id }
        if (cancelled || pressed.size > 1 || (finger == null && pressed.isNotEmpty()))
            return end(commit = false)
        if (finger == null) return end(commit = true)
        if (mode == PaneEditMode.RESIZE) {
            val d = divider ?: return PaneEditTouchStep()
            cells =
                dividerCells(
                    if (d.vertical) finger.x - first.x else finger.y - first.y,
                    if (d.vertical) cellWidth else cellHeight,
                )
            return PaneEditTouchStep(preview = d.id to cells)
        }
        dragging = dragging || hypot(finger.x - first.x, finger.y - first.y) >= slop
        val target = paneAt(finger)?.takeUnless { it == origin }
        return if (dragging) PaneEditTouchStep(choose = origin to target).also { last = target }
        else PaneEditTouchStep()
    }

    /** The desktop took the touch (three fingers, or fingers on other tiles): nothing commits. */
    fun drain(): PaneEditTouchStep =
        if (done || down == null) PaneEditTouchStep() else end(commit = false)

    private fun end(commit: Boolean): PaneEditTouchStep {
        done = true
        if (mode == PaneEditMode.RESIZE) {
            val d = divider
            return PaneEditTouchStep(
                previewEnds = true,
                resize = d?.takeIf { commit && cells != 0 }?.let { it.id to cells },
            )
        }
        val from = origin
        val to = last
        return PaneEditTouchStep(
            choose = null to null,
            swap = if (commit && dragging && from != null && to != null) from to to else null,
        )
    }
}
