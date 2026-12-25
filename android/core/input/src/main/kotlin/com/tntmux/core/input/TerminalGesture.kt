package com.tntmux.core.input

import kotlin.math.abs
import kotlin.math.sqrt

class TerminalTouch(val id: Long, val x: Float, val y: Float, val pane: ULong?)

enum class TerminalGestureAction {
    PENDING,
    SCROLL,
    PINCH,
    SWIPE,
    DRAINING,
}

/**
 * One two-finger sequence. Origins and the selected action never follow moving fingers. With
 * [swipes] (fullscreen), horizontal-dominant motion is a tile swipe that drags the strip.
 */
class TerminalGesture(
    private val first: TerminalTouch,
    private val second: TerminalTouch,
    private val touchSlop: Float,
    private val swipes: Boolean = false,
) {
    val scrollPane: ULong? = first.pane.takeIf { it == second.pane }
    private var action = TerminalGestureAction.PENDING

    private val startX = (first.x + second.x) / 2f
    private val startY = (first.y + second.y) / 2f
    private val startSpan = distance(first, second).coerceAtLeast(1f)
    private var lastScrollY = startY
    var scrollPixels = 0f
        private set

    var scale = 1f
        private set

    /**
     * The centroid's horizontal travel when the swipe was claimed; the handler follows deltas
     * after.
     */
    var swipeX = 0f
        private set

    /**
     * A finger lifted from a swipe, so the strip settles; a third finger or a replacement cancels
     * it.
     */
    var swipeSettles = false
        private set

    fun observe(pressed: List<TerminalTouch>): TerminalGestureAction {
        scrollPixels = 0f
        if (action == TerminalGestureAction.DRAINING) return action
        if (pressed.size != 2) {
            // Lifting settles a swipe; a third finger or a replacement only drains it.
            if (pressed.size < 2 && action == TerminalGestureAction.SWIPE) swipeSettles = true
            return drain()
        }
        val a = pressed.firstOrNull { it.id == first.id } ?: return drain()
        val b = pressed.firstOrNull { it.id == second.id } ?: return drain()
        val centerX = (a.x + b.x) / 2f
        val centerY = (a.y + b.y) / 2f
        val dx = centerX - startX
        val dy = centerY - startY
        val span = distance(a, b)
        val pinch = abs(span - startSpan) / 2f
        if (action == TerminalGestureAction.PENDING) {
            action =
                when {
                    scrollPane != null &&
                        abs(dy) > touchSlop &&
                        abs(dy) >= abs(dx) * 1.25f &&
                        abs(dy) >= pinch * 1.5f -> TerminalGestureAction.SCROLL
                    swipes &&
                        abs(dx) > touchSlop &&
                        abs(dx) >= abs(dy) * 1.25f &&
                        abs(dx) >= pinch * 1.5f -> TerminalGestureAction.SWIPE.also { swipeX = dx }
                    pinch > touchSlop && pinch >= sqrt(dx * dx + dy * dy) * 1.5f ->
                        TerminalGestureAction.PINCH
                    else -> TerminalGestureAction.PENDING
                }
        }
        if (action == TerminalGestureAction.SCROLL) {
            scrollPixels = centerY - lastScrollY
            lastScrollY = centerY
        }
        scale = span / startSpan
        return action
    }

    fun drain(): TerminalGestureAction {
        scrollPixels = 0f
        action = TerminalGestureAction.DRAINING
        return action
    }

    private fun distance(a: TerminalTouch, b: TerminalTouch): Float {
        val dx = b.x - a.x
        val dy = b.y - a.y
        return sqrt(dx * dx + dy * dy)
    }
}

/** Incremental rows, not an absolute offset: incoming output may move the history anchor. */
class TerminalScrollRows {
    private var remainder = 0f

    fun consume(pixels: Float, rowHeight: Float, position: Int, maximum: Int): Int {
        remainder += pixels
        if ((remainder > 0f && position >= maximum) || (remainder < 0f && position <= 0)) {
            remainder = 0f
            return 0
        }
        val rows = (remainder / rowHeight).toInt()
        val accepted = rows.coerceIn(-position, maximum - position)
        remainder = if (accepted == rows) remainder - rows * rowHeight else 0f
        return accepted
    }
}
