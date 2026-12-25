package com.tntmux.feature.desktop

import kotlin.math.hypot

/** What a one-finger tap did about the empty desktop's menu target. */
internal enum class MenuTargetTap {
    /** Nothing: the tap was something else's (a tile's, or clearing focus). */
    NONE,
    /** It showed a target where it landed. */
    SHOW,
    /** It landed on the target, which opens the menu. */
    OPEN,
}

/**
 * The empty desktop's way to the menu. With nothing focused, a tap on the empty desktop shows a
 * target there, and a tap on the target opens the menu. Any other touch dismisses the target: one
 * coming down elsewhere, or one on it that becomes a pan, a pinch, a hold, or anything but a tap. A
 * tap while a tile is focused only clears focus, so a tap and then a drag from the same point still
 * pans. The target has a radius of [radius] pixels, and a touch anywhere it covers hits it. The
 * class is pure: [DesktopView] times the target, draws it, and opens the menu.
 */
internal class DesktopMenuTarget(private val radius: Float) {
    /** Where the target shows, in the desktop's pixels; null while none does. */
    var at: Pair<Float, Float>? = null
        private set

    // This touch: where it came down, whether on the target, and whether its tap may show one.
    private var from: Pair<Float, Float>? = null
    private var onTarget = false
    private var blank = false

    /**
     * A touch's first finger, down at ([x], [y]). [blank]: on the empty desktop, with nothing
     * focused, by a finger, with nothing open over the desktop, so a tap may show a target. True
     * when that dismissed the target: it came down elsewhere.
     */
    fun down(x: Float, y: Float, blank: Boolean): Boolean {
        val shown = at
        from = x to y
        onTarget = shown != null && hypot(x - shown.first, y - shown.second) <= radius
        this.blank = blank && !onTarget
        if (shown == null || onTarget) return false
        at = null
        return true
    }

    /**
     * The touch became something other than a tap (a pan, a pinch, another finger, a hold, the
     * edge's claim or a cancel). True when that dismissed the target.
     */
    fun other(): Boolean {
        onTarget = false
        blank = false
        return dismiss()
    }

    /** The touch ended as a one-finger tap: a target shows where it came down. */
    fun tapped(): MenuTargetTap {
        val tap =
            when {
                onTarget -> MenuTargetTap.OPEN.also { at = null }
                blank -> MenuTargetTap.SHOW.also { at = from }
                else -> MenuTargetTap.NONE
            }
        onTarget = false
        blank = false
        return tap
    }

    /**
     * Its time ran out, or the desktop changed under it (focus, a page, an exit, a popup, hiding).
     * True if it showed. A finger already on it no longer opens the menu.
     */
    fun dismiss(): Boolean {
        onTarget = false
        if (at == null) return false
        at = null
        return true
    }
}
